//! Offline tests via the Engine commands used by the Compose Android/desktop clients.
//! The fake host does not resolve a name, open a socket, or start a VPN.
use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings},
    Result,
};
use serde_json::{json, Value};
use std::{
    fs,
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst},
        Arc,
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

#[derive(Default)]
struct Fake {
    probes: AtomicUsize,
    ms: AtomicUsize,
    hold: AtomicBool,
    fail: AtomicBool,
}
fn transform(data: &[u8]) -> Vec<u8> {
    data.iter().map(|b| b ^ 0x5a).collect()
}
#[async_trait]
impl Host for Fake {
    async fn encrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        Ok(transform(x))
    }
    async fn decrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        Ok(transform(x))
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        panic!("no actual VPN")
    }
    async fn disconnect(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
    async fn probe(&self, _: &Profile, _: &Settings) -> Latency {
        self.probes.fetch_add(1, SeqCst);
        if self.hold.load(SeqCst) {
            std::future::pending::<()>().await;
        }
        if self.fail.load(SeqCst) {
            Latency::error("diagnostic with private details")
        } else {
            Latency::ok(self.ms.load(SeqCst) as f64)
        }
    }
}
const LINKS: &str = "trojan://never-store-first@first.invalid:443#First\ntrojan://never-store-second@second.invalid:443#Second";
const FILE: &str = "ping-cache-v1.enc";
async fn open(dir: &Path, host: &Arc<Fake>) -> Arc<Engine> {
    Engine::new(dir.into(), host.clone(), Default::default())
        .await
        .unwrap()
}
async fn setup(dir: &Path, host: &Arc<Fake>) -> (Arc<Engine>, Vec<String>) {
    host.ms.store(330, SeqCst);
    let e = open(dir, host).await;
    e.dispatch(
        "settings",
        json!({"ping_on_start":false,"latency_method":"proxy"}),
    )
    .await
    .unwrap();
    let s = e.dispatch("import", json!({"text":LINKS})).await.unwrap();
    let keys = s["snapshot"]["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .map(|r| r["key"].as_str().unwrap().to_owned())
        .collect();
    (e, keys)
}
async fn done(e: &Engine) -> Value {
    for _ in 0..2000 {
        tokio::task::yield_now().await;
        let s = e.snapshot().await;
        if s["measuring"] == false {
            return s;
        }
    }
    panic!("measurement did not complete");
}
async fn measure(e: &Arc<Engine>, keys: &[String]) -> Value {
    e.dispatch("measure", json!({"keys":keys})).await.unwrap();
    done(e).await
}
fn number(s: &Value, key: &str) -> Option<f64> {
    s["latency"][key]["milliseconds"].as_f64()
}

#[tokio::test(start_paused = true)]
async fn boundary_is_600_seconds_from_each_completion_not_last_read_or_other_measurement() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let (e, k) = setup(dir.path(), &h).await;
    assert_eq!(number(&measure(&e, &k[..1]).await, &k[0]), Some(330.0));
    tokio::time::advance(Duration::from_secs(300)).await;
    h.ms.store(550, SeqCst);
    assert_eq!(number(&measure(&e, &k[1..]).await, &k[0]), Some(330.0));
    tokio::time::advance(Duration::from_millis(299_999)).await;
    let s = e.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!(
        (number(&s, &k[0]), number(&s, &k[1])),
        (Some(330.0), Some(550.0))
    );
    tokio::time::advance(Duration::from_millis(1)).await;
    let s = e.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!((number(&s, &k[0]), number(&s, &k[1])), (None, Some(550.0)));
    tokio::time::advance(Duration::from_secs(300)).await;
    assert_eq!(number(&e.snapshot().await, &k[1]), None);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn rerun_preserves_other_display_values_but_not_current_progress_failures_or_http_scope() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let (e, k) = setup(dir.path(), &h).await;
    let s = measure(&e, &k).await;
    assert_eq!(s["measure_completed"], 2);
    h.hold.store(true, SeqCst);
    let s = e.dispatch("measure", json!({"keys":[k[0]]})).await.unwrap();
    assert_eq!(s["measuring"], true);
    assert_eq!(s["measure_completed"], 0);
    assert_eq!(s["measure_total"], 1);
    assert_eq!(
        (number(&s, &k[0]), number(&s, &k[1])),
        (Some(330.), Some(330.))
    );
    e.dispatch("cancel_measure", json!({})).await.unwrap();
    h.hold.store(false, SeqCst);
    e.dispatch("settings", json!({"latency_method":"incy"}))
        .await
        .unwrap();
    assert_eq!(number(&e.snapshot().await, &k[0]), None);
    let s = measure(&e, &k[..1]).await;
    assert_eq!(s["latency"][&k[0]]["label"], "≈ 100.0 мс");
    assert_eq!(number(&s, &k[1]), None);
    let s = e
        .dispatch("settings", json!({"latency_method":"proxy"}))
        .await
        .unwrap();
    assert_eq!(
        (number(&s, &k[0]), number(&s, &k[1])),
        (Some(330.0), Some(330.0))
    );
    let changed = e
        .dispatch(
            "settings",
            json!({"probe_url":"https://other.invalid/probe"}),
        )
        .await
        .unwrap();
    assert_eq!(number(&changed, &k[0]), None);
    measure(&e, &k).await;
    // Editing the transport of A must not invalidate B or treat A as the same route.
    let mut transports = json!({});
    transports[&k[0]] = json!({"mux":"smux"});
    let s = e
        .dispatch("settings", json!({"profile_transports":transports}))
        .await
        .unwrap();
    assert_eq!((number(&s, &k[0]), number(&s, &k[1])), (None, Some(330.0)));
    h.fail.store(true, SeqCst);
    let s = measure(&e, &k[1..]).await;
    assert_eq!(
        s["latency"][&k[1]]["error"],
        "diagnostic with private details"
    );
    assert_eq!(number(&s, &k[1]), None);
    e.shutdown().await.unwrap();
    drop(e);
    let e = open(dir.path(), &h).await;
    assert!(e.snapshot().await["latency"].get(&k[1]).is_none());
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn survives_relaunch_offline_without_secrets_then_startup_only_fills_missing_profiles() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let (e, k) = setup(dir.path(), &h).await;
    measure(&e, &k[..1]).await;
    e.dispatch("settings", json!({"ping_on_start":true}))
        .await
        .unwrap();
    e.shutdown().await.unwrap();
    drop(e);
    let disk = fs::read(dir.path().join(FILE)).unwrap();
    let raw = String::from_utf8(transform(&disk)).unwrap();
    for secret in [
        "first.invalid",
        "second.invalid",
        "never-store",
        "First",
        "http://",
        "https://",
        "trojan",
    ] {
        assert!(!raw.contains(secret));
    }
    assert!(serde_json::from_slice::<Value>(&disk).is_err());
    let before = h.probes.load(SeqCst);
    let e = open(dir.path(), &h).await;
    let restored = e.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!(
        (number(&restored, &k[0]), number(&restored, &k[1])),
        (Some(330.), None)
    );
    assert_eq!(h.probes.load(SeqCst), before);
    tokio::time::timeout(Duration::from_secs(6), async {
        while number(&e.snapshot().await, &k[1]).is_none() {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(h.probes.load(SeqCst), before + 1);
    let s = e
        .dispatch("remove_profile", json!({"key":k[0]}))
        .await
        .unwrap();
    assert_eq!(number(&s, &k[0]), None);
    let s = e.dispatch("import", json!({"text":LINKS})).await.unwrap();
    assert_eq!(number(&s["snapshot"], &k[0]), None);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn stale_future_and_corrupt_sidecar_never_restore_or_block_private_settings() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let (e, k) = setup(dir.path(), &h).await;
    measure(&e, &k).await;
    e.shutdown().await.unwrap();
    drop(e);
    let path = dir.path().join(FILE);
    let mut disk: Vec<Value> =
        serde_json::from_slice(&transform(&fs::read(&path).unwrap())).unwrap();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64;
    disk[0]["at"] = json!(now - 600_000);
    disk[1]["at"] = json!(now + 300_000);
    fs::write(&path, transform(&serde_json::to_vec(&disk).unwrap())).unwrap();
    for bad in [false, true] {
        if bad {
            fs::write(&path, b"broken cache").unwrap();
        }
        let e = open(dir.path(), &h).await;
        let s = e.snapshot().await;
        assert!(s["latency"].as_object().unwrap().is_empty());
        assert_eq!(s["profiles"].as_array().unwrap().len(), 2);
        e.shutdown().await.unwrap();
        drop(e);
    }
}

#[tokio::test(start_paused = true)]
async fn relaunch_keeps_only_the_remaining_time_not_ten_new_minutes() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let (e, k) = setup(dir.path(), &h).await;
    measure(&e, &k[..1]).await;
    e.shutdown().await.unwrap();
    drop(e);
    let path = dir.path().join(FILE);
    let mut disk: Vec<Value> =
        serde_json::from_slice(&transform(&fs::read(&path).unwrap())).unwrap();
    // Age just this synthetic record: at restart it has roughly 10 seconds left.
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64;
    disk[0]["at"] = json!(now - 590_000);
    fs::write(&path, transform(&serde_json::to_vec(&disk).unwrap())).unwrap();
    let e = open(dir.path(), &h).await;
    tokio::time::advance(Duration::from_secs(8)).await;
    assert_eq!(number(&e.snapshot().await, &k[0]), Some(330.0));
    tokio::time::advance(Duration::from_secs(3)).await;
    assert_eq!(number(&e.snapshot().await, &k[0]), None);
    e.shutdown().await.unwrap();
}
