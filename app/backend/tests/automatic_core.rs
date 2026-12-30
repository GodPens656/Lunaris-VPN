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
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    Arc, Mutex,
};
use std::time::Duration;

#[derive(Default)]
struct Fake {
    android: bool,
    state: Mutex<CoreState>,
    probes: Mutex<Vec<(String, String)>>,
    starts: Mutex<Vec<(String, String, bool)>>,
    seen_variants: Mutex<Vec<(String, bool, String)>>,
    actual_variants: Mutex<Vec<(String, bool, String)>>,
    mux_only: AtomicBool,
    compare_cores: bool,
    plain_mihomo_unavailable: bool,
    fail_mihomo_start: bool,
    blocked: AtomicBool,
    fail: AtomicBool,
    delayed: AtomicBool,
    denied: AtomicBool,
    permission_wait_ms: AtomicU64,
    stale_snapshot_until_connected: AtomicBool,
    returned: AtomicBool,
    probe_release: tokio::sync::Notify,
}
#[async_trait]
impl Host for Fake {
    fn android(&self) -> bool {
        self.android
    }
    async fn encrypt(&self, bytes: &[u8]) -> Result<Vec<u8>> {
        Ok(bytes.iter().map(|b| b ^ 0x7d).collect())
    }
    async fn decrypt(&self, bytes: &[u8]) -> Result<Vec<u8>> {
        self.encrypt(bytes).await
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(self.state.lock().unwrap().clone())
    }
    async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
        assert!(matches!(p.protocol(), "vless" | "trojan" | "hysteria2"));
        self.starts
            .lock()
            .unwrap()
            .push((p.key(), s.core.clone(), s.verify_connection));
        let transport = s
            .profile_transports
            .get(&p.key())
            .cloned()
            .unwrap_or_default();
        self.actual_variants.lock().unwrap().push((
            s.core.clone(),
            transport.fragment,
            transport.mux,
        ));
        tokio::time::sleep(Duration::from_millis(
            self.permission_wait_ms.load(Ordering::SeqCst),
        ))
        .await;
        if self.denied.load(Ordering::SeqCst) {
            return Err("Разрешение VPN не выдано. diagnostic only".into());
        }
        if self.fail_mihomo_start && s.core == "mihomo" {
            return Err("synthetic startup failed".into());
        }
        let status = if self.delayed.load(Ordering::SeqCst) {
            "connecting"
        } else {
            "connected"
        };
        let state = CoreState {
            status: status.into(),
            ..Default::default()
        };
        if !self.stale_snapshot_until_connected.load(Ordering::SeqCst) {
            *self.state.lock().unwrap() = state.clone();
        }
        self.returned.store(true, Ordering::SeqCst);
        Ok(state)
    }
    async fn disconnect(&self) -> Result<CoreState> {
        let state = CoreState::default();
        *self.state.lock().unwrap() = state.clone();
        Ok(state)
    }
    async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
        assert!(matches!(p.protocol(), "vless" | "trojan" | "hysteria2"));
        assert_ne!(s.core, "xray");
        self.probes.lock().unwrap().push((p.key(), s.core.clone()));
        let transport = s
            .profile_transports
            .get(&p.key())
            .cloned()
            .unwrap_or_default();
        self.seen_variants.lock().unwrap().push((
            s.core.clone(),
            transport.fragment,
            transport.mux.clone(),
        ));
        if self.blocked.load(Ordering::SeqCst) {
            self.probe_release.notified().await;
        }
        if self.fail.load(Ordering::SeqCst) {
            return Latency::error("failed synthetic probe");
        }
        if self.plain_mihomo_unavailable && s.core == "mihomo" && transport.mux == "off" {
            return Latency::error("plain Mihomo unavailable");
        }
        if self.compare_cores {
            return match (p.name.as_str(), s.core.as_str()) {
                ("A", "sing-box") => Latency::ok(50.),
                ("A", "mihomo") if transport.mux == "smux" => Latency::ok(8.),
                ("A", _) => Latency::ok(30.),
                ("B", "sing-box") => Latency::ok(70.),
                ("B", _) => Latency::ok(1.),
                _ => Latency::error("unknown server"),
            };
        }
        // A slower server in source A only works with Mihomo; faster B only
        // works with sing-box. No internet or native executable is involved.
        if self.mux_only.load(Ordering::SeqCst) {
            return if s.core == "sing-box" && transport.mux == "xray" && !transport.fragment {
                Latency::ok(8.)
            } else {
                Latency::error("synthetic mux-only server")
            };
        }
        match (p.name.as_str(), s.core.as_str()) {
            ("A", "mihomo") => Latency::ok(80.0),
            ("B", "sing-box-only") => Latency::ok(5.0),
            _ => Latency::error("synthetic core mismatch"),
        }
    }
}
fn profiles() -> Vec<Profile> {
    let a = parser::parse_uri(
        "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=tls#A",
        Some("source-a".into()),
    )
    .unwrap();
    let b = parser::parse_uri(
        "trojan://synthetic@127.0.0.1:8443#B",
        Some("source-b".into()),
    )
    .unwrap();
    vec![a, b]
}
async fn build(
    fake: Arc<Fake>,
    lite: bool,
    manual: bool,
) -> (tempfile::TempDir, Arc<Engine>, Vec<String>) {
    let dir = tempfile::tempdir().unwrap();
    let mut repo = Repository::open_with_edition(dir.path().into(), fake.clone(), lite)
        .await
        .unwrap();
    let mut state = repo.state.clone();
    state.profiles = profiles();
    let keys = state.profiles.iter().map(Profile::key).collect::<Vec<_>>();
    state.selected = Some(keys[1].clone());
    state.settings.ping_on_start = false;
    state.settings.update_on_start = false;
    if manual {
        state.settings.auto_server = false;
    }
    repo.commit(state).await.unwrap();
    drop(repo);
    let engine = Engine::new_with_edition(dir.path().into(), fake, Default::default(), lite)
        .await
        .unwrap();
    (dir, engine, keys)
}
async fn wait_for(engine: &Arc<Engine>, predicate: impl Fn(&Value) -> bool) -> Value {
    tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let value = engine.dispatch("snapshot", json!({})).await.unwrap();
            if predicate(&value) {
                return value;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("engine did not publish expected state")
}
#[tokio::test]
async fn fast_auto_uses_only_mihomo_and_remembers_confirmed_result() {
    let fake = Arc::new(Fake::default());
    let (dir, engine, keys) = build(fake.clone(), true, false).await;
    assert_eq!(engine.snapshot().await["server_source"], "all");
    engine.dispatch("connect", json!({})).await.unwrap();
    let connected = wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(connected["active"], keys[0]);
    assert_eq!(connected["settings"]["core"], "mihomo");
    assert_eq!(connected["automatic_core_config"]["core"], "mihomo");
    assert_eq!(connected["automatic_core"], true);
    assert_eq!(connected["core_selecting"], false);
    assert!(connected["connection_error_code"].is_null());
    assert_eq!(
        fake.starts.lock().unwrap().as_slice(),
        &[(keys[0].clone(), "mihomo".into(), true)]
    );
    let probes = fake.probes.lock().unwrap().clone();
    assert!(probes.contains(&(keys[0].clone(), "mihomo".into())));
    assert!(probes.contains(&(keys[1].clone(), "mihomo".into())));
    assert_eq!(connected["settings"]["fast_auto_server"], true);
    assert!(probes.iter().all(|(_, core)| core == "mihomo"));
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), fake).await.unwrap();
    assert_eq!(
        repo.state.automatic_core_configs[&keys[0]].recipe,
        lunaris_backend::models::AutomaticCoreRecipe::Mihomo
    );
    assert_eq!(repo.state.settings.core, "mihomo");
}
#[tokio::test]
async fn fast_auto_compares_remaining_cores_when_plain_mihomo_is_unavailable() {
    let fake = Arc::new(Fake {
        compare_cores: true,
        plain_mihomo_unavailable: true,
        ..Default::default()
    });
    let (_dir, engine, keys) = build(fake.clone(), true, false).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    let connected = wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(connected["active"], keys[0]);
    let probes = fake.probes.lock().unwrap().clone();
    assert!(probes[..2].iter().all(|(_, core)| core == "mihomo"));
    assert!(probes[2..4].iter().all(|(_, core)| core == "sing-box"));
    assert_eq!(connected["automatic_core_config"]["core"], "mihomo");
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn hybrid_picks_the_server_then_only_its_fastest_core_is_started() {
    let fake = Arc::new(Fake { compare_cores: true, ..Default::default() });
    let (_dir, engine, keys) = build(fake.clone(), true, false).await;
    engine.dispatch("settings", json!({"fast_auto_server": false})).await.unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    let connected = wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(connected["active"], keys[0]);
    let probes = fake.probes.lock().unwrap().clone();
    assert!(probes[..2].iter().all(|(_, core)| core == "sing-box"));
    assert!(probes[2..].iter().all(|(key, _)| key == &keys[0]));
    assert!(probes.iter().any(|(_, core)| core == "sing-box-only"));
    assert_eq!(fake.actual_variants.lock().unwrap().as_slice(),
        &[("mihomo".into(), false, "smux".into())]);
    engine.shutdown().await.unwrap();
}
#[tokio::test]
async fn failed_fastest_core_retries_the_original_hybrid_on_the_same_server() {
    let fake = Arc::new(Fake {
        compare_cores: true,
        fail_mihomo_start: true,
        ..Default::default()
    });
    let (_dir, engine, keys) = build(fake.clone(), true, false).await;
    engine.dispatch("settings", json!({"fast_auto_server": false})).await.unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    let connected = wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(connected["active"], keys[0]);
    assert_eq!(fake.starts.lock().unwrap().as_slice(), &[
        (keys[0].clone(), "mihomo".into(), true),
        (keys[0].clone(), "sing-box".into(), true),
    ]);
    engine.shutdown().await.unwrap();
}
#[tokio::test]
async fn lite_waits_for_android_connected_and_denied_does_not_save_core() {
    let fake = Arc::new(Fake {
        android: true,
        ..Default::default()
    });
    fake.delayed.store(true, Ordering::SeqCst);
    let (dir, engine, keys) = build(fake.clone(), true, true).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    let started = wait_for(&engine, |v| {
        !fake.starts.lock().unwrap().is_empty() && v["status"] == "connecting"
    })
    .await;
    assert_eq!(started["core_selecting"], false);
    assert_eq!(
        fake.starts.lock().unwrap()[0],
        (keys[1].clone(), "sing-box-only".into(), true)
    );
    // The verified proxy isn't itself proof that actual Android VPN is connected.
    engine.dispatch("disconnect", json!({})).await.unwrap();
    fake.denied.store(true, Ordering::SeqCst);
    engine.dispatch("connect", json!({})).await.unwrap();
    let failed = wait_for(&engine, |v| v["status"] == "error").await;
    assert_eq!(failed["connection_error_code"], "permission_denied");
    assert_eq!(failed["core_selecting"], false);
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), fake).await.unwrap();
    assert!(repo.state.automatic_core_configs.is_empty());
}
#[tokio::test]
async fn lite_android_waits_then_confirms_and_manual_override_has_no_automatic_probe() {
    let fake = Arc::new(Fake {
        android: true,
        ..Default::default()
    });
    fake.delayed.store(true, Ordering::SeqCst);
    let (dir, engine, keys) = build(fake.clone(), true, true).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |v| {
        fake.returned.load(Ordering::SeqCst)
            && !fake.starts.lock().unwrap().is_empty()
            && v["status"] == "connecting"
            && v["core_selecting"] == false
    })
    .await;
    *fake.state.lock().unwrap() = CoreState {
        status: "connected".into(),
        ..Default::default()
    };
    wait_for(&engine, |v| v["status"] == "connected").await;
    engine.dispatch("disconnect", json!({})).await.unwrap();
    // Exact same profile verifies its saved recipe once rather than rerunning the cycle.
    fake.delayed.store(false, Ordering::SeqCst);
    let probes = fake.probes.lock().unwrap().len();
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(fake.probes.lock().unwrap().len(), probes + 1);
    let probes = probes + 1;
    assert_eq!(
        fake.starts.lock().unwrap()[1],
        (keys[1].clone(), "sing-box-only".into(), true)
    );
    engine.dispatch("disconnect", json!({})).await.unwrap();
    engine
        .dispatch("settings", json!({"core":"mihomo"}))
        .await
        .unwrap();
    assert_eq!(engine.snapshot().await["automatic_core"], false);
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |v| v["status"] == "connected").await;
    assert_eq!(fake.probes.lock().unwrap().len(), probes);
    assert_eq!(
        fake.starts.lock().unwrap()[2],
        (keys[1].clone(), "mihomo".into(), false)
    );
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), fake).await.unwrap();
    assert!(repo.state.automatic_core_configs.is_empty());
}
#[tokio::test]
async fn lite_core_selection_cancel_and_unreachable_are_truthful() {
    let fake = Arc::new(Fake::default());
    fake.blocked.store(true, Ordering::SeqCst);
    let (_dir, engine, _) = build(fake.clone(), true, true).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    let state = wait_for(&engine, |v| v["core_selecting"] == true).await;
    assert_eq!(state["status"], "connecting");
    assert!(engine
        .dispatch("settings", json!({"core":"sing-box-only"}))
        .await
        .is_err());
    let stopped = engine.dispatch("toggle", json!({})).await.unwrap();
    assert_eq!(stopped["status"], "disconnected");
    assert_eq!(stopped["core_selecting"], false);
    assert!(stopped["connection_error_code"].is_null());
    assert!(fake.starts.lock().unwrap().is_empty());
    fake.blocked.store(false, Ordering::SeqCst);
    fake.fail.store(true, Ordering::SeqCst);
    engine.dispatch("connect", json!({})).await.unwrap();
    let failure = wait_for(&engine, |v| v["status"] == "error").await;
    assert_eq!(failure["connection_error_code"], "all_cores_failed");
    assert!(fake
        .probes
        .lock()
        .unwrap()
        .iter()
        .any(|(_, core)| core == "sing-box-only"));
    assert_eq!(failure["core_selecting"], false);
    assert!(fake.starts.lock().unwrap().is_empty());
    engine.shutdown().await.unwrap();
}
#[tokio::test]
async fn ordinary_edition_new_install_keeps_direct_manual_core_connection() {
    let fake = Arc::new(Fake::default());
    let (_dir, engine, keys) = build(fake.clone(), false, true).await;
    assert_eq!(engine.snapshot().await["automatic_core"], false);
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |v| v["status"] == "connected").await;
    assert!(fake.probes.lock().unwrap().is_empty());
    assert_eq!(
        fake.starts.lock().unwrap()[0],
        (keys[1].clone(), "mihomo".into(), false)
    );
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn lite_long_android_permission_dialog_starts_fresh_service_binding_grace() {
    let fake = Arc::new(Fake {
        android: true,
        ..Default::default()
    });
    fake.delayed.store(true, Ordering::SeqCst);
    fake.permission_wait_ms.store(5_000, Ordering::SeqCst);
    fake.stale_snapshot_until_connected
        .store(true, Ordering::SeqCst);
    let (_dir, engine, _) = build(fake.clone(), true, true).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |_| !fake.starts.lock().unwrap().is_empty()).await;
    tokio::time::advance(Duration::from_secs(5)).await;
    wait_for(&engine, |_| fake.returned.load(Ordering::SeqCst)).await;
    // The old service still says disconnected. Its grace begins only at
    // the real native start, even after a five-second permission delay.
    let waiting = engine.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!(waiting["status"], "connecting");
    assert!(waiting["connection_error_code"].is_null());
    *fake.state.lock().unwrap() = CoreState {
        status: "connected".into(),
        ..Default::default()
    };
    wait_for(&engine, |v| v["status"] == "connected").await;
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn lite_does_not_certify_an_old_core_probe_after_settings_change() {
    let fake = Arc::new(Fake::default());
    fake.blocked.store(true, Ordering::SeqCst);
    let (dir, engine, _) = build(fake.clone(), true, true).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    wait_for(&engine, |_| !fake.probes.lock().unwrap().is_empty()).await;
    engine
        .dispatch("settings", json!({"ipv6":true}))
        .await
        .unwrap();
    fake.blocked.store(false, Ordering::SeqCst);
    fake.probe_release.notify_one();
    wait_for(&engine, |v| v["status"] == "error").await;
    assert!(fake.starts.lock().unwrap().is_empty());
    engine.shutdown().await.unwrap();
    drop(engine);
    let restored = Repository::open(dir.path().into(), fake).await.unwrap();
    assert!(restored.state.settings.ipv6);
    assert!(restored.state.automatic_core_configs.is_empty());
}

// Complete ordered variant cycle → actual start → private recipe persistence →
// cached exact variant rechecked at its proper priority on restart. Manual settings stay unchanged.
#[tokio::test]
async fn restart_verifies_saved_mux_recipe_without_rewriting_manual_transport() {
    use lunaris_backend::models::AutomaticCoreRecipe;
    use lunaris_backend::transport_preferences::TransportPreferences;
    let fake = Arc::new(Fake {
        mux_only: AtomicBool::new(true),
        ..Default::default()
    });
    let (dir, e, keys) = build(fake.clone(), true, true).await;
    e.shutdown().await.unwrap();
    drop(e);
    let mut repo = Repository::open(dir.path().into(), fake.clone())
        .await
        .unwrap();
    let mut state = repo.state.clone();
    state.settings.profile_transports.insert(
        keys[1].clone(),
        TransportPreferences {
            fragment: true,
            mux: "yamux".into(),
            streams: 6,
            ..Default::default()
        },
    );
    let baseline = state.settings.clone();
    repo.commit(state).await.unwrap();
    drop(repo);
    let e = Engine::new_with_edition(dir.path().into(), fake.clone(), Default::default(), true)
        .await
        .unwrap();
    e.dispatch("connect", json!({})).await.unwrap();
    let snap = wait_for(&e, |v| v["status"] == "connected").await;
    assert_eq!(snap["automatic_core_config"]["mux"], "xray");
    assert_eq!(snap["automatic_core_config"]["fragment"], false);
    assert_eq!(snap["settings"]["core"], baseline.core);
    let seen = fake.seen_variants.lock().unwrap().clone();
    assert_eq!(
        seen.iter()
            .map(|(c, f, m)| (c.as_str(), *f, m.as_str()))
            .collect::<Vec<_>>(),
        vec![
            ("sing-box-only", false, "off"),
            ("sing-box-only", true, "off"),
            ("sing-box-only", false, "smux"),
            ("mihomo", false, "off"),
            ("mihomo", false, "smux"),
            ("sing-box", false, "off"),
            ("sing-box", true, "off"),
            ("sing-box", false, "xray"),
        ]
    );
    assert_eq!(fake.actual_variants.lock().unwrap().last(), Some(&seen[7]));
    e.shutdown().await.unwrap();
    drop(e);
    let repo = Repository::open(dir.path().into(), fake.clone())
        .await
        .unwrap();
    assert_eq!(repo.state.settings, baseline);
    assert_eq!(
        repo.state.automatic_core_configs[&keys[1]].recipe,
        AutomaticCoreRecipe::HybridMux
    );
    drop(repo);
    fake.seen_variants.lock().unwrap().clear();
    let e = Engine::new_with_edition(dir.path().into(), fake.clone(), Default::default(), true)
        .await
        .unwrap();
    e.dispatch("connect", json!({})).await.unwrap();
    wait_for(&e, |v| v["status"] == "connected").await;
    assert_eq!(&*fake.seen_variants.lock().unwrap(), &seen);
    e.shutdown().await.unwrap();
    drop(e);
    let repo = Repository::open(dir.path().into(), fake.clone())
        .await
        .unwrap();
    assert_eq!(repo.state.settings, baseline);
}
