//! Offline integration coverage of the priority policy through public dispatch.
//! Every connection/probe is a recording fake; no native VPN, DNS or remote I/O.
use async_trait::async_trait;
use futures_util::{
    stream::{self, BoxStream},
    StreamExt,
};
use lunaris_backend::{
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings, Subscription},
    parser,
    storage::Repository,
    Result,
};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};
use tokio::sync::Semaphore;

struct Fake {
    android: bool,
    state: Arc<Mutex<CoreState>>,
    active: Arc<Mutex<Option<String>>>,
    unavailable: Mutex<BTreeSet<String>>,
    incomplete: Mutex<BTreeSet<String>>,
    errors: Mutex<BTreeMap<String, String>>,
    delayed: Mutex<BTreeMap<String, CoreState>>,
    hold_name: Mutex<Option<String>>,
    entered: Semaphore,
    release: Semaphore,
    retry: AtomicBool,
    short_timeout: AtomicBool,
    probe_limits: Mutex<Vec<u64>>,
    events: Mutex<Vec<(String, String, String)>>,
}
impl Fake {
    fn new(android: bool) -> Self {
        Self {
            android,
            state: Arc::new(Mutex::new(CoreState::default())),
            active: Arc::new(Mutex::new(None)),
            unavailable: Default::default(),
            incomplete: Default::default(),
            errors: Default::default(),
            delayed: Default::default(),
            hold_name: Default::default(),
            entered: Semaphore::new(0),
            release: Semaphore::new(0),
            retry: AtomicBool::new(true),
            short_timeout: AtomicBool::new(false),
            probe_limits: Mutex::new(Vec::new()),
            events: Default::default(),
        }
    }
    fn set_unavailable(&self, names: &[&str]) {
        *self.unavailable.lock().unwrap() = names.iter().map(|n| n.to_string()).collect();
    }
    fn record(&self, event: &str, name: &str, core: &str) {
        self.events
            .lock()
            .unwrap()
            .push((event.into(), name.into(), core.into()));
    }
    fn sample(&self, name: &str) -> Latency {
        if self.unavailable.lock().unwrap().contains(name) {
            Latency::error("synthetic link down")
        } else {
            Latency::ok(match name {
                "R" => 1.,
                "Q" => 2.,
                "P2" => 90.,
                _ => 80.,
            })
        }
    }
    fn probes(&self) -> Vec<String> {
        self.events
            .lock()
            .unwrap()
            .iter()
            .filter(|(event, _, _)| event == "probe")
            .map(|(_, n, _)| n.clone())
            .collect()
    }
    fn starts(&self) -> Vec<String> {
        self.events
            .lock()
            .unwrap()
            .iter()
            .filter(|(event, _, _)| event == "start")
            .map(|(_, n, _)| n.clone())
            .collect()
    }
    fn clear(&self) {
        self.events.lock().unwrap().clear();
    }
}
#[async_trait]
impl Host for Fake {
    fn android(&self) -> bool {
        self.android
    }
    async fn startup_network_available(&self) -> bool {
        false
    }
    async fn encrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        Ok(x.iter().map(|b| b ^ 0x7d).collect())
    }
    async fn decrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        self.encrypt(x).await
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(self.state.lock().unwrap().clone())
    }
    async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
        self.record("start", &p.name, &s.core);
        if let Some(e) = self.errors.lock().unwrap().get(&p.name).cloned() {
            return Err(e);
        }
        *self.active.lock().unwrap() = Some(p.name.clone());
        let delayed = self.delayed.lock().unwrap().get(&p.name).cloned();
        if let Some(terminal) = delayed {
            let c = CoreState {
                status: "connecting".into(),
                ..Default::default()
            };
            *self.state.lock().unwrap() = c.clone();
            let state = self.state.clone();
            let active = self.active.clone();
            tokio::spawn(async move {
                tokio::time::sleep(Duration::from_millis(250)).await;
                *active.lock().unwrap() = None;
                *state.lock().unwrap() = terminal;
            });
            return Ok(c);
        }
        let c = CoreState {
            status: "connected".into(),
            ..Default::default()
        };
        *self.state.lock().unwrap() = c.clone();
        Ok(c)
    }
    async fn disconnect(&self) -> Result<CoreState> {
        *self.active.lock().unwrap() = None;
        let c = CoreState::default();
        *self.state.lock().unwrap() = c.clone();
        Ok(c)
    }
    async fn auto_retry_allowed(&self) -> bool {
        self.retry.load(Ordering::SeqCst)
            && matches!(
                self.state.lock().unwrap().status.as_str(),
                "disconnected" | "error"
            )
    }
    async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
        self.record("probe", &p.name, &s.core);
        self.probe_limits.lock().unwrap().push(s.server_timeout_secs);
        if self.short_timeout.load(Ordering::SeqCst) && s.server_timeout_secs < 5 {
            return Latency::error("Истекло время ожидания ответа HTTP");
        }
        let hold = self.hold_name.lock().unwrap().as_ref() == Some(&p.name);
        if hold {
            self.entered.add_permits(1);
            self.release.acquire().await.unwrap().forget();
        }
        self.sample(&p.name)
    }
    async fn probe_active(&self, _: &Settings, _: bool) -> Latency {
        let n = self.active.lock().unwrap().clone().unwrap_or_default();
        self.record("active-probe", &n, "");
        self.sample(&n)
    }
    fn probe_many<'a>(
        &'a self,
        profiles: Vec<(String, Profile)>,
        settings: &'a Settings,
    ) -> BoxStream<'a, (String, Latency)> {
        let missing = self.incomplete.lock().unwrap().clone();
        stream::iter(
            profiles
                .into_iter()
                .filter(move |(_, p)| !missing.contains(&p.name)),
        )
        .then(move |(k, p)| async move { (k, self.probe(&p, settings).await) })
        .boxed()
    }
}
fn regular(name: &str, src: &str) -> Profile {
    let mut p = parser::parse_uri(
        &format!("trojan://synthetic@{}.invalid:443", name.to_lowercase()),
        Some(src.into()),
    )
    .unwrap();
    p.name = name.into();
    p
}
fn reserve(src: &str) -> Profile {
    let mut p = parser::parse_uri(
        "hysteria2://synthetic@r.invalid:443?insecure=0&sni=r.invalid",
        Some(src.into()),
    )
    .unwrap();
    p.name = "R".into();
    p
}
fn special(src: &str) -> Profile {
    Profile {
        name: "Q".into(),
        source_id: Some(src.into()),
        outbound: json!({"type":"qwdtt","server":"q.invalid","server_port":56000}),
        options: json!({"password":"synthetic-only","hashes":[],"workers":1}),
    }
}
fn key(s: &Value, name: &str) -> String {
    s["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| p["name"] == name)
        .unwrap()["key"]
        .as_str()
        .unwrap()
        .into()
}
fn row<'a>(s: &'a Value, name: &str) -> &'a Value {
    s["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| p["name"] == name)
        .unwrap()
}
async fn new_engine(
    h: Arc<Fake>,
    lite: bool,
    automatic: bool,
    profiles: Vec<Profile>,
    source: &str,
) -> (tempfile::TempDir, Arc<Engine>) {
    let dir = tempfile::tempdir().unwrap();
    let mut repo = Repository::open_with_edition(dir.path().into(), h.clone(), lite)
        .await
        .unwrap();
    let mut state = repo.state.clone();
    state.selected = profiles.first().map(Profile::key);
    state.subscriptions = profiles
        .iter()
        .filter_map(|p| p.source_id.clone())
        .collect::<BTreeSet<_>>()
        .into_iter()
        .map(|id| Subscription {
            name: id.clone(),
            id,
            url: "https://fixture.invalid/sub".into(),
            ..Default::default()
        })
        .collect();
    state.profiles = profiles;
    state.server_source = Some(source.into());
    state.automatic_core = automatic;
    state.settings.auto_server = true;
    state.settings.auto_dns = false;
    state.settings.latency_method = "proxy".into();
    state.settings.ping_on_start = false;
    state.settings.update_on_start = false;
    state.settings.update_minutes = 0;
    state.settings.auto_server_minutes = 1;
    repo.commit(state).await.unwrap();
    drop(repo);
    let e = Engine::new_with_edition(dir.path().into(), h, Default::default(), lite)
        .await
        .unwrap();
    (dir, e)
}
async fn wait_for(e: &Arc<Engine>, f: impl Fn(&Value) -> bool) -> Value {
    tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let s = e.dispatch("snapshot", json!({})).await.unwrap();
            if f(&s) {
                return s;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("expected terminal state")
}
async fn choose(e: &Arc<Engine>, src: &str) -> Value {
    e.dispatch("select_auto_server", json!({"source":src}))
        .await
        .unwrap();
    wait_for(e, |s| s["auto_selecting"] == false).await
}
async fn connect(e: &Arc<Engine>) -> Value {
    e.dispatch("connect", json!({})).await.unwrap();
    wait_for(e, |s| {
        matches!(s["status"].as_str(), Some("connected" | "error"))
    })
    .await
}
async fn priority(e: &Arc<Engine>, key: &str, reserve: Value) -> Value {
    e.dispatch("set_server_reserve", json!({"key":key,"reserve":reserve}))
        .await
        .unwrap()
}

fn loopback(mut p: Profile, port: u16) -> Profile {
    p.outbound["server"] = json!("127.0.0.1");
    p.outbound["server_port"] = json!(port);
    p
}

#[tokio::test]
async fn short_get_timeout_retries_at_user_limit_without_changing_settings() {
    let live = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let p = loopback(regular("P", "one"), live.local_addr().unwrap().port());
    let h = Arc::new(Fake::new(false));
    h.short_timeout.store(true, Ordering::SeqCst);
    let (_dir, e) = new_engine(h.clone(), true, true, vec![p], "one").await;
    let s = connect(&e).await;
    assert_eq!(s["status"], "connected");
    assert_eq!(s["settings"]["server_timeout_secs"], 5);
    // Short ranking, full retry, isolated confirmation with original settings.
    assert_eq!(*h.probe_limits.lock().unwrap(), [1, 5, 5]);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn silent_primary_gets_full_proxy_pass_before_any_reserve_socket_is_opened() {
    let closed = tokio::net::TcpSocket::new_v4().unwrap();
    closed.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let live = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let udp = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let profiles = vec![
        loopback(regular("P", "one"), closed.local_addr().unwrap().port()),
        loopback(regular("P2", "one"), live.local_addr().unwrap().port()),
        loopback(reserve("one"), udp.local_addr().unwrap().port()),
    ];
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(h.clone(), true, true, profiles, "one").await;
    let s = e.snapshot().await;
    priority(&e, &key(&s, "P2"), json!(true)).await;
    assert_eq!(choose(&e, "one").await["auto_server_result"], key(&s, "P"));
    assert_eq!(h.probes(), ["P"]);
    assert!(tokio::time::timeout(Duration::from_millis(50), live.accept()).await.is_err());
    let mut packet = [0; 2048];
    assert_eq!(udp.try_recv(&mut packet).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);

    h.clear();
    h.set_unavailable(&["P"]);
    assert_eq!(connect(&e).await["active"], key(&s, "P2"));
    assert!(udp.try_recv(&mut packet).unwrap() >= 1200);
    let probes = h.probes();
    assert_eq!(probes.first().unwrap(), "P");
    assert!(probes.iter().any(|name| name == "P2"));
    assert!(!probes.iter().any(|name| name == "R"));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn fast_proxy_filters_closed_tcp_and_silent_udp_then_retries_all_on_tcp_blackout() {
    let live = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let silent = tokio::net::UdpSocket::bind(live.local_addr().unwrap()).await.unwrap();
    let closed = tokio::net::TcpSocket::new_v4().unwrap();
    closed.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let profiles = vec![
        loopback(regular("P", "one"), live.local_addr().unwrap().port()),
        loopback(regular("P2", "one"), closed.local_addr().unwrap().port()),
        loopback(reserve("one"), silent.local_addr().unwrap().port()),
    ];
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(h.clone(), true, true, profiles, "one").await;
    let s = e.snapshot().await;
    priority(&e, &key(&s, "R"), json!(false)).await;
    assert_eq!(choose(&e, "one").await["auto_server_result"], key(&s, "P"));
    assert_eq!(h.probes(), ["P"]);
    let mut packet = [0; 2048];
    assert!(silent.try_recv(&mut packet).unwrap() >= 1200);
    drop(live);
    h.clear();
    assert_eq!(connect(&e).await["active"], key(&s, "R"));
    for name in ["P", "P2", "R"] {
        assert!(h.probes().iter().any(|n| n == name));
    }
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn exact_protocol_defaults_edit_restart_reset_and_manual_selection() {
    for (android, lite) in [(false, false), (true, true)] {
        let h = Arc::new(Fake::new(android));
        let mut misleading = regular("P", "one");
        misleading.name = "Hysteria2 qWDTT (ordinary)".into();
        let (dir, e) = new_engine(
            h.clone(),
            lite,
            false,
            vec![misleading, reserve("one"), special("two")],
            "all",
        )
        .await;
        let s = e.snapshot().await;
        let r = key(&s, "R");
        let q = key(&s, "Q");
        let p = key(&s, "Hysteria2 qWDTT (ordinary)");
        assert_eq!(row(&s, "R")["auto_reserve"], true);
        assert_eq!(row(&s, "Q")["auto_reserve"], true);
        assert_eq!(row(&s, "Hysteria2 qWDTT (ordinary)")["auto_reserve"], false);
        assert!(row(&s, "Q")["auto_reserve_override"].is_null());
        assert_eq!(
            row(&priority(&e, &r, json!(false)).await, "R")["auto_reserve_override"],
            false
        );
        priority(&e, &p, json!(true)).await;
        assert_eq!(
            row(&priority(&e, &q, json!(false)).await, "Q")["auto_reserve"],
            false
        );
        assert_eq!(
            row(&priority(&e, &q, Value::Null).await, "Q")["auto_reserve"],
            true
        );
        assert!(e
            .dispatch(
                "set_server_reserve",
                json!({"key":"missing","reserve":true})
            )
            .await
            .is_err());
        e.shutdown().await.unwrap();
        drop(e);
        let e = Engine::new_with_edition(dir.path().into(), h.clone(), Default::default(), lite)
            .await
            .unwrap();
        let s = e.snapshot().await;
        assert_eq!(row(&s, "R")["auto_reserve"], false);
        assert_eq!(row(&s, "Hysteria2 qWDTT (ordinary)")["auto_reserve"], true);
        e.dispatch("set_server_exclusion", json!({"key":q,"excluded":true}))
            .await
            .unwrap();
        e.dispatch("select", json!({"key":q})).await.unwrap();
        assert_eq!(connect(&e).await["active"], q);
        assert_eq!(h.starts(), ["Q"]);
        assert!(h.probes().is_empty());
        e.dispatch("disconnect", json!({})).await.unwrap();
        let s = e.dispatch("reset_settings", json!({})).await.unwrap();
        assert_eq!(row(&s, "R")["auto_reserve"], true);
        assert_eq!(row(&s, "Hysteria2 qWDTT (ordinary)")["auto_reserve"], false);
        assert_eq!(row(&s, "Q")["auto_reserve"], true);
        assert!(row(&s, "R")["auto_reserve_override"].is_null());
        e.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn preview_never_compares_fast_reserve_with_live_primary_and_never_escapes_source() {
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(
        h.clone(),
        false,
        false,
        vec![
            regular("P", "one"),
            reserve("one"),
            regular("Outside", "two"),
            special("two"),
        ],
        "one",
    )
    .await;
    let s = e.snapshot().await;
    let p = key(&s, "P");
    let r = key(&s, "R");
    assert_eq!(choose(&e, "one").await["auto_server_result"], p);
    assert_eq!(h.probes(), ["P"]);
    h.clear();
    h.set_unavailable(&["P"]);
    assert_eq!(choose(&e, "one").await["auto_server_result"], r);
    assert_eq!(h.probes(), ["P", "R"]);
    h.clear();
    e.dispatch("set_server_exclusion", json!({"key":r,"excluded":true}))
        .await
        .unwrap();
    let s = choose(&e, "one").await;
    assert!(s["auto_server_error"].is_string());
    assert_eq!(h.probes(), ["P"]);
    h.clear();
    assert_eq!(
        choose(&e, "two").await["auto_server_result"],
        key(&s, "Outside")
    );
    assert_eq!(h.probes(), ["Outside"]);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn actual_start_failure_tries_all_primary_before_reserve_but_permission_and_blocker_stop() {
    for (error, retry, expect_reserve) in [
        ("synthetic start failed", true, true),
        ("Разрешение VPN не выдано", true, false),
        ("synthetic start failed", false, false),
    ] {
        let h = Arc::new(Fake::new(false));
        let (_dir, e) = new_engine(
            h.clone(),
            false,
            false,
            vec![regular("P", "one"), regular("P2", "one"), reserve("one")],
            "one",
        )
        .await;
        for n in ["P", "P2"] {
            h.errors.lock().unwrap().insert(n.into(), error.into());
        }
        h.retry.store(retry, Ordering::SeqCst);
        let s = connect(&e).await;
        if expect_reserve {
            assert_eq!(s["active"], key(&s, "R"));
            assert_eq!(h.starts(), ["P", "P2", "R"]);
            assert_eq!(h.probes(), ["P", "P2", "R"]);
        } else {
            assert_eq!(s["status"], "error");
            assert_eq!(h.starts(), ["P"]);
            assert_eq!(h.probes(), ["P", "P2"]);
        }
        e.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn incomplete_primary_measurement_is_not_evidence_for_reserve() {
    for automatic in [false, true] {
        let h = Arc::new(Fake::new(false));
        let (_dir, e) = new_engine(
            h.clone(),
            false,
            automatic,
            vec![regular("P", "one"), regular("P2", "one"), reserve("one")],
            "one",
        )
        .await;
        h.set_unavailable(&["P"]);
        h.incomplete.lock().unwrap().insert("P2".into());
        let s = choose(&e, "one").await;
        assert!(s["auto_server_error"].is_string());
        assert!(s["auto_server_result"].is_null());
        assert!(!h.probes().contains(&"R".to_owned()));
        let s = connect(&e).await;
        assert_eq!(s["status"], "error");
        assert!(!h.probes().contains(&"R".to_owned()));
        assert!(h.starts().is_empty());
        e.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn previous_reserve_and_cached_recipe_never_preempt_recovered_primary() {
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(
        h.clone(),
        true,
        true,
        vec![regular("P", "one"), reserve("one")],
        "one",
    )
    .await;
    h.set_unavailable(&["P"]);
    let s = connect(&e).await;
    assert_eq!(s["active"], key(&s, "R"));
    assert_eq!(s["automatic_core_config"]["validated"], true);
    assert_eq!(h.starts(), ["R"]);
    e.dispatch("disconnect", json!({})).await.unwrap();
    h.clear();
    h.set_unavailable(&[]);
    let s = connect(&e).await;
    assert_eq!(s["active"], key(&s, "P"));
    assert_eq!(h.starts(), ["P"]);
    assert!(!h.probes().contains(&"R".to_owned()));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn reserve_proof_invalidated_by_primary_priority_change_while_probe_is_running() {
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(
        h.clone(),
        false,
        false,
        vec![regular("P", "one"), regular("P2", "one"), reserve("one")],
        "one",
    )
    .await;
    let s = e.snapshot().await;
    let p2 = key(&s, "P2");
    priority(&e, &p2, json!(true)).await;
    h.set_unavailable(&["P"]);
    *h.hold_name.lock().unwrap() = Some("R".into());
    e.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), h.entered.acquire())
        .await
        .unwrap()
        .unwrap()
        .forget();
    priority(&e, &p2, json!(false)).await;
    h.release.add_permits(1);
    let s = wait_for(&e, |s| s["status"] == "error").await;
    assert!(s["error"].is_string());
    assert!(h.starts().is_empty());
    e.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_recheck_promotes_primary_even_if_keep_working_reserve() {
    let h = Arc::new(Fake::new(true));
    let (_dir, e) = new_engine(
        h.clone(),
        false,
        false,
        vec![regular("P", "one"), reserve("one")],
        "one",
    )
    .await;
    h.set_unavailable(&["P"]);
    e.dispatch("settings", json!({"keep_working_auto_server":true}))
        .await
        .unwrap();
    let s = connect(&e).await;
    assert_eq!(s["active"], key(&s, "R"));
    h.clear();
    h.set_unavailable(&[]);
    tokio::time::advance(Duration::from_secs(61)).await;
    let s = wait_for(&e, |s| {
        s["status"] == "connected" && s["active"] == key(s, "P")
    })
    .await;
    assert_eq!(s["auto_server_result"], key(&s, "P"));
    assert_eq!(h.starts(), ["P"]);
    assert!(!h.probes().contains(&"R".to_owned()));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn qwdtt_uses_existing_special_core_only_after_primary_fails_even_with_incy_selected() {
    let h = Arc::new(Fake::new(false));
    let (_dir, e) = new_engine(
        h.clone(),
        false,
        false,
        vec![regular("P", "one"), special("one")],
        "one",
    )
    .await;
    e.dispatch("settings", json!({"latency_method":"incy"}))
        .await
        .unwrap();
    let s = choose(&e, "one").await;
    assert_eq!(s["auto_server_result"], key(&s, "P"));
    assert_eq!(h.probes(), ["P"]);
    h.clear();
    h.set_unavailable(&["P"]);
    let s = connect(&e).await;
    assert_eq!(s["active"], key(&s, "Q"));
    assert_eq!(s["settings"]["latency_method"], "incy");
    assert_eq!(h.probes(), ["P", "Q"]);
    assert_eq!(h.starts(), ["Q"]);
    assert!(s["latency"].get(&key(&s, "Q")).is_none());
    assert!(h
        .events
        .lock()
        .unwrap()
        .iter()
        .filter(|(_, name, _)| name == "Q")
        .all(|(_, _, core)| core == "sing-box"));
    e.shutdown().await.unwrap();
}
#[tokio::test(start_paused = true)]
async fn delayed_android_start_waits_for_terminal_result_and_never_treats_permission_or_user_stop_as_failure(
) {
    for (terminal, error, expect_reserve) in [
        ("error", Some("synthetic native startup failed"), true),
        ("error", Some("Разрешение VPN не выдано"), false),
        ("disconnected", None, false),
    ] {
        let h = Arc::new(Fake::new(true));
        let (_dir, e) = new_engine(
            h.clone(),
            true,
            true,
            vec![regular("P", "one"), reserve("one")],
            "one",
        )
        .await;
        h.delayed.lock().unwrap().insert(
            "P".into(),
            CoreState {
                status: terminal.into(),
                error: error.map(str::to_owned),
                ..Default::default()
            },
        );
        let s = connect(&e).await;
        if expect_reserve {
            assert_eq!(s["status"], "connected");
            assert_eq!(s["active"], key(&s, "R"));
            // All eight installed/compatible primary recipes passed their fake
            // probe but failed the real Android start. Only then may R start.
            let starts: Vec<_> = h.events.lock().unwrap().iter()
                .filter(|(event,_,_)| event == "start")
                .map(|(_, name, core)| (name.clone(), core.clone())).collect();
            let trace: Vec<_> = starts.iter().map(|(n,c)| (n.as_str(),c.as_str())).collect();
            assert_eq!(trace, [("P","mihomo"), ("P","sing-box"), ("P","sing-box-only"),
                ("P","sing-box-only"), ("P","sing-box-only"), ("P","mihomo"), ("P","sing-box"),
                ("P","sing-box"), ("R","mihomo")]);
        } else {
            assert_eq!(s["status"], "error");
            assert_eq!(h.starts(), ["P"]);
            assert!(!h.probes().contains(&"R".to_owned()));
        }
        e.shutdown().await.unwrap();
    }
}
