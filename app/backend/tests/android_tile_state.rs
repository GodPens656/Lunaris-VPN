//! The passive Quick Settings protocol is deliberately much smaller than the UI snapshot.
use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    models::{CoreState, Profile, Settings},
    redaction::SafeLog,
    storage::Repository,
    Result,
};
use serde_json::json;
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc, Mutex,
};

#[derive(Default)]
struct TileHost {
    snapshots: AtomicUsize,
    connections: AtomicUsize,
}
#[async_trait]
impl Host for TileHost {
    fn android(&self) -> bool {
        true
    }
    async fn startup_network_available(&self) -> bool {
        false
    }
    async fn encrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        Ok(b.to_vec())
    }
    async fn decrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        Ok(b.to_vec())
    }
    async fn snapshot(&self) -> Result<CoreState> {
        self.snapshots.fetch_add(1, Ordering::SeqCst);
        Ok(CoreState::default())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.connections.fetch_add(1, Ordering::SeqCst);
        Err("no network in this test".into())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        self.connections.fetch_add(1, Ordering::SeqCst);
        Err("no VPN in this test".into())
    }
}
#[tokio::test]
async fn passive_reads_are_non_sensitive_and_never_query_or_start_the_vpn() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(TileHost::default());
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut s = repo.state.clone();
    s.settings.ping_on_start = false;
    s.settings.update_on_start = false;
    s.settings.update_minutes = 0;
    s.settings.auto_server = false;
    s.settings.auto_server_on_network_change = false;
    repo.commit(s).await.unwrap();
    drop(repo);
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(SafeLog::default())),
    )
    .await
    .unwrap();
    let before = host.snapshots.load(Ordering::SeqCst);
    assert_eq!(
        engine
            .dispatch("quick_tile_state", json!({}))
            .await
            .unwrap(),
        json!({"status":"disconnected","has_target":false})
    );
    let out = engine
        .dispatch(
            "import",
            json!({"text":"trojan://fake-tile-secret@host.invalid:443#SecretServer"}),
        )
        .await
        .unwrap();
    let state = out.get("snapshot").unwrap_or(&out);
    let key = state["selected"].as_str().unwrap();
    engine.dispatch("select", json!({"key":key})).await.unwrap();
    for auto in [false, true] {
        engine
            .dispatch("settings", json!({"auto_server":auto}))
            .await
            .unwrap();
        for _ in 0..3 {
            assert_eq!(
                engine
                    .dispatch("quick_tile_state", json!({}))
                    .await
                    .unwrap(),
                json!({"status":"disconnected","has_target":true})
            );
        }
    }
    assert_eq!(host.snapshots.load(Ordering::SeqCst), before);
    assert_eq!(host.connections.load(Ordering::SeqCst), 0);
    assert_eq!(
        engine
            .dispatch("quick_tile_refresh", json!({}))
            .await
            .unwrap(),
        json!({"status":"disconnected","has_target":true})
    );
    assert_eq!(host.snapshots.load(Ordering::SeqCst), before + 1);
    assert_eq!(host.connections.load(Ordering::SeqCst), 0);
    engine.shutdown().await.unwrap();
}
