//! Exercise the real interface commands with temporary state and a recording host.
//! No DNS, sockets, real subscriptions, VPN processes, or OS settings are used.
use async_trait::async_trait;
use lunaris_backend::{
    config,
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings},
    parser,
    storage::Repository,
    subscriptions::replace_profiles,
    Result,
};
use serde_json::{json, Value};
use std::{
    path::Path,
    sync::{Arc, Mutex},
    time::Duration,
};

#[derive(Default)]
struct Fake {
    android: bool,
    probes: Mutex<Vec<String>>,
    connected: Mutex<CoreState>,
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
        Ok(self.connected.lock().unwrap().clone())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        let c = CoreState {
            status: "connected".into(),
            ..Default::default()
        };
        *self.connected.lock().unwrap() = c.clone();
        Ok(c)
    }
    async fn disconnect(&self) -> Result<CoreState> {
        *self.connected.lock().unwrap() = Default::default();
        Ok(Default::default())
    }
    async fn probe(&self, p: &Profile, _: &Settings) -> Latency {
        self.probes.lock().unwrap().push(p.name.clone());
        Latency::ok(if p.name.trim_start().starts_with("🇷🇺") {
            1.
        } else {
            80.
        })
    }
}
async fn open(dir: &Path, h: &Arc<Fake>, lite: bool) -> Arc<Engine> {
    Engine::new_with_edition(dir.to_owned(), h.clone(), Default::default(), lite)
        .await
        .unwrap()
}
fn row(v: &Value, name: &str) -> String {
    v["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| p["name"] == name)
        .unwrap()["key"]
        .as_str()
        .unwrap()
        .into()
}
fn excluded(v: &Value, key: &str) -> bool {
    v["settings"]["server_exclusions"]
        .as_array()
        .unwrap()
        .iter()
        .any(|id| id == key)
}
async fn choose(e: &Arc<Engine>) -> Value {
    e.dispatch("select_auto_server", json!({"source":"all"}))
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(3), async {
        loop {
            let s = e.snapshot().await;
            if s["auto_selecting"] == false {
                return s;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap()
}
async fn toggle(e: &Arc<Engine>, key: &str, excluded: bool) -> Value {
    e.dispatch(
        "set_server_exclusion",
        json!({"key":key,"excluded":excluded}),
    )
    .await
    .unwrap()
}
const INPUT: &str = "trojan://fake@a.invalid:443#🇷🇺%20Москва\ntrojan://fake@b.invalid:443#🇸🇪%20Стокгольм\ntrojan://fake@c.invalid:443#RU%20Москва\ntrojan://fake@d.invalid:443#Москва%20🇷🇺";

#[tokio::test]
async fn lite_exclusions_visible_and_used_but_manual_and_standard_unchanged() {
    let dir = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let e = open(dir.path(), &h, true).await;
    e.dispatch(
        "settings",
        json!({"ping_on_start":false,"automatic_core":false,"latency_method":"proxy"}),
    )
    .await
    .unwrap();
    let imp = e.dispatch("import", json!({"text":INPUT})).await.unwrap();
    let s = &imp["snapshot"];
    let ru = row(s, "🇷🇺 Москва");
    let se = row(s, "🇸🇪 Стокгольм");
    assert_eq!(s["settings"]["server_exclusions"], json!([ru]));
    let picked = choose(&e).await;
    assert_ne!(picked["auto_server_result"], ru);
    assert_eq!(h.probes.lock().unwrap().len(), 3);
    assert!(!h.probes.lock().unwrap().iter().any(|p| p.starts_with("🇷🇺")));
    let manual = e.dispatch("select", json!({"key":ru})).await.unwrap();
    assert_eq!(manual["selected"], ru);
    assert_eq!(manual["settings"]["auto_server"], false);
    assert!(excluded(&manual, &ru));
    assert!(!excluded(&toggle(&e, &ru, false).await, &ru));
    assert_eq!(choose(&e).await["auto_server_result"], ru);
    // Adding a manual exclusion must not undo the explicit choice to allow the Russian server.
    let s = toggle(&e, &se, true).await;
    assert!(!excluded(&s, &ru) && excluded(&s, &se));
    let s = e
        .dispatch(
            "import",
            json!({"text":"trojan://fake@new.invalid:443#🇷🇺%20Новый"}),
        )
        .await
        .unwrap();
    let new_ru = row(&s["snapshot"], "🇷🇺 Новый");
    assert!(excluded(&s["snapshot"], &new_ru) && !excluded(&s["snapshot"], &ru));
    e.shutdown().await.unwrap();
    drop(e);
    let s = open(dir.path(), &h, false).await;
    let standard = s.snapshot().await;
    assert_eq!(standard["settings"]["server_exclusions"], json!([se]));
    s.shutdown().await.unwrap();
    drop(s);
    let e = open(dir.path(), &h, true).await;
    let s = e.snapshot().await;
    assert!(!excluded(&s, &ru) && excluded(&s, &new_ru) && excluded(&s, &se));
    e.shutdown().await.unwrap();
}

fn profile(server: &str, pass: &str, name: &str) -> Profile {
    let mut p =
        parser::parse_uri(&format!("trojan://{pass}@{server}.invalid:443"), Some("s")).unwrap();
    p.name = name.into();
    p
}
async fn replace(dir: &Path, h: &Arc<Fake>, list: Vec<Profile>) {
    let mut r = Repository::open_with_edition(dir.into(), h.clone(), true)
        .await
        .unwrap();
    let mut s = r.state.clone();
    replace_profiles(&mut s, "s", list);
    r.commit(s).await.unwrap();
}
#[tokio::test]
async fn subscription_refresh_follows_names_and_migrates_overrides_without_editing_other_rows() {
    let d = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let a = profile("a", "dummy", "  🇷🇺 A");
    let b = profile("b", "dummy", "🇸🇪 B");
    let c = profile("c", "dummy", "🇷🇺 C");
    replace(d.path(), &h, vec![a.clone(), b.clone(), c.clone()]).await;
    let e = open(d.path(), &h, true).await;
    let s = e.snapshot().await;
    assert!(excluded(&s, &a.key()) && !excluded(&s, &b.key()) && excluded(&s, &c.key()));
    // Save intent before a config update, then operate on an unrelated row after the update.
    toggle(&e, &a.key(), false).await;
    e.shutdown().await.unwrap();
    drop(e);
    let a2 = profile("a", "rotated", "  🇷🇺 A"); // existing logical server, changed identity.
    let b2 = profile("b", "dummy", "🇷🇺 B"); // same key, new leading flag.
    let c2 = profile("c", "dummy", "🇸🇪 C");
    let new = profile("d", "dummy", "🇷🇺 D");
    replace(
        d.path(),
        &h,
        vec![a2.clone(), b2.clone(), c2.clone(), new.clone()],
    )
    .await;
    let e = open(d.path(), &h, true).await;
    let s = toggle(&e, &c2.key(), true).await;
    assert!(
        !excluded(&s, &a2.key())
            && excluded(&s, &b2.key())
            && excluded(&s, &new.key())
            && excluded(&s, &c2.key())
    );
    // Full-list API can explicitly re-exclude A, without turning implicit B into a manual ban.
    let all = vec![a2.key(), b2.key(), c2.key(), new.key()];
    let s = e
        .dispatch("settings", json!({"server_exclusions":all}))
        .await
        .unwrap();
    assert!(excluded(&s, &a2.key()));
    e.shutdown().await.unwrap();
    drop(e);
    let e = open(d.path(), &h, false).await;
    let s = e.snapshot().await;
    assert!(excluded(&s, &a2.key()) && excluded(&s, &c2.key()));
    assert!(!excluded(&s, &b2.key()) && !excluded(&s, &new.key()));
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn only_ru_profiles_fail_auto_selection_in_lite_not_manual_or_standard() {
    let d = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let e = open(d.path(), &h, true).await;
    e.dispatch(
        "settings",
        json!({"ping_on_start":false,"automatic_core":false,"latency_method":"proxy"}),
    )
    .await
    .unwrap();
    let s = e
        .dispatch(
            "import",
            json!({"text":"trojan://fake@only.invalid:443#🇷🇺"}),
        )
        .await
        .unwrap();
    let key = row(&s["snapshot"], "🇷🇺");
    assert!(e
        .dispatch("select_auto_server", json!({"source":"all"}))
        .await
        .unwrap_err()
        .contains("исключены"));
    let rejected = e.dispatch("connect", json!({})).await.unwrap();
    assert_eq!(rejected["status"], "error");
    assert_eq!(rejected["connection_error_code"], "no_eligible_servers");
    assert!(h.probes.lock().unwrap().is_empty());
    assert_eq!(
        e.dispatch("select", json!({"key":key})).await.unwrap()["selected"],
        key
    );
    e.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            let s = e.snapshot().await;
            if s["status"] == "connected" {
                assert_eq!(s["active"], key);
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    e.shutdown().await.unwrap();
    drop(e);
    let e = open(d.path(), &h, false).await;
    assert!(e.snapshot().await["settings"]["server_exclusions"]
        .as_array()
        .unwrap()
        .is_empty());
    assert_eq!(choose(&e).await["auto_server_result"], key);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn routing_off_for_both_platforms_and_editions_but_saved_opt_in_is_preserved() {
    let p = profile("local", "dummy", "Demo");
    for android in [false, true] {
        for lite in [false, true] {
            let d = tempfile::tempdir().unwrap();
            let h = Arc::new(Fake {
                android,
                ..Default::default()
            });
            let e = open(d.path(), &h, lite).await;
            let s = e.snapshot().await;
            assert_eq!(s["settings"]["bypass_russian_domains"], false);
            let settings: Settings = serde_json::from_value(s["settings"].clone()).unwrap();
            let sing = config::sing_box(&p, &settings, "test", android, None, None).unwrap();
            assert!(!sing["route"]["rules"]
                .as_array()
                .unwrap()
                .iter()
                .any(|r| r["outbound"] == "direct" && r.get("domain_suffix").is_some()));
            assert_eq!(sing["route"]["final"], "proxy");
            let mih = config::mihomo(&p, &settings, "test", None).unwrap();
            assert_eq!(mih["rules"], json!(["MATCH,proxy"]));
            let xr = config::xray_desktop(&p, &settings, None, None).unwrap();
            assert!(!xr["routing"]["rules"]
                .as_array()
                .unwrap()
                .iter()
                .any(|r| r["outboundTag"] == "direct" && r.get("domain").is_some()));
            e.dispatch("settings", json!({"bypass_russian_domains":true}))
                .await
                .unwrap();
            e.shutdown().await.unwrap();
            drop(e);
            let e = open(d.path(), &h, !lite).await;
            assert_eq!(
                e.snapshot().await["settings"]["bypass_russian_domains"],
                true
            );
            e.shutdown().await.unwrap();
        }
    }
}
