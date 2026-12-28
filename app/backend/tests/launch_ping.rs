//! Offline: test doubles never open a network socket or launch a VPN process.
use async_trait::async_trait;
use lunaris_backend::{config, engine::{Engine, Host}, latency::Latency, models::*, parser, storage::Repository, Result};
use serde_json::json;
use std::{path::Path, sync::{Arc, atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst}}, time::Duration};

#[derive(Default)]
struct Fake {
    offline: AtomicBool, hold: AtomicBool, probes: AtomicUsize, active: AtomicUsize,
    peak: AtomicUsize, connects: AtomicUsize, status_checks: AtomicUsize,
}
struct Active<'a>(&'a AtomicUsize);
impl Drop for Active<'_> {
    fn drop(&mut self) { self.0.fetch_sub(1, SeqCst); }
}
#[async_trait]
impl Host for Fake {
    async fn encrypt(&self, bytes: &[u8]) -> Result<Vec<u8>> { Ok(bytes.to_vec()) }
    async fn decrypt(&self, bytes: &[u8]) -> Result<Vec<u8>> { Ok(bytes.to_vec()) }
    async fn snapshot(&self) -> Result<CoreState> { Ok(Default::default()) }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.connects.fetch_add(1, SeqCst); Ok(Default::default())
    }
    async fn disconnect(&self) -> Result<CoreState> { Ok(Default::default()) }
    async fn startup_network_available(&self) -> bool {
        self.status_checks.fetch_add(1, SeqCst); !self.offline.load(SeqCst)
    }
    async fn probe(&self, _: &Profile, _: &Settings) -> Latency {
        let n = self.active.fetch_add(1, SeqCst) + 1;
        let _d = Active(&self.active);
        self.peak.fetch_max(n, SeqCst);
        self.probes.fetch_add(1, SeqCst);
        if self.hold.load(SeqCst) { std::future::pending::<()>().await; }
        tokio::time::sleep(Duration::from_millis(6)).await;
        Latency::ok(33.0)
    }
}
fn profile(i: usize) -> Profile {
    parser::parse_uri(&format!("trojan://test@server-{i}.example:443#s{i}"), None).unwrap()
}
async fn open(dir: &Path, host: &Arc<Fake>, count: usize, setting: Settings) -> Arc<Engine> {
    {
        let mut r = Repository::open(dir.into(), host.clone()).await.unwrap();
        let mut state = r.state.clone();
        state.settings = setting;
        state.profiles = (0..count).map(profile).collect();
        state.selected = state.profiles.first().map(Profile::key);
        r.commit(state).await.unwrap();
    }
    Engine::new(dir.into(), host.clone(), Default::default()).await.unwrap()
}
async fn wait_for(mut predicate: impl FnMut() -> bool) {
    tokio::time::timeout(Duration::from_secs(8), async {
        while !predicate() { tokio::time::sleep(Duration::from_millis(12)).await; }
    }).await.unwrap()
}
fn real_latency(s: &serde_json::Value) -> Vec<f64> {
    s["latency"].as_object().unwrap().values().map(|x| x["milliseconds"].as_f64().unwrap()).collect()
}
#[test]
fn old_settings_and_mobile_budgets_are_honest() {
    let old: Settings = serde_json::from_value(json!({"latency_method":"incy"})).unwrap();
    assert!(old.ping_on_start);
    assert_eq!(old.core_memory, CoreMemory::System);
    assert_eq!(old.latency_method, "incy");
    assert_eq!(Settings::default().latency_method, "proxy");
    assert!(serde_json::from_value::<Settings>(json!({"core_memory":"unknown"})).is_err());
    let p = profile(0);
    for (mode, budget, native) in [(CoreMemory::System, None, None),
        (CoreMemory::Balanced, Some(128), Some(201_326_592)), (CoreMemory::Low, Some(64), Some(100_663_296))] {
        let mut s = Settings { core_memory: mode, ..Default::default() };
        for checked in [config::android(&p, &s,"local-token","local-pass"),
                        config::android_proxy_probe(&p,&s,"local-token","local-pass")] {
            let cfg = checked.unwrap();
            assert_eq!(cfg["experimental"]["debug"]["memory_limit"].as_u64(), native);
            assert_eq!(cfg["lunaris_core_memory_mib"].as_u64(), budget);
        }
        s.core = "mihomo".into();
        let mh = config::android(&p,&s,"local-token","local-pass").unwrap();
        assert!(mh.get("sever_mihomo").is_some());
        assert!(mh.get("lunaris_core_memory_mib").is_none());
    }
}

#[tokio::test]
async fn launches_once_in_batches_and_keeps_user_choice() {
    for (mode, width, method, millis) in [(CoreMemory::System,4,None,33.0),
        (CoreMemory::Balanced,2,Some("proxy"),33.0), (CoreMemory::Low,1,Some("incy"),10.0)] {
        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(Fake::default());
        let mut settings = Settings { core_memory:mode, ..Settings::default() };
        if let Some(method) = method { settings.latency_method = method.into(); }
        let engine = open(dir.path(),&host,9,settings).await;
        wait_for(|| host.probes.load(SeqCst)==9 && host.active.load(SeqCst)==0).await;
        let snap=engine.snapshot().await;
        assert_eq!(snap["latency_method_used"], method.unwrap_or("proxy"));
        assert_eq!(real_latency(&snap), vec![millis;9]);
        assert_eq!(snap["selected"], profile(0).key());
        assert_eq!(host.peak.load(SeqCst),width);
        assert_eq!(host.connects.load(SeqCst),0);
        tokio::time::sleep(Duration::from_millis(1100)).await;
        assert_eq!(host.probes.load(SeqCst),9);
        engine.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn offline_disabled_and_manual_stop_never_restart_launch_probes() {
    for (offline, enabled) in [(true,true),(false,false)] {
        let dir=tempfile::tempdir().unwrap();let host=Arc::new(Fake::default());
        host.offline.store(offline,SeqCst);
        let engine=open(dir.path(),&host,3,Settings{ping_on_start:enabled,..Default::default()}).await;
        tokio::time::sleep(Duration::from_millis(1200)).await;
        assert_eq!(host.status_checks.load(SeqCst),usize::from(enabled));
        host.offline.store(false,SeqCst);
        tokio::time::sleep(Duration::from_millis(1050)).await;
        assert_eq!(host.probes.load(SeqCst),0);
        assert!(engine.snapshot().await["latency"].as_object().unwrap().is_empty());
        engine.shutdown().await.unwrap();
    }
    let dir=tempfile::tempdir().unwrap();let host=Arc::new(Fake::default());
    host.hold.store(true,SeqCst);
    let engine=open(dir.path(),&host,9,Settings {core_memory:CoreMemory::Low,..Default::default()}).await;
    wait_for(|| host.probes.load(SeqCst)==1).await;
    engine.dispatch("cancel_measure",json!({})).await.unwrap();
    assert_eq!(host.active.load(SeqCst),0);
    tokio::time::sleep(Duration::from_millis(1100)).await;
    assert_eq!(host.probes.load(SeqCst),1);
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn empty_start_waits_for_first_import_but_never_measures_later_imports() {
    let dir=tempfile::tempdir().unwrap();let host=Arc::new(Fake::default());
    let engine=open(dir.path(),&host,0,Settings::default()).await;
    tokio::time::sleep(Duration::from_millis(1100)).await;
    assert_eq!(host.status_checks.load(SeqCst),0);
    engine.dispatch("import",json!({"text":"trojan://test@one.example:443"})).await.unwrap();
    wait_for(|| host.probes.load(SeqCst)==1 && host.active.load(SeqCst)==0).await;
    engine.dispatch("import",json!({"text":"trojan://test@two.example:443"})).await.unwrap();
    tokio::time::sleep(Duration::from_millis(1100)).await;
    assert_eq!(host.probes.load(SeqCst),1);
    engine.shutdown().await.unwrap();
}
