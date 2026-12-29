//! Real vault and RPC, but only temporary files and a local recording host. No networking.
use async_trait::async_trait;
use lunaris_backend::{
    engine::{Engine, Host},
    latency::Latency,
    models::{CoreState, Profile, Settings, Subscription, SubscriptionHwid},
    parser,
    storage::{Repository, MAGIC},
    Result,
};
use serde_json::{json, Value};
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst},
    Arc, Mutex,
};
use std::{fs, path::Path};

#[derive(Default)]
struct Fake {
    android: bool,
    state: Mutex<CoreState>,
    reject_write: AtomicBool,
    starts: AtomicUsize,
    stops: AtomicUsize,
    probes: AtomicUsize,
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
        if self.reject_write.load(SeqCst) {
            return Err("fixture: cannot save".into());
        }
        Ok(x.to_vec())
    }
    async fn decrypt(&self, x: &[u8]) -> Result<Vec<u8>> {
        Ok(x.to_vec())
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(self.state.lock().unwrap().clone())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.starts.fetch_add(1, SeqCst);
        Err("unexpected connect in reset".into())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        self.stops.fetch_add(1, SeqCst);
        Ok(CoreState::default())
    }
    async fn probe(&self, _: &Profile, _: &Settings) -> Latency {
        self.probes.fetch_add(1, SeqCst);
        Latency::error("unexpected probe in reset")
    }
}
async fn engine(dir: &Path, host: &Arc<Fake>, lite: bool) -> Arc<Engine> {
    Engine::new_with_edition(dir.into(), host.clone(), Default::default(), lite)
        .await
        .unwrap()
}
fn read_fixture(dir: &Path) -> Value {
    let v = fs::read(dir.join("state.enc")).unwrap();
    serde_json::from_slice(v.strip_prefix(MAGIC).unwrap()).unwrap()
}
fn write_fixture(dir: &Path, json: &Value) {
    fs::write(
        dir.join("state.enc"),
        [MAGIC, &serde_json::to_vec(json).unwrap()].concat(),
    )
    .unwrap();
}

#[tokio::test]
async fn standalone_xray_migrates_to_hybrid_and_native_choice_survives_restart() {
    for android in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let h = Arc::new(Fake { android, ..Default::default() });
        let d = dir.path();
        write_fixture(d, &json!({
            "settings":{"core":"xray","ping_on_start":false,"update_on_start":false},
            "automatic_core_result":"stale"
        }));
        let e = engine(d, &h, false).await;
        assert_eq!(e.snapshot().await["settings"]["core"], "sing-box");
        assert!(e.dispatch("settings", json!({"core":"xray"})).await.is_err());
        e.dispatch("settings", json!({"core":"sing-box-only"})).await.unwrap();
        e.shutdown().await.unwrap();
        drop(e);
        let reopened = engine(d, &h, true).await;
        let snapshot = reopened.snapshot().await;
        assert_eq!(snapshot["settings"]["core"], "sing-box-only");
        assert_eq!(snapshot["automatic_core"], false);
        reopened.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn reset_matches_new_platform_and_edition_and_preserves_every_saved_record() {
    for android in [false, true] {
        for lite in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let d = dir.path();
            let h = Arc::new(Fake {
                android,
                ..Default::default()
            });
            let mut repo = Repository::open_with_edition(d.into(), h.clone(), lite)
                .await
                .unwrap();
            let mut fresh = repo.state.clone();
            assert_eq!(fresh.settings.mode, "tun");
            assert_eq!(
                fresh.settings.core,
                if android { "sing-box" } else { "mihomo" }
            );
            assert!(!fresh.settings.cloudflare_dns);
            assert_eq!(fresh.settings.dns_kind, "https");
            assert_eq!(fresh.settings.dns_server, "8.8.8.8");
            assert_eq!(fresh.settings.dns_tls_name, "dns.google");
            assert_eq!(fresh.settings.bootstrap_dns, "8.8.8.8");
            assert_eq!(fresh.settings.auto_server, lite);
            assert_eq!(fresh.automatic_core, lite);
            assert!(!fresh.settings.bypass_russian_domains);
            assert!(fresh.settings.send_hwid);
            assert_eq!(fresh.settings.latency_method, "proxy");

            let mut s = fresh.clone();
            let mut ru = parser::parse_uri("trojan://fake-a@ru.invalid:443", Some("s")).unwrap();
            ru.name = "🇷🇺 Москва".into();
            let mut se = parser::parse_uri("trojan://fake-b@se.invalid:443", None).unwrap();
            se.name = "🇸🇪 Стокгольм".into();
            let ru_key = ru.key();
            let se_key = se.key();
            s.profiles = vec![ru, se];
            s.subscriptions = vec![Subscription {
                id: "s".into(),
                name: "fixture".into(),
                url: "https://sub.invalid/fixture".into(),
                userinfo: json!({"download":4321}),
                ..Default::default()
            }];
            s.selected = Some(se_key.clone());
            s.subscription_hwid = Some(SubscriptionHwid::new());
            s.qwdtt_device_id = Some("fixture-id-not-for-reset".into());
            s.server_source = Some("s".into());
            s.auto_allowed_profiles = vec![ru_key.clone()];
            s.settings.server_exclusions = vec![se_key.clone()];
            s.auto_server_result = Some(ru_key.clone());
            s.automatic_core_result = Some("stale-core".into());
            s.automatic_core = !lite;
            s.settings.auto_server = !lite;
            s.settings.core = "sing-box-only".into();
            s.settings.mode = "proxy".into(); // reset must change this, not just echo a fresh value
            s.settings.ipv6 = true;
            s.settings.bypass_russian_domains = true;
            s.settings.send_hwid = false;
            s.settings.mixed_port = 5230;
            s.settings.update_on_start = false; // no network access at startup
            s.settings.ping_on_start = false;
            s.settings.latency_method = "tcp".into();
            s.settings.cloudflare_dns = true;
            s.settings.dns_server = "1.1.1.1".into();
            s.settings.dns_tls_name = "cloudflare-dns.com".into();
            s.settings.bootstrap_dns = "1.0.0.1".into();
            s.settings.qwdtt_vk_auth = true;
            s.settings.qwdtt_vk_teams = true;
            s.settings.qwdtt_teams_obfs = "video".into();
            s.settings.qwdtt_mode = "wg".into();
            repo.commit(s).await.unwrap();
            drop(repo);

            fs::write(d.join("offline-panorama.fixture"), b"keep me").unwrap();
            let before = read_fixture(d);
            let e = engine(d, &h, lite).await;
            assert_eq!(e.snapshot().await["settings"]["cloudflare_dns"], true);
            let snap = e.dispatch("reset_settings", json!({})).await.unwrap();
            assert_eq!(snap["status"], "disconnected");
            assert_eq!(snap["settings"]["mode"], "tun");
            assert_eq!(snap["automatic_core"], lite);
            assert_eq!(snap["server_source"], if lite { "all" } else { "manual" });
            assert_eq!(
                snap["settings"]["server_exclusions"],
                if lite { json!([ru_key]) } else { json!([]) }
            );
            assert_eq!(snap["selected"], se_key);
            assert_eq!(snap["auto_server_result"], Value::Null);
            assert_eq!(snap["settings"]["cloudflare_dns"], false);
            let saved = read_fixture(d);
            for k in [
                "profiles",
                "subscriptions",
                "selected",
                "subscription_hwid",
                "qwdtt_device_id",
            ] {
                assert_eq!(saved[k], before[k], "{k} must not change");
                assert!(!saved[k].is_null(), "{k} fixture must be present");
            }
            for k in [
                "auto_server_result",
                "automatic_core_result",
                "auto_allowed_profiles",
            ] {
                assert!(saved[k].is_null(), "stale {k}");
            }
            for k in [
                "qwdtt_vk_auth",
                "qwdtt_vk_teams",
                "qwdtt_teams_obfs",
                "qwdtt_mode",
            ] {
                assert_eq!(saved["settings"][k], before["settings"][k]);
            }
            fresh.settings.qwdtt_vk_auth = true;
            fresh.settings.qwdtt_vk_teams = true;
            fresh.settings.qwdtt_teams_obfs = "video".into();
            fresh.settings.qwdtt_mode = "wg".into();
            assert_eq!(saved["settings"], json!(fresh.settings));
            assert_eq!(
                fs::read(d.join("offline-panorama.fixture")).unwrap(),
                b"keep me"
            );
            assert_eq!(
                h.starts.load(SeqCst) + h.stops.load(SeqCst) + h.probes.load(SeqCst),
                0
            );
            e.shutdown().await.unwrap();
            drop(e);
            let persisted = Repository::open_with_edition(d.into(), h.clone(), lite)
                .await
                .unwrap();
            assert_eq!(json!(persisted.state.settings), json!(fresh.settings));
        }
    }
}

#[tokio::test]
async fn windows_tun_default_preserves_saved_proxy_and_legacy_effective_mode_on_upgrade() {
    for lite in [false, true] {
        let h = Arc::new(Fake::default());
        let d = tempfile::tempdir().unwrap();
        let e = engine(d.path(), &h, lite).await;
        assert_eq!(e.snapshot().await["settings"]["mode"], "tun");
        let s = e
            .dispatch("settings", json!({
                "mode": "proxy", "ping_on_start": false, "update_on_start": false
            }))
            .await
            .unwrap();
        assert_eq!(s["settings"]["mode"], "proxy");
        assert_eq!(h.stops.load(SeqCst), 0);
        e.shutdown().await.unwrap();
        drop(e);
        // Installing the other edition over it is not a mode reset.
        let stops_after_explicit_shutdown = h.stops.load(SeqCst);
        let reopened = engine(d.path(), &h, !lite).await;
        assert_eq!(reopened.snapshot().await["settings"]["mode"], "proxy");
        assert_eq!(h.stops.load(SeqCst), stops_after_explicit_shutdown);
        reopened.shutdown().await.unwrap();
        drop(reopened);

        // A pre-upgrade Windows vault used proxy when the mode was absent.
        // Reading it must not require the tunnel service or rewrite the file.
        for (fields, expected) in [
            (json!({}), "proxy"),
            (json!({"mode":"proxy"}), "proxy"),
            (json!({"mode":"tun"}), "tun"),
        ] {
            let fixture = json!({"settings":fields});
            write_fixture(d.path(), &fixture);
            let r = Repository::open_with_edition(d.path().into(), h.clone(), lite)
                .await
                .unwrap();
            assert_eq!(r.state.settings.mode, expected);
            assert_eq!(read_fixture(d.path()), fixture);
        }
        assert_eq!(h.starts.load(SeqCst) + h.probes.load(SeqCst), 0);
    }
}

#[tokio::test]
async fn blocked_or_connecting_native_state_never_resets_or_disconnects() {
    let d = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake {
        android: true,
        ..Default::default()
    });
    let e = engine(d.path(), &h, true).await;
    e.dispatch("settings", json!({"cloudflare_dns":true,"mixed_port":8450}))
        .await
        .unwrap();
    let expected = fs::read(d.path().join("state.enc")).unwrap();
    for state in [
        "error",
        "connecting",
        "connected",
        "disconnecting",
        "blocked",
    ] {
        h.state.lock().unwrap().status = state.into();
        assert!(
            e.dispatch("reset_settings", json!({})).await.is_err(),
            "{state}"
        );
        assert_eq!(fs::read(d.path().join("state.enc")).unwrap(), expected);
        assert_eq!(e.snapshot().await["settings"]["mixed_port"], 8450);
    }
    assert_eq!(h.starts.load(SeqCst) + h.stops.load(SeqCst), 0);
    h.state.lock().unwrap().status = "disconnected".into();
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn failed_commit_keeps_previous_preferences_and_contents() {
    let d = tempfile::tempdir().unwrap();
    let h = Arc::new(Fake::default());
    let e = engine(d.path(), &h, false).await;
    e.dispatch("settings", json!({"mixed_port":9123,"cloudflare_dns":true}))
        .await
        .unwrap();
    let before = fs::read(d.path().join("state.enc")).unwrap();
    h.reject_write.store(true, SeqCst);
    assert!(e.dispatch("reset_settings", json!({})).await.is_err());
    assert_eq!(fs::read(d.path().join("state.enc")).unwrap(), before);
    let s = e.snapshot().await;
    assert_eq!(s["settings"]["mixed_port"], 9123);
    assert_eq!(s["settings"]["cloudflare_dns"], true);
    assert_eq!(h.starts.load(SeqCst) + h.stops.load(SeqCst), 0);
    h.reject_write.store(false, SeqCst);
    e.shutdown().await.unwrap();
}

#[tokio::test]
async fn sparse_legacy_vaults_keep_explicit_dns_choices_and_default_only_missing_ones() {
    for (fields, ok, enabled, server, bootstrap) in [
        (json!({}), true, false, "8.8.8.8", "8.8.8.8"),
        (
            json!({"cloudflare_dns":true}),
            true,
            true,
            "1.1.1.1",
            "1.1.1.1",
        ),
        (
            json!({"dns_server":"1.0.0.3"}),
            true,
            false,
            "8.8.8.8",
            "8.8.8.8",
        ),
        (
            json!({"bootstrap_dns":"2606:4700:4700::1001"}),
            true,
            false,
            "8.8.8.8",
            "8.8.8.8",
        ),
        (
            json!({"dns_tls_name":"One.One.One.One."}),
            true,
            false,
            "8.8.8.8",
            "8.8.8.8",
        ),
        (
            json!({"dns_server":"9.9.9.9","dns_tls_name":"dns.quad9.net"}),
            true,
            false,
            "9.9.9.9",
            "8.8.8.8",
        ),
        (
            json!({"cloudflare_dns":false,"dns_server":"1.1.1.1"}),
            false,
            false,
            "",
            "",
        ),
    ] {
        let d = tempfile::tempdir().unwrap();
        let data = json!({"settings":fields});
        write_fixture(d.path(), &data);
        let h = Arc::new(Fake::default());
        let res = Repository::open_with_edition(d.path().into(), h, true).await;
        assert_eq!(res.is_ok(), ok);
        assert_eq!(
            read_fixture(d.path()),
            data,
            "opening a vault must not rewrite it"
        );
        if let Ok(r) = res {
            assert_eq!(r.state.settings.cloudflare_dns, enabled);
            assert_eq!(r.state.settings.dns_server, server);
            assert_eq!(r.state.settings.bootstrap_dns, bootstrap);
            if let Some(tls) = fields["dns_tls_name"].as_str() {
                assert_eq!(r.state.settings.dns_tls_name, if tls == "One.One.One.One." { "dns.google" } else { tls });
            }
        }
    }
}

#[tokio::test]
async fn upgrade_disables_https_once_and_preserves_new_timeout() {
    let dir = tempfile::tempdir().unwrap();
    write_fixture(dir.path(), &json!({"settings":{"verify_connection":true}}));
    let host = Arc::new(Fake::default());
    let mut repo = Repository::open(dir.path().into(), host.clone()).await.unwrap();
    assert!(!repo.state.settings.verify_connection);
    assert_eq!(repo.state.settings.server_timeout_secs, 5);
    let mut state = repo.state.clone();
    for invalid in [0, 31] {
        state.settings.server_timeout_secs = invalid;
        assert!(state.settings.validate().is_err());
    }
    state.settings.server_timeout_secs = 12;
    state.settings.verify_connection = true;
    repo.commit(state).await.unwrap();
    drop(repo);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(repo.state.settings.verify_connection);
    assert_eq!(repo.state.settings.server_timeout().as_secs(), 12);
}
