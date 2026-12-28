//! Synthetic, private vaults; all network fixtures bind to loopback. No VPN process or system settings.
use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    models::*,
    parser::parse_uri,
    redaction::SafeLog,
    storage::Repository,
    transport_preferences::TransportPreferences,
    Result,
};
use serde_json::{json, Value};
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering},
    Arc, Mutex,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
    sync::oneshot,
};

const ID: &str = "source-under-test";
const OTHER: &str = "source-other";
const Q: &str = "source-qwdtt";
const A: &str = "trojan://fake-a@alpha.invalid:443#North";
const B: &str = "trojan://fake-b@beta.invalid:443#South";
const B2: &str = "trojan://fake-b-rotated@beta.invalid:443#South";
const C: &str = "trojan://fake-c@gamma.invalid:443#East";
const OLD: &str = "http://127.0.0.1:9/old?key=private-old-383";
const SECOND: &str = "http://127.0.0.1:9/other?key=private-two-543";

#[derive(Default)]
struct Fake {
    connected: bool,
    fail_write: AtomicBool,
    mutations: AtomicUsize,
}
#[async_trait]
impl Host for Fake {
    fn android(&self) -> bool {
        true
    }
    async fn encrypt(&self, bytes: &[u8]) -> Result<Vec<u8>> {
        if self.fail_write.load(Ordering::SeqCst) {
            Err("injected fake write failure".into())
        } else {
            Ok(bytes.to_vec())
        }
    }
    async fn decrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        Ok(b.to_vec())
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(CoreState {
            status: if self.connected {
                "connected"
            } else {
                "disconnected"
            }
            .into(),
            ..Default::default()
        })
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.mutations.fetch_add(1, Ordering::SeqCst);
        Err("unexpected connect".into())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        self.mutations.fetch_add(1, Ordering::SeqCst);
        Err("unexpected disconnect".into())
    }
    async fn startup_network_available(&self) -> bool {
        false
    }
}
async fn fixture(active: bool, old: &str) -> (tempfile::TempDir, Arc<Fake>, Arc<Engine>) {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        connected: active,
        ..Default::default()
    });
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut s = repo.state.clone();
    s.settings.update_on_start = false;
    s.settings.ping_on_start = false;
    s.settings.update_minutes = 0;
    s.settings.auto_server = false;
    s.settings.auto_server_on_network_change = false;
    s.settings.auto_server_minutes = 60;
    let a = parse_uri(A, Some(ID)).unwrap();
    let b = parse_uri(B, Some(ID)).unwrap();
    let other = parse_uri(B, Some(OTHER)).unwrap();
    s.selected = Some(a.key());
    s.server_source = Some(ID.into());
    s.settings.server_exclusions = vec![b.key()];
    s.auto_reserve_overrides.insert(b.key(), true);
    s.settings.profile_transports.insert(
        b.key(),
        TransportPreferences {
            fragment: true,
            ..Default::default()
        },
    );
    s.settings.profile_transports.insert(
        other.key(),
        TransportPreferences {
            mux: "smux".into(),
            ..Default::default()
        },
    );
    s.profiles = vec![a, b, other];
    s.subscriptions = vec![
        Subscription {
            id: ID.into(),
            name: "Keep this name".into(),
            url: old.into(),
            original_link: Some(format!("lunaris://import://{old}")),
            description: Some("old description".into()),
            ..Default::default()
        },
        Subscription {
            id: OTHER.into(),
            name: "Other".into(),
            url: SECOND.into(),
            ..Default::default()
        },
        Subscription {
            id: Q.into(),
            kind: SubscriptionKind::Qwdtt,
            name: "Local".into(),
            url: "qwdtt://config".into(),
            ..Default::default()
        },
    ];
    repo.commit(s).await.unwrap();
    drop(repo);
    let e = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(SafeLog::default())),
    )
    .await
    .unwrap();
    (dir, host, e)
}
// A request cannot complete until the test releases it; identifies stale-fetch/active-state races.
async fn serve(
    body: String,
    status: u16,
) -> (String, oneshot::Receiver<String>, oneshot::Sender<()>) {
    let server = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = server.local_addr().unwrap();
    let (release, wait) = oneshot::channel();
    let (tx, rx) = oneshot::channel();
    tokio::spawn(async move {
        let (mut client, _) = server.accept().await.unwrap();
        let mut bytes = Vec::new();
        let mut b = [0u8; 1024];
        while bytes.len() < 10000 && !bytes.windows(4).any(|s| s == b"\r\n\r\n") {
            let n = client.read(&mut b).await.unwrap();
            if n == 0 {
                break;
            }
            bytes.extend_from_slice(&b[..n]);
        }
        let _ = tx.send(String::from_utf8_lossy(&bytes).into_owned());
        let _ = wait.await;
        let reply=format!("HTTP/1.1 {status} Response\r\nContent-Type: text/plain\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}",body.len());
        let _ = client.write_all(reply.as_bytes()).await;
    });
    (
        format!("http://{address}/new?key=private-preview-748"),
        rx,
        release,
    )
}
async fn preview(e: &Arc<Engine>, body: String) -> (Value, String) {
    let (url, rx, send) = serve(body, 200).await;
    send.send(()).unwrap();
    let summary = e
        .dispatch("preview_subscription_url", json!({"id":ID,"url":url}))
        .await
        .unwrap();
    let headers = rx.await.unwrap().to_lowercase();
    assert!(!headers.contains("x-hwid") && !headers.contains("x-device-model"));
    assert!(!summary.to_string().contains("private-"));
    (summary, url)
}
async fn apply(e: &Arc<Engine>, p: &Value) -> Result<Value> {
    e.dispatch(
        "apply_subscription_url",
        json!({"id":ID,"ticket":p["ticket"]}),
    )
    .await
}
async fn link(e: &Arc<Engine>) -> Value {
    e.dispatch("get_subscription_link", json!({"id":ID}))
        .await
        .unwrap()
}
#[tokio::test]
async fn verify_then_confirm_preserves_source_matches_transport_reserve_and_latest_preferences() {
    let (dir, host, e) = fixture(false, OLD).await;
    let originally = e.snapshot().await;
    let (p, url) = preview(&e, format!("{A}%20renamed\n{B2}\n{B2}\nnot-a-server\n{C}")).await;
    assert_eq!(
        (
            p["before"].as_u64(),
            p["after"].as_u64(),
            p["rejected"].as_u64(),
            p["duplicates"].as_u64()
        ),
        (Some(2), Some(3), Some(1), Some(1))
    );
    assert_eq!(
        (
            p["retained"].as_u64(),
            p["removed"].as_u64(),
            p["added"].as_u64()
        ),
        (Some(2), Some(0), Some(1))
    );
    assert_eq!(link(&e).await, format!("lunaris://import://{OLD}"));
    // A user preference written after the fetch is preserved in the same commit.
    e.dispatch("settings", json!({"ipv6":false})).await.unwrap();
    let out = apply(&e, &p).await.unwrap();
    let state = &out["snapshot"];
    assert_eq!(state["server_source"], ID);
    assert_eq!(state["selected"], originally["selected"]);
    assert_eq!(state["profiles"].as_array().unwrap().len(), 4);
    let latest = parse_uri(B2, Some(ID)).unwrap().key();
    let old = parse_uri(B, Some(ID)).unwrap().key();
    assert!(state["settings"]["server_exclusions"]
        .as_array()
        .unwrap()
        .contains(&json!(latest)));
    let moved = state["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| p["key"] == latest)
        .unwrap();
    assert_eq!(moved["auto_reserve_override"], true);
    assert_eq!(
        state["settings"]["profile_transports"][&latest]["fragment"],
        true
    );
    assert!(state["settings"]["profile_transports"].get(&old).is_none());
    assert_eq!(
        state["settings"]["profile_transports"][parse_uri(B, Some(OTHER)).unwrap().key()]["mux"],
        "smux"
    );
    assert_eq!(state["settings"]["ipv6"], false);
    assert_eq!(state["subscriptions"][0]["name"], "Keep this name");
    assert_eq!(link(&e).await, url);
    assert!(apply(&e, &p).await.is_err());
    assert!(!out.to_string().contains("private-"));
    assert!(!out["snapshot"]["logs"].to_string().contains("fake-"));
    e.shutdown().await.unwrap();
    drop(e);
    let reopened = Repository::open(dir.path().into(), host).await.unwrap();
    assert_eq!(reopened.state.subscriptions[0].url, url);
    assert_eq!(
        reopened.state.selected,
        originally["selected"].as_str().map(str::to_string)
    );
}
#[tokio::test]
async fn duplicate_wrong_kind_invalid_empty_http_errors_and_cancel_leave_old_vault_untouched() {
    let (dir, _, e) = fixture(false, OLD).await;
    let file = dir.path().join("state.enc");
    let bytes = std::fs::read(&file).unwrap();
    let initial = e.snapshot().await;
    for (id, url) in [
        (ID, OLD),
        (ID, SECOND),
        (ID, "qwdtt://config"),
        (Q, OLD),
        (ID, "https://a:b@host.invalid/?private-cred"),
    ] {
        let err = e
            .dispatch("preview_subscription_url", json!({"id":id,"url":url}))
            .await
            .unwrap_err();
        assert!(!err.contains("private") && !err.contains("://"));
    }
    for (status, body) in [(401, A), (200, ""), (200, "invalid://not-a-supported-node")] {
        let (u, _, go) = serve(body.into(), status).await;
        go.send(()).unwrap();
        let error = e
            .dispatch("preview_subscription_url", json!({"id":ID,"url":u}))
            .await
            .unwrap_err();
        assert!(!error.contains(&u) && !error.contains("private-"));
    }
    let (p, _) = preview(&e, C.into()).await;
    e.dispatch(
        "discard_subscription_url",
        json!({"id":ID,"ticket":p["ticket"]}),
    )
    .await
    .unwrap();
    assert!(apply(&e, &p).await.is_err());
    assert_eq!(
        e.snapshot().await["subscriptions"],
        initial["subscriptions"]
    );
    assert_eq!(e.snapshot().await["profiles"], initial["profiles"]);
    assert_eq!(std::fs::read(file).unwrap(), bytes);
    e.shutdown().await.unwrap();
}
#[tokio::test]
async fn active_server_is_never_restarted_or_removed_and_failed_storage_is_atomic() {
    let (dir, host, e) = fixture(true, OLD).await;
    let original = e.snapshot().await;
    let bytes = std::fs::read(dir.path().join("state.enc")).unwrap();
    let (p, _) = preview(&e, C.into()).await;
    assert!(apply(&e, &p)
        .await
        .unwrap_err()
        .contains("текущее подключение"));
    assert_eq!(link(&e).await, format!("lunaris://import://{OLD}"));
    let (p, _) = preview(&e, format!("{A}\n{C}")).await;
    host.fail_write.store(true, Ordering::SeqCst);
    assert!(apply(&e, &p).await.unwrap_err().contains("сохранить"));
    host.fail_write.store(false, Ordering::SeqCst);
    assert_eq!(std::fs::read(dir.path().join("state.enc")).unwrap(), bytes);
    let (p, _) = preview(&e, format!("{A}\n{C}")).await;
    let out = apply(&e, &p).await.unwrap();
    assert_eq!(out["snapshot"]["active"], original["active"]);
    assert_eq!(out["snapshot"]["status"], "connected");
    assert_eq!(host.mutations.load(Ordering::SeqCst), 0);
    e.shutdown().await.unwrap();
}
#[tokio::test]
async fn same_display_name_on_different_endpoint_is_not_a_match() {
    let (_dir, _, e) = fixture(false, OLD).await;
    let impostor = "trojan://fake-new@different.invalid:8443#South";
    let key = parse_uri(impostor, Some(ID)).unwrap().key();
    let (p, _) = preview(&e, impostor.into()).await;
    assert_eq!(
        (
            p["retained"].as_u64(),
            p["removed"].as_u64(),
            p["added"].as_u64()
        ),
        (Some(0), Some(2), Some(1))
    );
    let out = apply(&e, &p).await.unwrap();
    let state = &out["snapshot"];
    assert_eq!(state["selected"], key);
    assert_eq!(state["server_source"], ID);
    assert!(state["settings"]["profile_transports"].get(&key).is_none());
    assert_eq!(state["settings"]["server_exclusions"], json!([]));
    let entry = state["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| p["key"] == key)
        .unwrap();
    assert!(entry["auto_reserve_override"].is_null());
    e.shutdown().await.unwrap();
}
#[tokio::test]
async fn old_refresh_cannot_overwrite_a_replacement_and_deleted_sources_do_not_return() {
    let (old, started, go) = serve(format!("{A}\n{C}"), 200).await;
    let (_dir, _, e) = fixture(false, &old).await;
    let (p, _) = preview(&e, B2.into()).await;
    let refresh = {
        let e = e.clone();
        tokio::spawn(async move { e.dispatch("update_subscription", json!({"id":ID})).await })
    };
    started.await.unwrap();
    let apply_now = {
        let e = e.clone();
        tokio::spawn(async move { apply(&e, &p).await })
    };
    tokio::task::yield_now().await;
    assert!(!apply_now.is_finished());
    go.send(()).unwrap();
    refresh.await.unwrap().unwrap();
    assert!(apply_now.await.unwrap().unwrap_err().contains("устарела"));
    assert_eq!(link(&e).await, format!("lunaris://import://{old}"));
    let (u, started, go) = serve(A.into(), 200).await;
    let in_flight = {
        let e = e.clone();
        tokio::spawn(async move {
            e.dispatch("preview_subscription_url", json!({"id":ID,"url":u}))
                .await
        })
    };
    started.await.unwrap();
    e.dispatch("remove_subscription", json!({"id":ID}))
        .await
        .unwrap();
    go.send(()).unwrap();
    // A retired preview is harmless whether the engine rejects it now or at final confirmation.
    if let Ok(p) = in_flight.await.unwrap() {
        assert!(apply(&e, &p).await.is_err());
    }
    assert!(e.snapshot().await["subscriptions"]
        .as_array()
        .unwrap()
        .iter()
        .all(|s| s["id"] != ID));
    e.shutdown().await.unwrap();
}
