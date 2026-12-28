//! Display/routing policy for a real, per-profile HTTP GET probe.
use crate::{
    engine::Host,
    latency::Latency,
    models::{Profile, Settings},
};
use futures_util::{stream, stream::BoxStream, StreamExt};

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProxyTiming {
    Raw,
    Incy,
}

/// Default for new settings or an absent method in old saved settings.
pub(crate) const DEFAULT_METHOD: &str = "proxy";

/// Repair only this preference while reading storage. An explicitly saved valid
/// mode remains untouched; invalid live UI commands still fail normal validation.
pub(crate) fn normalize_saved_method(state: &mut serde_json::Value) {
    if let Some(method) = state.pointer_mut("/settings/latency_method") {
        if !method.as_str().is_some_and(valid_method) {
            *method = serde_json::Value::String(DEFAULT_METHOD.to_owned());
        }
    }
}

pub(crate) fn valid_method(method: &str) -> bool {
    matches!(method, "tcp" | "icmp") || ProxyTiming::from_method(method).is_some()
}

impl ProxyTiming {
    pub(crate) fn from_method(method: &str) -> Option<Self> {
        match method {
            "proxy" => Some(Self::Raw),
            "incy" => Some(Self::Incy),
            _ => None,
        }
    }

    pub(crate) fn allows(self, protocol: &str) -> bool {
        // Only ordinary VPN profiles go to the Incy proxy probe. Do not silently
        // substitute a direct URL check, another transport or an unknown profile.
        self == Self::Raw || matches!(protocol, "vless" | "trojan" | "hysteria2")
    }

    fn result(self, mut result: Latency) -> Latency {
        if self == Self::Raw {
            return result;
        }
        if result.error.is_some() {
            result.milliseconds = None;
            return result;
        }
        let Some(raw) = result.milliseconds.filter(|t| t.is_finite() && *t >= 0.0) else {
            return Latency::error("Нет корректного времени ответа");
        };
        // https://docs.incy.cc/premium-api/#ping documents GET / ~3.3, not ICMP.
        // Our GET measures to response headers. Formatting/rounding are local.
        let ms = if raw > 0.0 { (raw / 3.3).max(1.0) } else { 0.0 };
        Latency {
            label: format!("≈ {ms:.1} мс"),
            milliseconds: Some(ms),
            error: None,
        }
    }
}

/// All manual and automatic GET measurements use the same path. Dropping this
/// stream drops the existing probe leases; estimation never spawns another job.
pub(crate) fn measurements<'a>(
    mode: ProxyTiming,
    host: &'a dyn Host,
    profiles: Vec<(String, Profile)>,
    settings: &'a Settings,
    active: Option<&str>,
) -> BoxStream<'a, (String, Latency)> {
    let (allowed, rejected): (Vec<_>, Vec<_>) = profiles
        .into_iter()
        .partition(|(_, profile)| mode.allows(profile.protocol()));
    let rejected = stream::iter(rejected.into_iter().map(|(key, _)| {
        (
            key,
            Latency::error("Incy Ping недоступен для этого типа профиля"),
        )
    }));
    let (mut current, others): (Vec<_>, Vec<_>) = allowed
        .into_iter()
        .partition(|(key, _)| Some(key.as_str()) == active);
    let current = stream::iter(current.pop()).then(move |(key, _)| async move {
        (
            key,
            host.probe_active(settings, mode == ProxyTiming::Incy).await,
        )
    });
    let other = if others.is_empty() {
        stream::empty().boxed()
    } else {
        host.probe_many(others, settings)
    };
    rejected
        .chain(
            stream::select(current, other).map(move |(key, measured)| (key, mode.result(measured))),
        )
        .boxed()
}

#[cfg(test)]
mod tests;
