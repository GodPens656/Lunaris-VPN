//! Compose native command surface, isolated data and local fake host. Never connects,
//! changes system settings or sends subscription requests. An opt-in pinned fixture is copied only to a temporary test directory.
use async_trait::async_trait;
use lunaris_backend::{
    config,
    engine::{Engine, Host},
    models::{CoreState, Profile, Settings},
    parser,
    storage::Repository,
    Result,
};
use serde_json::{json, Value};
use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
};

struct Local {
    android: bool,
    root: PathBuf,
    starts: AtomicUsize,
}
#[async_trait]
impl Host for Local {
    fn android(&self) -> bool {
        self.android
    }
    async fn concord_mobile_directory(&self) -> Option<PathBuf> {
        Some(self.root.clone())
    }
    async fn startup_network_available(&self) -> bool {
        false
    }
    async fn encrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
        Ok(v.to_vec())
    }
    async fn decrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
        Ok(v.to_vec())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.starts.fetch_add(1, Ordering::SeqCst);
        Err("unexpected connect".into())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
}
const TROJAN: &str = "trojan://synthetic@127.0.0.1:8443#example";
#[tokio::test]
async fn user_must_install_first_no_paths_no_eager_download_and_defaults_unchanged() {
    for android in [false, true] {
        for lite in [false, true] {
            let tmp = tempfile::tempdir().unwrap();
            let h = Arc::new(Local {
                android,
                root: tmp.path().into(),
                starts: AtomicUsize::new(0),
            });
            let e =
                Engine::new_with_edition(tmp.path().into(), h.clone(), Default::default(), lite)
                    .await
                    .unwrap();
            let baseline = e.snapshot().await;
            let info = &baseline["concord_install"];
            assert_eq!(info["status"], "not_installed");
            assert!(info["version"].is_string());
            assert_eq!(info["received"], 0);
            let default = if android { "sing-box" } else { "mihomo" };
            assert_eq!(baseline["settings"]["core"], default);
            assert!(e
                .dispatch(
                    "install_concord",
                    json!({"url":"https://invalid.invalid/unknown"})
                )
                .await
                .is_err());
            assert!(e
                .dispatch("cancel_concord", json!({"path":"custom.exe"}))
                .await
                .is_err());
            let failed = e.dispatch("settings", json!({"core":"concord"})).await;
            assert!(failed.is_err());
            let after = e.dispatch("snapshot", json!({})).await.unwrap();
            assert_eq!(after["settings"]["core"], default);
            assert_eq!(after["automatic_core"], lite);
            assert_eq!(&after["concord_install"], info);
            let reset = e.dispatch("reset_settings", json!({})).await.unwrap();
            assert_eq!(reset["settings"]["core"], default);
            assert_eq!(reset["concord_install"]["status"], "not_installed");
            assert!(!tmp.path().join("optional-cores").exists());
            assert_eq!(h.starts.load(Ordering::SeqCst), 0);
            e.shutdown().await.unwrap();
        }
    }
}
#[tokio::test]
async fn saved_manual_selection_survives_without_artifact_but_never_falls_back_to_other_engine() {
    for android in [false, true] {
        let tmp = tempfile::tempdir().unwrap();
        let h = Arc::new(Local {
            android,
            root: tmp.path().into(),
            starts: AtomicUsize::new(0),
        });
        let mut repo = Repository::open_with_edition(tmp.path().into(), h.clone(), false)
            .await
            .unwrap();
        let mut state = repo.state.clone();
        let p = parser::parse_uri(TROJAN, None).unwrap();
        state.selected = Some(p.key());
        state.profiles = vec![p];
        state.settings.core = "concord".into();
        state.settings.verify_connection = false;
        state.settings.ping_on_start = false;
        state.settings.update_on_start = false;
        repo.commit(state).await.unwrap();
        drop(repo);
        let e = Engine::new_with_edition(tmp.path().into(), h.clone(), Default::default(), false)
            .await
            .unwrap();
        assert_eq!(e.snapshot().await["settings"]["core"], "concord");
        e.dispatch("connect", json!({})).await.unwrap();
        tokio::time::timeout(std::time::Duration::from_secs(3), async {
            loop {
                let v = e.dispatch("snapshot", json!({})).await.unwrap();
                if v["status"] == "error" {
                    assert!(v["error"].as_str().unwrap().contains("Concord"));
                    assert_eq!(v["concord_install"]["status"], "not_installed");
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            }
        })
        .await
        .unwrap();
        assert_eq!(h.starts.load(Ordering::SeqCst), 0);
        e.shutdown().await.unwrap();
    }
}
#[test]
fn same_host_ports_dns_routing_and_auth_but_never_aliases_another_native_core() {
    let settings = Settings {
        core: "concord".into(),
        bypass_russian_domains: true,
        ..Settings::default()
    };
    for uri in [
        TROJAN,
        "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=tls",
        "hysteria2://synthetic@127.0.0.1:9443?sni=test.invalid",
    ] {
        let p = parser::parse_uri(uri, None).unwrap();
        let doc = config::concord(&p, &settings, "controller-credential", None).unwrap();
        assert_eq!(doc["proxies"][0]["type"], p.protocol());
        assert_eq!(doc["tun"]["enable"], false);
        assert_eq!(doc["mixed-port"], settings.mixed_port);
        assert_eq!(doc["bind-address"], "127.0.0.1");
        assert_eq!(doc["allow-lan"], false);
        assert_eq!(
            doc["rules"].as_array().unwrap().last(),
            Some(&json!("MATCH,proxy"))
        );
        assert!(doc["rules"]
            .as_array()
            .unwrap()
            .contains(&json!("DOMAIN-SUFFIX,ru,DIRECT")));
        let connect = config::android(&p, &settings, "controller-credential", "pw").unwrap();
        assert_eq!(connect["sever_concord"], doc);
        assert_eq!(connect.as_object().unwrap().len(), 1);
        let probe =
            config::android_proxy_probe(&p, &settings, "controller-credential", "pw").unwrap();
        assert_eq!(
            probe["sever_concord"]["authentication"],
            json!(["lunaris:pw"])
        );
        assert_eq!(probe["sever_concord"]["rules"], json!(["MATCH,proxy"]));
        assert!(probe.get("sever_mihomo").is_none());
    }
}
#[test]
fn unsupported_transport_never_silently_substitutes_another_core_or_loses_profile_options() {
    let settings = Settings {
        core: "concord".into(),
        ..Settings::default()
    };
    let mut p = parser::parse_uri(
        "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=tls",
        None,
    )
    .unwrap();
    p.outbound["transport"] = json!({"type":"grpc","service_name":"test"});
    p.options = json!({"grpc_mode":"multi"});
    assert!(config::concord(&p, &settings, "", None).is_err());
    assert!(config::android(&p, &settings, "", "").is_err());
    p.outbound["transport"] = json!({"type":"xhttp","extra":{"unhandled-setting":true}});
    p.options = Value::Null;
    assert!(config::android_proxy_probe(&p, &settings, "", "").is_err());
    p.outbound["type"] = json!("unsupported-plugin");
    assert!(config::concord(&p, &settings, "", None).is_err());
}

#[cfg(all(windows, target_arch = "x86_64"))]
#[tokio::test]
#[ignore = "requires LUNARIS_TEST_CONCORD_EXE pinned official release, private temporary cache only"]
async fn verified_windows_selection_is_persistent_and_corruption_does_not_change_saved_choice() {
    use std::{
        fs,
        io::{Seek, SeekFrom, Write},
    };
    let fixture =
        std::env::var_os("LUNARIS_TEST_CONCORD_EXE").expect("path to pinned official release");
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp
        .path()
        .join("optional-cores")
        .join("concord")
        .join("windows-x64-0.1.1.3");
    fs::create_dir_all(&dir).unwrap();
    let exe = dir.join("concord.exe");
    fs::copy(fixture, &exe).unwrap();
    let host = Arc::new(Local {
        android: false,
        root: tmp.path().into(),
        starts: AtomicUsize::new(0),
    });
    let e = Engine::new_with_edition(tmp.path().into(), host.clone(), Default::default(), true)
        .await
        .unwrap();
    let before = e.snapshot().await;
    assert_eq!(before["concord_install"]["status"], "installed");
    assert_eq!(before["automatic_core"], true);
    // Duplicate installs take the existing local verification branch, not HTTP.
    let same = e.dispatch("install_concord", json!({})).await.unwrap();
    assert_eq!(same["concord_install"]["status"], "installed");
    assert_eq!(same["settings"]["core"], before["settings"]["core"]);
    let selected = e
        .dispatch("settings", json!({"core":"concord"}))
        .await
        .unwrap();
    assert_eq!(selected["settings"]["core"], "concord");
    assert_eq!(selected["automatic_core"], false);
    e.shutdown().await.unwrap();
    drop(e);
    let restored =
        Engine::new_with_edition(tmp.path().into(), host.clone(), Default::default(), true)
            .await
            .unwrap();
    let snap = restored.snapshot().await;
    assert_eq!(snap["settings"]["core"], "concord");
    assert_eq!(snap["concord_install"]["status"], "installed");
    let mut f = fs::OpenOptions::new().write(true).open(&exe).unwrap();
    f.seek(SeekFrom::Start(127)).unwrap();
    f.write_all(b"altered in temporary test copy").unwrap();
    drop(f);
    assert!(restored
        .dispatch("settings", json!({"core":"concord"}))
        .await
        .is_err());
    let refused = restored.snapshot().await;
    assert_eq!(refused["settings"]["core"], "concord");
    assert_eq!(refused["concord_install"]["status"], "error");
    assert_eq!(host.starts.load(Ordering::SeqCst), 0);
    restored.shutdown().await.unwrap();
}

#[test]
fn existing_profile_preferences_and_tls_identity_are_preserved_or_rejected() {
    use lunaris_backend::transport_preferences::TransportPreferences;
    let p = parser::parse_uri(TROJAN, None).unwrap();
    let mut settings = Settings {
        core: "concord".into(),
        ..Settings::default()
    };
    let pref = TransportPreferences {
        mux: "smux".into(),
        streams: 7,
        padding: true,
        ..Default::default()
    };
    settings.profile_transports.insert(p.key(), pref.clone());
    let json = config::concord(&p, &settings, "", None).unwrap();
    assert_eq!(
        json["proxies"][0]["smux"],
        json!({"enabled":true,"protocol":"smux","max-streams":7,"padding":true})
    );
    settings.profile_transports.insert(
        p.key(),
        TransportPreferences {
            fragment: true,
            ..pref
        },
    );
    assert!(config::concord(&p, &settings, "", None).is_err());
    settings.profile_transports.clear();
    let mut other = p;
    other.options = json!({"spx":"/different"});
    assert!(config::concord(&other, &settings, "", None).is_err());
    other.options = json!({"future_custom_option":true});
    assert!(config::android(&other, &settings, "test", "test").is_err());
    let hy2 = parser::parse_uri("hy2://synthetic@127.0.0.1:843?fp=firefox", None).unwrap();
    assert!(config::concord(&hy2, &settings, "", None).is_err());
}
