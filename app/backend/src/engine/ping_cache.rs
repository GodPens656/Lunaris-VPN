//! Ten-minute display history. Never use a cached sample to select a VPN route.
//! The disposable encrypted sidecar contains only profile identifiers, a scope digest,
//! timestamps and numeric readings. Failed probes/diagnostics and raw URLs are never stored.
use super::{Host, Latency, Settings};
use crate::{proxy_ping, storage::atomic_write};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    borrow::Cow,
    collections::{BTreeMap, HashSet},
    fs,
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::time::Instant;

const TTL: Duration = Duration::from_secs(10 * 60);
const FILE: &str = "ping-cache-v1.enc";
const MAX_BYTES: u64 = 8 * 1024 * 1024;
const MAX_ROWS: usize = 16384;

#[derive(Clone, Copy)]
pub(super) struct Now {
    wall: u64,
    mono: Instant,
}
impl Now {
    pub(super) fn get() -> Self {
        Self {
            wall: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis()
                .min(u128::from(u64::MAX)) as u64,
            mono: Instant::now(),
        }
    }
    fn left(self, measured: u64) -> Option<Duration> {
        let age = Duration::from_millis(self.wall.checked_sub(measured)?);
        (age < TTL).then(|| TTL - age)
    }
}

/// A changed GET endpoint, transport or core must not inherit the previous reading.
/// UI-only settings, selection and a harmless profile rename do not affect identity.
pub(super) struct Scope(String);
impl Scope {
    pub(super) fn new(method: &str, s: &Settings) -> Self {
        if proxy_ping::ProxyTiming::from_method(method).is_none() {
            return Self(format!("direct:{}", s.server_timeout_secs));
        }
        let bytes = serde_json::to_vec(&(
            &s.probe_url,
            s.server_timeout_secs,
            &s.core,
            &s.core_path,
            &s.mihomo_path,
            &s.mode,
            &s.dns_kind,
            &s.dns_server,
            &s.dns_tls_name,
            &s.bootstrap_dns,
            s.ipv6,
            s.auto_dns,
            s.cloudflare_dns,
            &s.dns_exclusions,
        ))
        .expect("serializable probe settings");
        Self(format!("{:x}", Sha256::digest(bytes)))
    }
    fn for_profile(&self, key: &str, s: &Settings) -> Cow<'_, str> {
        if !self.0.starts_with("direct:") {
            if let Some(t) = s
                .profile_transports
                .get(key)
                .filter(|t| t.fragment || t.mux != "off")
            {
                let mut h = Sha256::new();
                h.update(self.0.as_bytes());
                h.update(serde_json::to_vec(t).expect("serializable transport settings"));
                return Cow::Owned(format!("{:x}", h.finalize()));
            }
        }
        Cow::Borrowed(self.0.as_str())
    }
}

struct Sample {
    scope: String,
    measured: u64,
    until: Instant,
    value: Latency,
}
impl Sample {
    fn fresh(&self, now: Now) -> bool {
        now.mono < self.until && now.left(self.measured).is_some()
    }
    fn ms(&self) -> Option<f64> {
        self.value
            .milliseconds
            .filter(|m| self.value.error.is_none() && m.is_finite() && *m >= 0.0)
    }
}
#[derive(Serialize, Deserialize)]
struct Saved {
    key: String,
    method: String,
    scope: String,
    at: u64,
    ms: f64,
    lt: bool,
}

#[derive(Default)]
pub(super) struct Cache {
    // Separate method buckets so a temporary method change does not wipe earlier results.
    rows: BTreeMap<String, BTreeMap<String, Sample>>,
    dirty: bool,
    retry_after: Option<Instant>,
}
impl Cache {
    pub(super) async fn open(dir: &Path, host: &dyn Host) -> Self {
        let path = dir.join(FILE);
        let mut cache = Self::default();
        if !fs::metadata(&path).is_ok_and(|m| m.is_file() && m.len() <= MAX_BYTES) {
            return cache;
        }
        let Ok(bytes) = fs::read(path) else {
            return cache;
        };
        let Ok(plain) = host.decrypt(&bytes).await else {
            return cache;
        };
        let Ok(saved) = serde_json::from_slice::<Vec<Saved>>(&plain) else {
            return cache;
        };
        let now = Now::get();
        for row in saved.into_iter().take(MAX_ROWS) {
            let Some(left) = now.left(row.at) else {
                cache.dirty = true;
                continue;
            };
            if !proxy_ping::valid_method(&row.method)
                || row.key.len() > 384
                || row.scope.len() > 64
                || !row.ms.is_finite()
                || row.ms < 0.0
            {
                continue;
            }
            let mut value = Latency::ok(row.ms);
            if row.method == "incy" {
                value.label = format!("≈ {:.1} мс", row.ms);
            } else if row.lt {
                value.label = format!("<{:.1} мс", row.ms);
            }
            cache.rows.entry(row.method).or_default().insert(
                row.key,
                Sample {
                    scope: row.scope,
                    measured: row.at,
                    until: now.mono + left,
                    value,
                },
            );
        }
        cache
    }
    pub(super) fn record(
        &mut self,
        method: &str,
        scope: &Scope,
        settings: &Settings,
        key: &str,
        mut value: Latency,
    ) {
        if value.error.is_some() {
            value.milliseconds = None;
        } else if !value
            .milliseconds
            .is_some_and(|ms| ms.is_finite() && ms >= 0.0)
        {
            value = Latency::error("Нет корректного времени ответа");
        }
        let now = Now::get();
        let sample = Sample {
            scope: scope.for_profile(key, settings).into_owned(),
            measured: now.wall,
            until: now.mono + TTL,
            value,
        };
        let persist_new = sample.ms().is_some();
        let previous = self
            .rows
            .entry(method.to_owned())
            .or_default()
            .insert(key.to_owned(), sample);
        self.dirty |= persist_new || previous.is_some_and(|s| s.ms().is_some());
    }
    pub(super) fn get<'a>(
        &'a self,
        method: &str,
        scope: &Scope,
        settings: &Settings,
        key: &str,
        now: Now,
    ) -> Option<&'a Latency> {
        let sample = self.rows.get(method)?.get(key)?;
        (sample.fresh(now) && scope.for_profile(key, settings) == sample.scope)
            .then_some(&sample.value)
    }
    pub(super) fn retain_profiles(&mut self, keys: &HashSet<String>) {
        for bucket in self.rows.values_mut() {
            bucket.retain(|key, s| {
                let keep = keys.contains(key);
                self.dirty |= !keep && s.ms().is_some();
                keep
            });
        }
    }
    pub(super) async fn flush(&mut self, dir: &Path, host: &dyn Host) {
        let now = Now::get();
        for bucket in self.rows.values_mut() {
            bucket.retain(|_, s| {
                let keep = s.fresh(now);
                self.dirty |= !keep && s.ms().is_some();
                keep
            });
        }
        if !self.dirty || self.retry_after.is_some_and(|t| t > now.mono) {
            return;
        }
        let mut saved = Vec::new();
        for (method, bucket) in &self.rows {
            for (key, s) in bucket {
                if let Some(ms) = s.ms() {
                    saved.push(Saved {
                        key: key.clone(),
                        method: method.clone(),
                        scope: s.scope.clone(),
                        at: s.measured,
                        ms,
                        lt: s.value.label.starts_with('<'),
                    });
                }
            }
        }
        if saved.len() > MAX_ROWS {
            saved.sort_unstable_by_key(|s| std::cmp::Reverse(s.at));
            saved.truncate(MAX_ROWS);
        }
        let result = if saved.is_empty() {
            fs::remove_file(dir.join(FILE))
                .or_else(|e| {
                    if e.kind() == std::io::ErrorKind::NotFound {
                        Ok(())
                    } else {
                        Err(e)
                    }
                })
                .map_err(|_| ())
        } else {
            let Ok(plain) = serde_json::to_vec(&saved) else {
                return;
            };
            match host.encrypt(&plain).await {
                Ok(data) if data.len() as u64 <= MAX_BYTES => {
                    atomic_write(&dir.join(FILE), &data).map_err(|_| ())
                }
                _ => Err(()),
            }
        };
        // Failure of a disposable cache cannot block settings, UI, or connections.
        self.dirty = result.is_err();
        self.retry_after = self.dirty.then(|| now.mono + Duration::from_secs(30));
    }
}
