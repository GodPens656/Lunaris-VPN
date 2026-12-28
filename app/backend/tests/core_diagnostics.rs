use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings},
    parser, storage::Repository, Result,
};
use serde_json::{json, Value};
use std::sync::{Arc, Mutex, atomic::{AtomicBool, AtomicUsize, Ordering}};
use std::time::Duration;

const PRIVATE: &str = "private-fixture-marker host-fixture.invalid /private-fixture/path";
const SERVER: &str = "fixture-secret-server-name";
const URL: &str = "https://fixture-secret.invalid/private";
const UUID: &str = "11111111-1111-4111-8111-111111111111";

#[derive(Default)]
struct Fake {
    state: Mutex<CoreState>,
    android: bool,
    delayed: AtomicBool,
    native_error: AtomicBool,
    hold: AtomicBool,
    timeout_first: AtomicBool,
    calls: AtomicUsize,
}
#[async_trait]
impl Host for Fake {
    fn android(&self) -> bool { self.android }
    async fn startup_network_available(&self) -> bool { false }
    async fn encrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        Ok(b.iter().map(|x| x ^ 0x55).collect())
    }
    async fn decrypt(&self, b: &[u8]) -> Result<Vec<u8>> { self.encrypt(b).await }
    async fn snapshot(&self) -> Result<CoreState> { Ok(self.state.lock().unwrap().clone()) }
    async fn disconnect(&self) -> Result<CoreState> {
        *self.state.lock().unwrap() = Default::default();
        Ok(Default::default())
    }
    async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
        let n = self.calls.fetch_add(1, Ordering::SeqCst);
        if p.protocol() == "qwdtt" { assert_eq!(s.core,"sing-box"); return Latency::ok(10.); }
        if self.hold.load(Ordering::SeqCst) ||
            (self.timeout_first.load(Ordering::SeqCst) && n == 0) {
            return std::future::pending().await;
        }
        let transport = s.profile_transports.get(&p.key()).cloned().unwrap_or_default();
        if s.core == "mihomo" && transport.mux == "smux" {
            return Latency::ok(10.);
        }
        Latency::error(&format!("TLS handshake failed {PRIVATE} {URL} {UUID} {SERVER}"))
    }
    async fn connect(&self, _: &Profile, settings: &Settings) -> Result<CoreState> {
        assert!(settings.verify_connection);
        if self.native_error.load(Ordering::SeqCst) {
            return Err(format!("connection refused {PRIVATE} {URL} {UUID} {SERVER}"));
        }
        let state = CoreState {
            status: if self.delayed.load(Ordering::SeqCst) { "connecting" } else { "connected" }.into(),
            ..Default::default()
        };
        *self.state.lock().unwrap() = state.clone();
        Ok(state)
    }
}
async fn build(fake: Arc<Fake>, multi: bool) -> (tempfile::TempDir, Arc<Engine>) {
    let dir = tempfile::tempdir().unwrap();
    let mut repo = Repository::open_with_edition(dir.path().into(), fake.clone(), true).await.unwrap();
    let mut state = repo.state.clone();
    let profile = parser::parse_uri(&format!("vless://{UUID}@host-fixture.invalid:443?security=tls#{SERVER}"), None).unwrap();
    state.profiles = vec![profile.clone()];
    if multi {
        state.profiles.push(parser::parse_uri("trojan://synthetic-private-password@other.invalid:443#OtherFixture", None).unwrap());
    }
    state.selected = Some(profile.key());
    state.settings.auto_server = multi;
    state.settings.ping_on_start = false;
    state.settings.update_on_start = false;
    state.settings.auto_dns = false;
    repo.commit(state).await.unwrap();
    drop(repo);
    let engine = Engine::new_with_edition(dir.path().into(), fake, Default::default(), true).await.unwrap();
    (dir, engine)
}
fn logs(v: &Value) -> String {
    let lines = v["logs"].as_array().unwrap().iter().map(|v| v.as_str().unwrap()).collect::<Vec<_>>();
    let result = lines.join("\n");
    for secret in ["private-fixture-marker", "host-fixture.invalid", "/private-fixture/path", URL, UUID, SERVER, "synthetic-private-password"] {
        assert!(!result.contains(secret), "console leaked synthetic secret: {secret}");
    }
    result
}
async fn wait_for(e: &Arc<Engine>, f: impl Fn(&Value) -> bool) -> Value {
    tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let v = e.dispatch("snapshot", json!({})).await.unwrap();
            if f(&v) { return v; }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    }).await.expect("engine did not publish expected state")
}

#[tokio::test]
async fn selected_mux_logged_only_after_actual_success_and_saved_recipe_rechecked() {
    let fake = Arc::new(Fake::default());
    let (_dir,e)=build(fake.clone(),false).await;
    e.dispatch("connect",json!({})).await.unwrap();
    let v=wait_for(&e,|v| v["status"]=="connected").await;
    let a=logs(&v);
    for marker in ["Concord", "пропущен", "Mihomo (обычный режим)", "ошибка защищённого соединения", "Mihomo (MUX)", "Выбрано ядро: Mihomo (MUX)", "Подключение подтверждено; итоговое ядро: Mihomo (MUX)"] {
        assert!(a.contains(marker), "missing {marker}: {a}");
    }
    let n=fake.calls.load(Ordering::SeqCst);
    e.dispatch("disconnect",json!({})).await.unwrap();
    e.dispatch("connect",json!({})).await.unwrap();
    let b=logs(&wait_for(&e,|v| v["status"]=="connected").await);
    assert!(b.contains("сохранённая конфигурация Mihomo (MUX) — проверяем"));
    assert_eq!(fake.calls.load(Ordering::SeqCst),n*2);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn native_failure_does_not_claim_verified_core_and_does_not_leak() {
    let fake=Arc::new(Fake::default());
    fake.native_error.store(true,Ordering::SeqCst);
    let (_dir,e)=build(fake,false).await;
    e.dispatch("connect",json!({})).await.unwrap();
    let text=logs(&wait_for(&e,|v| v["status"]=="error").await);
    assert!(text.contains("Выбрано ядро: Mihomo (MUX)"));
    assert!(text.contains("VPN не подключён: сетевое соединение не установлено"), "{text}");
    assert!(!text.contains("Подключение подтверждено"));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn interrupted_probe_console_reports_cancellation() {
    let fake=Arc::new(Fake::default());
    fake.hold.store(true,Ordering::SeqCst);
    let (_dir,e)=build(fake.clone(),false).await;
    e.dispatch("connect",json!({})).await.unwrap();
    wait_for(&e,|_| fake.calls.load(Ordering::SeqCst)>0).await;
    let text=logs(&e.dispatch("disconnect",json!({})).await.unwrap());
    assert!(text.contains("подбор отменён до завершения"), "{text}");
    assert!(!text.contains("Выбрано ядро"));
    e.shutdown().await.unwrap();
}

#[tokio::test(start_paused=true)]
async fn timeout_is_logged_and_next_recipe_can_succeed() {
    let fake=Arc::new(Fake::default());
    fake.timeout_first.store(true,Ordering::SeqCst);
    let (_dir,e)=build(fake.clone(),false).await;
    e.dispatch("connect",json!({})).await.unwrap();
    wait_for(&e,|_| fake.calls.load(Ordering::SeqCst)>0).await;
    tokio::time::advance(Duration::from_secs(49)).await;
    let text=logs(&wait_for(&e,|v| v["status"]=="connected").await);
    assert!(text.contains("sing-box (обычный режим) — тайм-аут проверки (48 с)"), "{text}");
    assert!(text.contains("Подключение подтверждено; итоговое ядро: Mihomo (MUX)"));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn batched_preview_shows_stage_counts_without_claiming_connection() {
    let fake=Arc::new(Fake::default());
    let (_dir,e)=build(fake.clone(),true).await;
    e.dispatch("select_auto_server",json!({"source":"all"})).await.unwrap();
    let v=wait_for(&e,|v| v["auto_selecting"]==false && !v["auto_server_result"].is_null()).await;
    let text=logs(&v);
    assert!(text.contains("кандидатов: 2"), "{text}");
    assert!(text.contains("успешных: 0, проблем: 2"));
    assert!(text.contains("успешных: 2, проблем: 0"));
    assert!(text.contains("Предварительно выбран сервер; подходящее ядро: Mihomo (MUX)"));
    assert!(!text.contains("Подключение подтверждено"));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn android_delayed_failure_stays_unconfirmed_and_is_sanitized() {
    let fake=Arc::new(Fake{android:true,..Default::default()});
    fake.delayed.store(true,Ordering::SeqCst);
    let (_dir,e)=build(fake.clone(),false).await;
    e.dispatch("connect",json!({})).await.unwrap();
    let waiting=wait_for(&e,|v| v["status"]=="connecting" && !v["core_selecting"].as_bool().unwrap() && logs(v).contains("Ожидаем подтверждения запуска VPN")).await;
    assert!(!logs(&waiting).contains("Подключение подтверждено"));
    *fake.state.lock().unwrap()=CoreState{status:"error".into(),error:Some(format!("TLS handshake {PRIVATE} {URL}")),..Default::default()};
    let failed=wait_for(&e,|v| v["status"]=="error").await;
    let text=logs(&failed);
    assert!(text.contains("VPN не подключён: ошибка защищённого соединения"), "{text}");
    assert!(!text.contains("Подключение подтверждено"));
    e.shutdown().await.unwrap();
}
#[tokio::test]
async fn special_qwdtt_adapter_is_not_mislabeled_as_selected_ordinary_recipe() {
    let dir = tempfile::tempdir().unwrap();
    let fake=Arc::new(Fake::default());
    let mut repo=Repository::open_with_edition(dir.path().into(),fake.clone(),true).await.unwrap();
    let mut state=repo.state.clone();
    let profile=Profile{
        name:SERVER.into(),source_id:None,
        outbound:json!({"type":"qwdtt","server":"host-fixture.invalid","server_port":56000}),
        options:json!({"password":"synthetic-private-password","hashes":[],"workers":1}),
    };
    state.selected=Some(profile.key());
    state.profiles=vec![profile];
    state.settings.auto_server=true;
    state.settings.ping_on_start=false;
    state.settings.update_on_start=false;
    state.settings.auto_dns=false;
    repo.commit(state).await.unwrap();
    drop(repo);
    let e=Engine::new_with_edition(dir.path().into(),fake,Default::default(),true).await.unwrap();
    e.dispatch("connect",json!({})).await.unwrap();
    let v=wait_for(&e,|v| v["status"]=="connected").await;
    let text=logs(&v);
    assert!(text.contains("qWDTT: отдельный адаптер, проверка Proxy GET"), "{text}");
    assert!(text.contains("qWDTT: подключение подтверждено, используется встроенный адаптер sing-box"), "{text}");
    assert!(!text.contains("Выбрано ядро:"));
    assert!(v["automatic_core_config"].is_null());
    e.shutdown().await.unwrap();
}