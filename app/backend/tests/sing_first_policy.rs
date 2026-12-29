//! Public-API regression tests. All network and operating-system actions use a recording fake.
use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings},
    parser,
    storage::Repository,
    Result,
};
use serde_json::{json, Value};
use std::sync::{Arc, Mutex};
use std::time::Duration;

#[derive(Clone, Copy, PartialEq)]
enum Scenario {
    CachedFallback,
    NativeRecovered,
    LaunchFailure,
    PermissionDenied,
}

#[derive(Clone, Debug)]
struct Call {
    start: bool,
    name: String,
    core: String,
}

struct Fake {
    scenario: Mutex<Scenario>,
    calls: Mutex<Vec<Call>>,
    state: Mutex<CoreState>,
}
impl Fake {
    fn new(scenario: Scenario) -> Self {
        Self {
            scenario: Mutex::new(scenario),
            calls: Default::default(),
            state: Default::default(),
        }
    }
    fn record(&self, start: bool, p: &Profile, s: &Settings) {
        self.calls.lock().unwrap().push(Call {
            start,
            name: p.name.clone(),
            core: s.core.clone(),
        });
    }
}
#[async_trait]
impl Host for Fake {
    async fn encrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        Ok(x.iter().map(|b| b ^ 0x11).collect())
    }
    async fn decrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        self.encrypt(x).await
    }
    async fn startup_network_available(&self) -> bool {
        false
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(self.state.lock().unwrap().clone())
    }
    async fn probe_active(&self, _: &Settings, _: bool) -> Latency {
        Latency::ok(9.0)
    }
    async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
        self.record(false, p, s);
        let plain = s
            .profile_transports
            .get(&p.key())
            .map_or(true, |v| !v.fragment && v.mux == "off");
        let native = s.core == "sing-box-only" && plain;
        let mihomo = s.core == "mihomo" && plain;
        let ok = match *self.scenario.lock().unwrap() {
            Scenario::CachedFallback => p.name == "A" && mihomo,
            Scenario::NativeRecovered => (p.name == "A" && mihomo) || (p.name == "B" && native),
            Scenario::LaunchFailure | Scenario::PermissionDenied => {
                p.name == "R" || (p.name == "A" && (native || mihomo))
            }
        };
        if ok {
            // Exercise the real native start and its failure even after core comparison.
            Latency::ok(if native { 1. } else { 20. })
        } else {
            Latency::error("synthetic transport unavailable")
        }
    }
    async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
        self.record(true, p, s);
        if p.name == "A" && s.core == "sing-box-only" {
            match *self.scenario.lock().unwrap() {
                Scenario::LaunchFailure => return Err("synthetic transport startup failed".into()),
                Scenario::PermissionDenied => return Err("Разрешение VPN не выдано.".into()),
                _ => {}
            }
        }
        let state = CoreState {
            status: "connected".into(),
            ..Default::default()
        };
        *self.state.lock().unwrap() = state.clone();
        Ok(state)
    }
    async fn disconnect(&self) -> Result<CoreState> {
        let state = CoreState::default();
        *self.state.lock().unwrap() = state.clone();
        Ok(state)
    }
}

async fn engine(host: Arc<Fake>, names: &[&str]) -> (tempfile::TempDir, Arc<Engine>) {
    let dir = tempfile::tempdir().unwrap();
    let mut repo = Repository::open_with_edition(dir.path().into(), host.clone(), true)
        .await
        .unwrap();
    let mut st = repo.state.clone();
    st.profiles = names
        .iter()
        .map(|&name| {
            let scheme = if name == "R" { "hysteria2" } else { "trojan" };
            let mut p = parser::parse_uri(
                &format!("{scheme}://fixture@{}.invalid:443", name.to_lowercase()),
                None,
            )
            .unwrap();
            p.name = name.to_owned();
            p
        })
        .collect();
    st.selected = Some(st.profiles[0].key());
    st.server_source = Some("all".into());
    st.automatic_core = true;
    st.settings.auto_server = true;
    st.settings.ping_on_start = false;
    st.settings.update_on_start = false;
    st.settings.update_minutes = 0;
    st.settings.auto_server_on_network_change = false;
    st.settings.latency_method = "proxy".into();
    st.settings.auto_dns = false;
    repo.commit(st).await.unwrap();
    drop(repo);
    let e = Engine::new_with_edition(dir.path().into(), host, Default::default(), true)
        .await
        .unwrap();
    (dir, e)
}

async fn connect(e: &Arc<Engine>) -> Value {
    e.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let v = e.dispatch("snapshot", json!({})).await.unwrap();
            if matches!(v["status"].as_str(), Some("connected" | "error")) {
                return v;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("auto-connect reached a terminal state")
}

#[tokio::test]
async fn cached_mihomo_on_one_primary_does_not_skip_native_on_another_after_restart() {
    let h = Arc::new(Fake::new(Scenario::CachedFallback));
    let (dir, e) = engine(h.clone(), &["A", "B", "R"]).await;
    assert_eq!(connect(&e).await["status"], "connected");
    assert!(h
        .calls
        .lock()
        .unwrap()
        .iter()
        .any(|c| c.start && c.name == "A" && c.core == "mihomo"));
    e.dispatch("disconnect", json!({})).await.unwrap();
    e.shutdown().await.unwrap();
    drop(e);
    *h.scenario.lock().unwrap() = Scenario::NativeRecovered;
    h.calls.lock().unwrap().clear();
    let e = Engine::new_with_edition(dir.path().into(), h.clone(), Default::default(), true)
        .await
        .unwrap();
    assert_eq!(connect(&e).await["status"], "connected");
    let calls = h.calls.lock().unwrap().clone();
    assert!(
        calls
            .iter()
            .all(|c| c.name != "R" && (c.core != "mihomo" || c.name == "B")),
        "{calls:?}"
    );
    let starts: Vec<_> = calls
        .iter()
        .filter(|c| c.start)
        .map(|c| c.name.as_str())
        .collect();
    assert_eq!(starts, ["B"]);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn successful_native_probe_but_failed_real_start_tries_primary_fallback_before_reserve() {
    for names in [&["A", "R"][..], &["A", "B", "R"][..]] {
        let h = Arc::new(Fake::new(Scenario::LaunchFailure));
        let (_dir, e) = engine(h.clone(), names).await;
        assert_eq!(connect(&e).await["status"], "connected");
        let calls = h.calls.lock().unwrap().clone();
        let starts: Vec<_> = calls
            .iter()
            .filter(|c| c.start)
            .map(|c| c.core.as_str())
            .collect();
        assert_eq!(starts, ["sing-box-only", "mihomo"], "{calls:?}");
        assert!(calls.iter().all(|c| c.name != "R"), "{calls:?}");
        assert!(
            calls.iter().filter(|c| c.start).all(|c| c.name == "A"),
            "{calls:?}"
        );
        e.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn permission_denied_after_native_probe_stops_without_more_kernel_or_reserve_attempts() {
    let h = Arc::new(Fake::new(Scenario::PermissionDenied));
    let (_dir, e) = engine(h.clone(), &["A", "R"]).await;
    assert_eq!(connect(&e).await["status"], "error");
    let calls = h.calls.lock().unwrap().clone();
    assert!(
        calls
            .iter()
            .all(|c| c.name == "A" && (!c.start || c.core == "sing-box-only")),
        "{calls:?}"
    );
    assert_eq!(calls.iter().filter(|c| c.start).count(), 1);
    e.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_keeps_working_native_without_probing_lower_cores_or_caching_partial_failures() {
    // A could work on Mihomo; B already has a confirmed, working native tunnel.
    let h = Arc::new(Fake::new(Scenario::NativeRecovered));
    let (_dir, e) = engine(h.clone(), &["A", "B", "R"]).await;
    e.dispatch(
        "settings",
        json!({"auto_server_minutes":1, "keep_working_auto_server":true}),
    )
    .await
    .unwrap();
    let before = connect(&e).await;
    assert_eq!(before["status"], "connected");
    let key = |n: &str| {
        before["profiles"]
            .as_array()
            .unwrap()
            .iter()
            .find(|p| p["name"] == n)
            .unwrap()["key"]
            .as_str()
            .unwrap()
            .to_owned()
    };
    let a = key("A");
    let b = key("B");
    assert_eq!(before["active"], b);
    h.calls.lock().unwrap().clear();
    tokio::time::advance(Duration::from_secs(61)).await;
    let after = tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let v = e.dispatch("snapshot", json!({})).await.unwrap();
            if v["latency"][&b]["milliseconds"].as_f64() == Some(9.) && v["measuring"] == false {
                return v;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("periodic active probe must finish");
    let calls = h.calls.lock().unwrap().clone();
    assert!(
        !calls.is_empty(),
        "ordinary peer A participates in native stage"
    );
    assert!(
        calls
            .iter()
            .all(|c| !c.start && c.name == "A" && matches!(c.core.as_str(), "sing-box" | "sing-box-only")),
        "{calls:?}"
    );
    assert_eq!(after["active"], b);
    assert!(
        after["latency"].get(a.as_str()).is_none(),
        "A was not tested on every engine; do not cache it as down"
    );
    e.shutdown().await.unwrap();
}
