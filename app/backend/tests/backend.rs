use async_trait::async_trait;
use lunaris_backend::{
    config,
    engine::{AndroidHost, Engine, Host},
    latency,
    models::*,
    parser,
    redaction::SafeLog,
    storage::Repository,
    subscriptions, Result,
};
use serde_json::json;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};

#[derive(Default)]
struct Fake {
    android: bool,
    network: Mutex<Option<u64>>,
    builtin_profiles: Vec<Profile>,
    state: Mutex<CoreState>,
    fail: AtomicBool,
    reject_connection: AtomicBool,
    starts: Mutex<Vec<String>>,
    probes: Mutex<Vec<String>>,
    active_ms: Mutex<f64>,
    active_no_reply: AtomicBool,
    no_reply: AtomicBool,
    block_probes: bool,
    probe_barrier: Option<tokio::sync::Barrier>,
    stop: tokio::sync::Notify,
    wait_stop: AtomicBool,
}
#[async_trait]
impl Host for Fake {
    async fn physical_network(&self) -> Option<u64> {
        *self.network.lock().unwrap()
    }

    fn android(&self) -> bool {
        self.android
    }

    fn builtin_profiles(&self) -> Vec<Profile> {
        self.builtin_profiles.clone()
    }

    async fn encrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        if self.fail.load(Ordering::SeqCst) {
            return Err("vault failed".into());
        }
        Ok(data.iter().map(|b| b ^ 0xa5).collect())
    }
    async fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        Ok(data.iter().map(|b| b ^ 0xa5).collect())
    }
    async fn connect(&self, p: &Profile, _: &Settings) -> Result<CoreState> {
        self.starts.lock().unwrap().push(p.key());
        if self.reject_connection.swap(false, Ordering::SeqCst) {
            return Err("Сервер qWDTT отклонил пароль подключения.".into());
        }
        let s = CoreState {
            status: "connected".into(),
            ..Default::default()
        };
        *self.state.lock().unwrap() = s.clone();
        Ok(s)
    }
    async fn disconnect(&self) -> Result<CoreState> {
        if self.wait_stop.load(Ordering::SeqCst) {
            self.stop.notified().await;
        }
        *self.state.lock().unwrap() = CoreState::default();
        Ok(CoreState::default())
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(self.state.lock().unwrap().clone())
    }
    async fn probe_active(&self, _: &Settings, _: bool) -> latency::Latency {
        if self.no_reply.load(Ordering::SeqCst) || self.active_no_reply.load(Ordering::SeqCst) {
            return latency::Latency::error("Нет ответа");
        }
        latency::Latency::ok(*self.active_ms.lock().unwrap())
    }
    async fn probe(&self, profile: &Profile, _: &Settings) -> latency::Latency {
        self.probes.lock().unwrap().push(profile.key());
        if self.block_probes {
            std::future::pending::<()>().await;
        }
        if let Some(barrier) = &self.probe_barrier {
            barrier.wait().await;
        }
        if self.no_reply.load(Ordering::SeqCst) {
            return latency::Latency::error("Нет ответа");
        }
        latency::Latency::ok(if profile.name == "Быстрый" {
            1.0
        } else {
            10.0
        })
    }
}
fn uri() -> &'static str {
    "vless://11111111-1111-4111-8111-111111111111@example.com:443?security=tls&type=grpc&serviceName=test"
}
#[tokio::test]
async fn zapret_alt_profiles_keep_distinct_selection_and_probe_with_https() {
    let dir = tempfile::tempdir().unwrap();
    let log = Arc::new(Mutex::new(Default::default()));
    let host = Arc::new(Fake {
        builtin_profiles: ["ALT", "ALT2"]
            .into_iter()
            .map(|name| Profile {
                name: name.into(),
                source_id: Some("zapret2".into()),
                outbound: json!({"type":"zapret2","strategy":name}),
                options: object(),
            })
            .collect(),
        ..Default::default()
    });
    let selected = host.builtin_profiles[1].key();
    let engine = Engine::new(dir.path().into(), host.clone(), log.clone()).await.unwrap();
    let snapshot = engine.snapshot().await;
    assert_eq!(snapshot["builtin_sources"][0], json!({"id":"zapret2","name":"zapret 2"}));
    assert_ne!(snapshot["profiles"][0]["key"], snapshot["profiles"][1]["key"]);
    assert!(snapshot["subscriptions"].as_array().unwrap().is_empty());
    engine.dispatch("set_server_source", json!({"source":"zapret2"})).await.unwrap();
    engine.dispatch("select_auto_server", json!({})).await.unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(2), async {
        while engine.snapshot().await["auto_selecting"] == true {
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    engine.dispatch("select", json!({"key":selected})).await.unwrap();
    assert!(engine.dispatch("remove_subscription", json!({"id":"zapret2"})).await.is_err());
    engine.shutdown().await.unwrap();
    drop(engine);

    let engine = Engine::new(dir.path().into(), host, log).await.unwrap();
    let snapshot = engine.snapshot().await;
    assert_eq!(snapshot["server_source"], "zapret2");
    assert_eq!(snapshot["selected"], selected);
    assert_eq!(snapshot["profiles"].as_array().unwrap().len(), 2);
    engine.shutdown().await.unwrap();
}

#[test]
fn import_preserves_password_plus_ipv6_and_rejects_unknown() {
    let p = parser::parse_uri(
        "trojan://p%40ss%3Aword+plus@[2001:db8::1]?type=ws&path=%2Fv%3Fed%3D5#Name+Plus",
        None,
    )
    .unwrap();
    assert_eq!(p.outbound["password"], "p@ss:word+plus");
    assert_eq!(p.outbound["server"], "2001:db8::1");
    assert_eq!(p.name, "Name+Plus");
    for suffix in [
        "&foo=secret",
        "&mode=wrong",
        "&authority=user%40example.com",
        "&authority=example.com%3A0",
        "&alpn=http%2F1.1",
    ] {
        assert!(parser::parse_uri(&format!("{}{suffix}", uri()), None).is_err());
    }
}
#[test]
fn identity_and_grpc_options_survive_roundtrip() {
    let a = parser::parse_uri(uri(), Some("source")).unwrap();
    let b = parser::parse_uri(&format!("{}#other", uri()), Some("source")).unwrap();
    assert_eq!(a.key(), b.key());
    let ext = parser::parse_uri(
        &format!("{}&mode=multi&authority=cdn.example.com", uri()),
        None,
    )
    .unwrap();
    assert!(ext.requires_xray());
    assert_ne!(a.identity(), ext.identity());
    let restored: Profile = serde_json::from_value(serde_json::to_value(&ext).unwrap()).unwrap();
    assert_eq!(restored.identity(), ext.identity());
    let c = config::xray(&ext, 1080, "local", &Settings::default(), None).unwrap();
    assert_eq!(
        c["outbounds"][0]["streamSettings"]["grpcSettings"],
        json!({"serviceName":"test","multiMode":true,"authority":"cdn.example.com"})
    );
}
#[test]
fn xray_flat_outbound_settings_match_on_desktop_and_android() {
    let settings = Settings::default();
    for (link, expected) in [
        (
            "vless://11111111-1111-4111-8111-111111111111@vpn.example:443?security=tls&flow=xtls-rprx-vision",
            json!({"address":"vpn.example","port":443,"id":"11111111-1111-4111-8111-111111111111",
                   "encryption":"none","flow":"xtls-rprx-vision"}),
        ),
        (
            "trojan://synthetic@vpn.example:8443",
            json!({"address":"vpn.example","port":8443,"password":"synthetic"}),
        ),
    ] {
        let profile = parser::parse_uri(link, None).unwrap();
        let desktop = config::xray_desktop(&profile, &settings, None, None).unwrap();
        let android = config::android(&profile, &settings, "api", "local").unwrap();
        for config in [&desktop, &android["sever_xray"]] {
            assert_eq!(config["outbounds"][0]["settings"], expected);
        }
    }
}

#[test]
fn strict_json_rejects_duplicates_and_import_limits() {
    for s in [r#"{"a":1,"a":2}"#, r#"{"a":{"x":1,"x":2}}"#] {
        assert!(parser::strict_json(s).is_err());
    }
    let s = format!("{}\n{}#rename\ninvalid", uri(), uri());
    let r = parser::parse_subscription(s.as_bytes(), None).unwrap();
    assert_eq!(r.profiles.len(), 1);
    assert_eq!(r.duplicates, 1);
    assert_eq!(r.rejected[0].line, 3);
    assert!(parser::import(&"x".repeat(parser::MAX_BODY + 1)).is_err());
}
#[test]
fn mihomo_reality_preserves_firefox_with_hybrid_key_exchange() {
    let link = "vless\\://11111111-1111-4111-8111-111111111111@example.com:5555?encryption=none&fp=firefox&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&security=reality&sid=a2&sni=example.net&spx=%2Fsynthetic&support-x25519mlkem768=true&type=tcp";
    let settings = Settings {
        core: "mihomo".into(),
        ..Default::default()
    };
    for (fingerprint, expected) in [("firefox", "firefox"), ("ios", "chrome")] {
        let link = link.replace("fp=firefox", &format!("fp={fingerprint}"));
        let profile = parser::parse_uri(&link, None).unwrap();
        let windows = config::mihomo(&profile, &settings, "api", None).unwrap();
        let android = config::android(&profile, &settings, "api", "local").unwrap();
        let proxy = &windows["proxies"][0];
        assert_eq!(proxy, &android["sever_mihomo"]["proxies"][0]);
        assert_eq!(proxy["client-fingerprint"], expected);
        assert_eq!(proxy["reality-opts"]["support-x25519mlkem768"], true);
        assert_eq!(proxy["reality-opts"]["short-id"], "a2");
        assert!(proxy.get("encryption").is_none());
        assert_eq!(profile.options["spx"], "/synthetic");
    }
}
#[test]
fn android_sidecars_use_local_binding_gvisor_and_routing() {
    let p = parser::parse_uri(&format!("{}&mode=multi", uri()), None).unwrap();
    let settings = Settings {
        core: "mihomo".into(),
        bypass_russian_domains: true,
        ..Default::default()
    };
    let c = config::android(&p, &settings, "api", "secret").unwrap();
    assert!(c.get("sever_xray").is_some());
    assert!(c.get("sever_mihomo").is_none());
    assert_eq!(c["outbounds"][0]["inet4_bind_address"], "127.0.0.1");
    assert_eq!(c["inbounds"][1]["stack"], "gvisor");
    assert_eq!(c["dns"]["servers"][1]["detour"], "proxy");
    assert_eq!(
        c["route"]["rules"][2]["domain_suffix"],
        json!(["xn--p1ai", "su", "ru"])
    );
    assert_eq!(settings.core, "mihomo");
}

#[test]
fn android_proxy_probes_authenticate_and_route_through_the_candidate() {
    let profile = parser::parse_uri(uri(), None).unwrap();
    let mut settings = Settings {
        mode: "tun".into(),
        bypass_russian_domains: true,
        bypass_domains: vec!["example.com".into()],
        ..Default::default()
    };
    let sing = config::android_proxy_probe(&profile, &settings, "api", "probe-secret").unwrap();
    assert_eq!(sing["inbounds"].as_array().unwrap().len(), 1);
    let inbound = &sing["inbounds"][0];
    assert_eq!(inbound["type"], "mixed");
    assert_eq!(inbound["listen"], "127.0.0.1");
    assert_eq!(inbound["listen_port"], settings.mixed_port);
    assert_eq!(
        inbound["users"],
        json!([{"username":"lunaris","password":"probe-secret"}])
    );
    assert_eq!(sing["outbounds"][0]["inet4_bind_address"], "127.0.0.1");
    assert_eq!(sing["route"]["final"], "proxy");
    assert_eq!(sing["route"]["rules"].as_array().unwrap().len(), 2);

    settings.core = "mihomo".into();
    let config = config::android_proxy_probe(&profile, &settings, "api", "probe-secret").unwrap();
    let mihomo = &config["sever_mihomo"];
    assert_eq!(mihomo["tun"]["enable"], false);
    assert_eq!(mihomo["mixed-port"], settings.mixed_port);
    assert_eq!(mihomo["authentication"], json!(["lunaris:probe-secret"]));
    assert_eq!(mihomo["rules"], json!(["MATCH,proxy"]));
}

#[test]
fn custom_bypass_domains_normalize_idna_and_reject_non_domains() {
    let old: Settings = serde_json::from_value(json!({})).unwrap();
    assert!(old.bypass_domains.is_empty());
    let mut settings = Settings {
        bypass_domains: vec![
            " Example.COM. ".into(),
            "пример.рф".into(),
            "example.com".into(),
            "xn--e1afmkfd.xn--p1ai".into(),
        ],
        ..Default::default()
    };
    assert_eq!(
        settings.normalized_bypass_domains().unwrap(),
        vec!["example.com", "xn--e1afmkfd.xn--p1ai"]
    );
    for domain in [
        "",
        "https://example.com",
        "example.com/path",
        "example.com:443",
        "*.example.com",
        ".example.com",
        "example..com",
        "example.com..",
        "example.com,other.com",
        "example.com;DIRECT",
        "user@example.com",
        "127.0.0.1",
        "[::1]",
        "localhost",
        "bad_domain.com",
        "-bad.com",
        "bad-.com",
        "bad domain.com",
        "example.com\nother.com",
        "%65xample.com",
    ] {
        settings.bypass_domains = vec![domain.into()];
        assert!(settings.validate().is_err(), "accepted {domain:?}");
    }
    for domain in [
        format!("{}.com", "x".repeat(64)),
        format!("{}.com", "abcd.".repeat(51)),
    ] {
        settings.bypass_domains = vec![domain];
        assert!(settings.validate().is_err());
    }
}

#[test]
fn custom_bypass_routes_work_alone_and_with_russian_zones_on_both_platforms() {
    let profile = parser::parse_uri(uri(), None).unwrap();
    for russian in [false, true] {
        for core in ["sing-box", "mihomo"] {
            let settings = Settings {
                core: core.into(),
                bypass_russian_domains: russian,
                bypass_domains: vec!["Example.COM".into(), "пример.рф".into()],
                ..Default::default()
            };
            let mut expected = if russian {
                vec!["xn--p1ai", "su", "ru"]
            } else {
                vec![]
            };
            expected.extend(["example.com", "xn--e1afmkfd.xn--p1ai"]);
            let sing = config::sing_box(&profile, &settings, "api", false, None, None).unwrap();
            let android = config::android(&profile, &settings, "api", "local").unwrap();
            let xray = parser::parse_uri(&format!("{}&mode=multi", uri()), None).unwrap();
            let bridge = config::android(&xray, &settings, "api", "local").unwrap();
            let mut sing_box_configs = vec![&sing, &bridge];
            if core == "sing-box" {
                sing_box_configs.push(&android);
            }
            for config in sing_box_configs {
                assert_eq!(
                    config["route"]["rules"][2]["domain_suffix"],
                    json!(expected)
                );
                assert_eq!(config["route"]["rules"][2]["outbound"], "direct");
                assert_eq!(config["route"]["final"], "proxy");
                assert_eq!(config["outbounds"][1]["domain_resolver"], "remote");
                assert_eq!(config["dns"]["servers"][1]["detour"], "proxy");
            }
            let mihomo = config::mihomo(&profile, &settings, "api", None).unwrap();
            let mut rules: Vec<_> = expected
                .iter()
                .map(|s| format!("DOMAIN-SUFFIX,{s},DIRECT"))
                .collect();
            rules.push("MATCH,proxy".into());
            assert_eq!(mihomo["rules"], json!(rules));
            assert_eq!(mihomo["sniffer"]["enable"], true);
            if core == "mihomo" {
                assert_eq!(android["sever_mihomo"]["rules"], json!(rules));
                assert_eq!(android["sever_mihomo"]["secret"], "api");
                assert!(android.get("outbounds").is_none());
            }
        }
    }
    let settings = Settings::default();
    let sing = config::sing_box(&profile, &settings, "api", false, None, None).unwrap();
    assert_eq!(sing["route"]["rules"].as_array().unwrap().len(), 2);
    let mihomo = config::mihomo(&profile, &settings, "api", None).unwrap();
    assert_eq!(mihomo["rules"], json!(["MATCH,proxy"]));
    assert!(mihomo.get("sniffer").is_none());
}

#[cfg(windows)]
#[tokio::test]
#[ignore = "requires the pinned Windows core binaries in assets/core"]
async fn bundled_cores_start_report_traffic_and_release_ports() {
    use lunaris_backend::windows::{free_port, WindowsHost};

    let assets = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
    let profile = parser::parse_uri(
        "vless://b87a2fde-5f5a-458a-baad-f9c179530af1@127.0.0.1:65432",
        None,
    )
    .unwrap();
    let directory = tempfile::tempdir().unwrap();
    for core in ["mihomo", "sing-box", "sing-box-only"] {
        let log = Arc::new(std::sync::Mutex::new(Default::default()));
        let host =
            WindowsHost::isolated_probe(directory.path().join(core), assets.clone(), log.clone());
        let mixed_port = free_port(&[]).unwrap();
        let settings = Settings {
            core: core.into(),
            mixed_port,
            api_port: free_port(&[mixed_port]).unwrap(),
            verify_connection: false,
            ..Default::default()
        };
        let started = std::time::Instant::now();
        let state = host
            .connect(&profile, &settings)
            .await
            .unwrap_or_else(|e| panic!("{core}: {e}\n{:?}", log.lock().unwrap().lines));
        eprintln!("{core} local proxy ready in {:?}", started.elapsed());
        assert_eq!(state.status, "connected");
        let state = host.snapshot().await.unwrap();
        assert_eq!(state.status, "connected", "{core}: {:?}", state.error);
        assert_eq!(host.disconnect().await.unwrap().status, "disconnected");
        assert!(std::net::TcpListener::bind(("127.0.0.1", mixed_port)).is_ok());
    }
}

#[tokio::test]
async fn custom_bypass_settings_persist_rollback_and_clear() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    engine
        .dispatch(
            "settings",
            json!({"bypass_domains":["Example.COM.","пример.рф","example.com"]}),
        )
        .await
        .unwrap();
    let saved = engine.snapshot().await["settings"].clone();
    assert_eq!(
        saved["bypass_domains"],
        json!(["example.com", "xn--e1afmkfd.xn--p1ai"])
    );
    for patch in [
        json!({"bypass_domains":"example.com"}),
        json!({"bypass_domains":[1]}),
        json!({"bypass_domains":null}),
        json!({"bypass_domains":["valid.com","https://invalid.com"]}),
    ] {
        assert!(engine.dispatch("settings", patch).await.is_err());
        assert_eq!(engine.snapshot().await["settings"], saved);
    }
    host.fail.store(true, Ordering::SeqCst);
    assert!(engine
        .dispatch("settings", json!({"bypass_domains":[]}))
        .await
        .is_err());
    assert_eq!(engine.snapshot().await["settings"], saved);
    host.fail.store(false, Ordering::SeqCst);
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    assert_eq!(serde_json::to_value(&repo.state.settings).unwrap(), saved);
    drop(repo);
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    engine
        .dispatch("settings", json!({"bypass_domains":[]}))
        .await
        .unwrap();
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(repo.state.settings.bypass_domains.is_empty());
}
#[test]
fn replacement_requires_unique_logical_server() {
    let p = parser::parse_uri("trojan://old@example.com#One", Some("source")).unwrap();
    let n = parser::parse_uri("trojan://new@example.com#One", Some("source")).unwrap();
    assert_eq!(
        subscriptions::replacement(&p, std::slice::from_ref(&p), std::slice::from_ref(&n)),
        Some(n.key())
    );
    let duplicate = vec![n.clone(), n];
    assert!(subscriptions::replacement(&p, &[p.clone(), p.clone()], &duplicate).is_none());
}
#[test]
fn links_keep_signed_tokens_and_logs_hide_credentials() {
    let url = "https://sub.example/token%2F?a=%26%2B";
    assert_eq!(
        subscriptions::subscription_url(&format!("lunaris://import://{url}")).unwrap(),
        url
    );
    assert!(subscriptions::validate_url("https://user:secret@x.com").is_err());
    let mut log = SafeLog::default();
    log.register(&json!({"password":"synthetic-password","uuid":"synthetic-id"}));
    log.add("synthetic-password https://sub.example/token");
    let text = log.lines.back().unwrap();
    assert!(!text.contains("synthetic-password") && !text.contains("sub.example"));
    for _ in 0..500 {
        log.add("line");
    }
    assert_eq!(log.lines.len(), 300);
}
#[test]
fn quic_probe_and_salamander_are_bounded() {
    let packet =
        latency::initial(&[0, 1, 2, 3, 4, 5, 6, 7], &[8, 9, 10, 11, 12, 13, 14, 15]).unwrap();
    assert_eq!(packet.len(), 1200);
    assert!(!latency::is_reply(&packet, &[0; 8], &[1; 8]));
    for n in 0..128 {
        assert!(!latency::is_reply(&vec![0xff; n], &[0; 8], &[1; 8]));
    }
    let encoded = latency::salamander(&packet, "secret", &[7; 8]);
    assert_eq!(latency::salamander(&encoded, "secret", &[7; 8]), packet);
}

#[test]
fn quic_rfc9001_reply_vectors_verify_integrity() {
    let unhex = |s: &str| {
        s.as_bytes()
            .chunks(2)
            .map(|p| u8::from_str_radix(std::str::from_utf8(p).unwrap(), 16).unwrap())
            .collect::<Vec<_>>()
    };
    let destination = unhex("8394c8f03e515708");
    for vector in ["cf000000010008f067a5502a4262b5004075c0d95a482cd0991cd25b0aac406a5816b6394100f37a1c69797554780bb38cc5a99f5ede4cf73c3ec2493a1839b3dbcba3f6ea46c5b7684df3548e7ddeb9c3bf9c73cc3f3bded74b562bfb19fb84022f8ef4cdd93795d77d06edbb7aaf2f58891850abbdca3d20398c276456cbc42158407dd074ee","ff000000010008f067a5502a4262b5746f6b656e04a265ba2eff4d829058fb3f0f2496ba"]{
        let mut packet=unhex(vector);assert!(latency::is_reply(&packet,&destination,&[]));assert!(!latency::is_reply(&packet,b"wrong-id",&[]));for n in 0..packet.len(){assert!(!latency::is_reply(&packet[..n],&destination,&[]));}*packet.last_mut().unwrap()^=1;assert!(!latency::is_reply(&packet,&destination,&[]));
    }
}

#[test]
fn bootstrap_dns_checks_question_and_compressed_answer() {
    let mut packet = vec![0x12, 0x34, 0x81, 0x80, 0, 1, 0, 1, 0, 0, 0, 0];
    packet.extend(b"\x07example\x03com\0\0\x01\0\x01");
    packet.extend([0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 127, 0, 0, 1]);
    let parse =
        |data: &[u8], id| lunaris_backend::bootstrap::parse_response(data, id, "example.com", 1);
    assert_eq!(
        parse(&packet, 0x1234).unwrap(),
        vec!["127.0.0.1".parse::<std::net::IpAddr>().unwrap()]
    );
    assert!(parse(&packet, 0).is_none());
    assert!(lunaris_backend::bootstrap::parse_response(&packet, 0x1234, "other.com", 1).is_none());
    for n in 0..packet.len() {
        assert!(parse(&packet[..n], 0x1234).is_none());
    }
}
#[tokio::test]
async fn edition_defaults_apply_only_to_fresh_state_and_manual_core_selection_persists() {
    for android in [false, true] {
        let core = if android { "sing-box" } else { "mihomo" };
        for lite in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let host = Arc::new(Fake { android, ..Default::default() });
            let repo = Repository::open_with_edition(dir.path().into(), host.clone(), lite).await.unwrap();
            assert_eq!(repo.state.automatic_core, lite);
            assert_eq!(repo.state.settings.auto_server, lite);
            assert_eq!(repo.state.settings.core, core);
            assert_eq!(repo.state.server_source.as_deref(), if lite { Some("all") } else { None });
            assert!(dir.path().join("state.enc").exists());
            drop(repo);

            // Switching editions must not reset preferences, even without manual edits.
            let engine = Engine::new_with_edition(dir.path().into(), host.clone(), Default::default(), !lite).await.unwrap();
            assert_eq!(engine.snapshot().await["automatic_core"], lite);
            engine.dispatch("settings", json!({"automatic_core":true})).await.unwrap();
            assert_eq!(engine.snapshot().await["automatic_core"], true);
            // Same-valued manual core selection still opts out.
            engine.dispatch("settings", json!({"core":core,"automatic_core":true,"auto_server":false})).await.unwrap();
            assert_eq!(engine.snapshot().await["automatic_core"], false);
            engine.dispatch("settings", json!({"ipv6":true})).await.unwrap();
            assert_eq!(engine.snapshot().await["automatic_core"], false);
            assert!(engine.dispatch("settings", json!({"automatic_core":"yes"})).await.is_err());
            engine.shutdown().await.unwrap();
            drop(engine);
            let repo = Repository::open_with_edition(dir.path().into(), host, true).await.unwrap();
            assert!(!repo.state.automatic_core);
            assert!(repo.state.automatic_core_result.is_none());
            assert!(!repo.state.settings.auto_server);
            assert_eq!(repo.state.settings.core, core);
        }
    }
}

#[tokio::test]
async fn legacy_manual_core_state_without_automatic_flag_is_preserved_in_lite() {
    for android in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let host = Arc::new(Fake { android, ..Default::default() });
        let saved = json!({"settings":{"core":"mihomo","auto_server":false},"server_source":"manual"});
        let mut payload = lunaris_backend::storage::MAGIC.to_vec();
        payload.extend(host.encrypt(saved.to_string().as_bytes()).await.unwrap());
        std::fs::write(dir.path().join("state.enc"),&payload).unwrap();
        let repo = Repository::open_with_edition(dir.path().into(), host, true).await.unwrap();
        assert_eq!(repo.state.settings.core, "mihomo");
        assert!(!repo.state.automatic_core);
        assert!(repo.state.automatic_core_result.is_none());
        assert!(!repo.state.settings.auto_server);
        assert_eq!(repo.state.server_source.as_deref(), Some("manual"));
        assert_eq!(std::fs::read(dir.path().join("state.enc")).unwrap(), payload);
    }
}

#[tokio::test]
async fn vault_is_atomic_and_detects_concurrent_access() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut state = State::default();
    state
        .profiles
        .push(parser::parse_uri("trojan://private-password@example.com", None).unwrap());
    repo.commit(state.clone()).await.unwrap();
    let before = std::fs::read(dir.path().join("state.enc")).unwrap();
    assert!(before.starts_with(b"SEVER2\0"));
    assert!(!String::from_utf8_lossy(&before).contains("private-password"));
    assert!(Repository::open(dir.path().into(), host.clone())
        .await
        .is_err());
    host.fail.store(true, Ordering::SeqCst);
    state.settings.mixed_port = 3080;
    assert!(repo.commit(state).await.is_err());
    assert_eq!(repo.state.settings.mixed_port, 2080);
    assert_eq!(std::fs::read(dir.path().join("state.enc")).unwrap(), before);
    drop(repo);
    host.fail.store(false, Ordering::SeqCst);
    assert_eq!(
        Repository::open(dir.path().into(), host)
            .await
            .unwrap()
            .state
            .profiles
            .len(),
        1
    );
}
#[tokio::test]
async fn engine_snapshots_hide_secrets_and_settings_rollback() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    engine.dispatch("import",json!({"text":"trojan://private-password@one.example#One\ntrojan://other-password@two.example#Two"})).await.unwrap();
    let before = engine.snapshot().await;
    let serialized = before.to_string();
    for secret in ["private-password", "one.example", "outbound"] {
        assert!(!serialized.contains(secret));
    }
    assert_eq!(before["version"], lunaris_backend::VERSION);
    for patch in [
        json!({"mixed_port":1}),
        json!({"unknown":true}),
        json!({"verify_connection":1}),
    ] {
        assert!(engine.dispatch("settings", patch).await.is_err());
    }
    assert_eq!(engine.snapshot().await["settings"], before["settings"]);
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn ping_sort_and_tray_preferences_migrate_and_survive_restart() {
    let old: Settings = serde_json::from_value(json!({"core":"mihomo"})).unwrap();
    assert!(old.auto_sort_ping && old.minimize_to_tray && old.close_to_tray);
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    let patch = json!({"auto_sort_ping":false,"minimize_to_tray":false,"close_to_tray":false});
    engine.dispatch("settings", patch).await.unwrap();
    assert!(engine
        .dispatch("settings", json!({"auto_sort_ping":"false"}))
        .await
        .is_err());
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(!repo.state.settings.auto_sort_ping);
    assert!(!repo.state.settings.minimize_to_tray);
    assert!(!repo.state.settings.close_to_tray);
}

#[tokio::test]
async fn android_site_check_routes_requests_and_rejects_stale_sessions() {
    use tokio::{
        io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
        net::TcpListener,
    };

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let proxy = tokio::spawn(async move {
        for _ in 0..2 {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut greeting = [0; 3];
            socket.read_exact(&mut greeting).await.unwrap();
            assert_eq!(greeting, [5, 1, 0]);
            socket.write_all(&[5, 0]).await.unwrap();
            let mut request = [0; 5];
            socket.read_exact(&mut request).await.unwrap();
            assert_eq!(&request[..4], &[5, 1, 0, 3]);
            let mut host = vec![0; request[4] as usize];
            socket.read_exact(&mut host).await.unwrap();
            assert_eq!(host, b"phone.example");
            assert_eq!(socket.read_u16().await.unwrap(), 80);
            socket
                .write_all(&[5, 0, 0, 1, 127, 0, 0, 1, 0, 80])
                .await
                .unwrap();
            let mut reader = BufReader::new(&mut socket);
            let mut line = String::new();
            reader.read_line(&mut line).await.unwrap();
            assert_eq!(line, "GET /probe HTTP/1.1\r\n");
            loop {
                line.clear();
                if reader.read_line(&mut line).await.unwrap() == 0 || line == "\r\n" {
                    break;
                }
            }
            socket
                .write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                .await
                .unwrap();
        }
    });
    let calls = std::sync::atomic::AtomicUsize::new(0);
    let host = AndroidHost {
        call: Arc::new(move |method, _| {
            assert_eq!(method, "snapshot");
            let session = if calls.fetch_add(1, Ordering::SeqCst) < 3 {
                100
            } else {
                200
            };
            Ok(json!({"status":"connected","site_proxy_port":port,"site_proxy_session":session}))
        }),
    };
    let site = Some("http://phone.example/probe");
    let results = host.check_http_sites(site).await.unwrap();
    assert_eq!(results[0]["domain"], "phone.example");
    assert_eq!(results[0]["status"], 204);
    assert!(results[0]["milliseconds"].as_f64().unwrap() >= 0.);
    assert!(host
        .check_http_sites(site)
        .await
        .unwrap_err()
        .contains("изменилось"));
    proxy.await.unwrap();

    let unconfirmed = AndroidHost {
        call: Arc::new(|_, _| Ok(json!({"status":"error"}))),
    };
    assert!(unconfirmed
        .check_http_sites(site)
        .await
        .unwrap_err()
        .contains("маршрут"));
    let disconnected = AndroidHost {
        call: Arc::new(|_, _| Ok(json!({"status":"disconnected","site_proxy_port":0}))),
    };
    let invalid = disconnected
        .check_http_sites(Some("https://user:pass@phone.example"))
        .await;
    assert!(invalid.unwrap_err().contains("без логина и пароля"));
}

#[tokio::test]
async fn qwdtt_subscription_is_local_private_and_connects_with_automatic_selection_enabled() {
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    let link = "qwdtt:config?peer=%5B2001%3Adb8%3A%3A5%5D%3A80&hashes=first_hash,https%3A%2F%2Fvk.com%2Fcall%2Fjoin%2Fsecond_hash&workers=18&port=9000&pass=p%2Bss%26secret&turn_transport=udp&device_id=bound-device&obfs=video&vk_anon_path=legacy&go_dns=doh-yandex&custom_turn_ips=192.0.2.9%3A443&raw=8443&direct=9443#Home%20VPN";
    assert!(engine
        .dispatch(
            "add_subscription",
            json!({"kind":"qwdtt","url":"https://example.com/"})
        )
        .await
        .is_err());
    for invalid in [
        "qwdtt://config?peer=localhost:0&hashes=test&pass=test",
        "qwdtt://config?peer=localhost:80&hashes=invalid%2Fhash&pass=test",
        "qwdtt://config?peer=localhost:80&hashes=test&pass=test&pass=other",
    ] {
        assert!(engine
            .dispatch("add_subscription", json!({"url":invalid}))
            .await
            .is_err());
    }
    assert_eq!(engine.snapshot().await["subscriptions"], json!([]));

    let initial = engine
        .dispatch("add_subscription", json!({"kind":"qwdtt","url":link}))
        .await
        .unwrap();
    assert_eq!(initial["subscriptions"][0]["kind"], "qwdtt");
    assert_eq!(initial["subscriptions"][0]["name"], "Home VPN");
    assert_eq!(initial["subscriptions"][0]["count"], 1);
    assert_eq!(initial["profiles"][0]["protocol"], "qwdtt");
    assert_eq!(initial["settings"]["qwdtt_mode"], "raw");
    assert_eq!(
        initial["profiles"][0]["source_id"],
        initial["subscriptions"][0]["id"]
    );
    assert_eq!(initial["selected"], initial["profiles"][0]["key"]);
    assert_eq!(
        engine
            .dispatch(
                "get_subscription_link",
                json!({"id": initial["subscriptions"][0]["id"]})
            )
            .await
            .unwrap(),
        link
    );
    for secret in ["first_hash", "second_hash", "secret", "2001:db8::5"] {
        assert!(!initial.to_string().contains(secret));
    }
    assert!(engine
        .dispatch("add_subscription", json!({"url":link}))
        .await
        .is_err());
    let refreshed = engine.dispatch("update_all", json!({})).await.unwrap();
    assert_eq!(refreshed["subscriptions"], initial["subscriptions"]);
    engine
        .dispatch("settings", json!({"auto_server":true}))
        .await
        .unwrap();
    assert!(engine
        .dispatch("settings", json!({"qwdtt_mode":"invalid"}))
        .await
        .is_err());
    engine.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["status"] != "connected" {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(engine.snapshot().await["active"], initial["selected"]);
    assert_eq!(
        *host.probes.lock().unwrap(),
        [initial["selected"].as_str().unwrap()]
    );
    engine.shutdown().await.unwrap();
    drop(engine);

    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    let profile = &repo.state.profiles[0];
    assert_eq!(repo.state.settings.qwdtt_mode, "raw");
    let mut native = repo.state.settings.clone();
    native.core = "sing-box-only".into();
    let raw = config::android(profile, &native, "api", "bridge").unwrap();
    assert!(raw.get("sever_xray").is_none());
    assert_eq!(raw["sever_qwdtt"]["mode"], "raw");
    assert_eq!(raw["sever_qwdtt"]["peer"], "[2001:db8::5]:8443");
    assert!(raw["sever_qwdtt"].get("discover_route").is_none());

    let settings = Settings {
        core: "mihomo".into(),
        qwdtt_mode: "auto".into(),
        ..Default::default()
    };
    let config = config::android(profile, &settings, "api", "bridge").unwrap();
    let qwdtt = &config["sever_qwdtt"];
    assert_eq!(qwdtt["peer"], "[2001:db8::5]:80");
    assert_eq!(qwdtt["password"], "p+ss&secret");
    assert_eq!(qwdtt["hashes"], json!(["first_hash", "second_hash"]));
    assert_eq!(qwdtt["mode"], "wg");
    assert_eq!(qwdtt["discover_route"], true);
    assert_eq!(qwdtt["direct_fallback_port"], 9443);
    assert_eq!(qwdtt["turn_transport"], "udp");
    assert_eq!(qwdtt["device_id"], "bound-device");
    assert_eq!(qwdtt["obfs"], "video");
    assert_eq!(qwdtt["vk_anon_path"], "legacy");
    assert_eq!(qwdtt["go_dns"], "doh-yandex");
    assert_eq!(qwdtt["custom_turn_ips"], "192.0.2.9:443");
    assert_eq!(config["dns"]["strategy"], "ipv4_only");
    assert_eq!(config["outbounds"][0]["type"], "socks");
    assert_eq!(config["outbounds"][0]["password"], "bridge");
    assert!(config.get("sever_mihomo").is_none());
    let wg_settings = Settings {
        qwdtt_mode: "wg".into(),
        ..settings.clone()
    };
    let wg = config::android_proxy_probe(profile, &wg_settings, "api", "bridge").unwrap();
    let wg = &wg["sever_qwdtt"];
    assert_eq!(wg["peer"], "[2001:db8::5]:80");
    assert_eq!(wg["mode"], "wg");
    assert!(wg.get("discover_route").is_none());
    assert!(wg.get("direct_fallback_port").is_none());
    let desktop = config::sing_box(
        profile,
        &settings,
        "api",
        false,
        Some(config::sidecar(1080, "bridge")),
        None,
    )
    .unwrap();
    assert_eq!(
        desktop["route"]["rules"][0]["process_name"],
        json!(["qwdtt.exe"])
    );
}

#[tokio::test]
async fn subscription_copy_returns_exact_saved_link_without_adding_it_to_snapshots() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut state = repo.state.clone();
    let direct = "https://example.invalid/sub?token=fixture%2Babc";
    let wrapped = "lunaris://import://https://example.invalid/sub?token=fixture%2Babc";
    state.subscriptions.extend([
        Subscription {
            id: "legacy".into(),
            url: direct.into(),
            ..Default::default()
        },
        Subscription {
            id: "wrapped".into(),
            url: direct.into(),
            original_link: Some(wrapped.into()),
            ..Default::default()
        },
    ]);
    repo.commit(state).await.unwrap();
    drop(repo);

    let engine = Engine::new(dir.path().into(), host, Default::default())
        .await
        .unwrap();
    assert!(!engine
        .snapshot()
        .await
        .to_string()
        .contains("fixture%2Babc"));
    for (id, expected) in [("legacy", direct), ("wrapped", wrapped)] {
        assert_eq!(
            engine
                .dispatch("get_subscription_link", json!({"id": id}))
                .await
                .unwrap(),
            expected
        );
    }
    assert!(engine
        .dispatch("get_subscription_link", json!({"id": "missing"}))
        .await
        .is_err());
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn qwdtt_teams_import_survives_restart_without_a_vk_call() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    let url = "qwdtt://config?peer=192.0.2.1:56000&hashes=&workers=18&pass=private-pass";
    let state = engine
        .dispatch("add_subscription", json!({"url":url,"kind":"qwdtt"}))
        .await
        .unwrap();
    assert_eq!(state["profiles"][0]["qwdtt_teams_only"], true);
    assert!(!state.to_string().contains("private-pass"));
    assert_eq!(state["settings"]["qwdtt_teams_obfs"], "profile");
    assert!(engine
        .dispatch("settings", json!({"qwdtt_teams_obfs":"bad"}))
        .await
        .is_err());
    engine
        .dispatch("settings", json!({"qwdtt_teams_obfs":"unified"}))
        .await
        .unwrap();
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    let profile = &repo.state.profiles[0];
    assert_eq!(profile.options["hashes"], json!([]));
    let config = config::android(profile, &repo.state.settings, "api", "bridge").unwrap();
    assert_eq!(config["sever_qwdtt"]["obfs"], "unified");
    assert_eq!(config["sever_qwdtt"]["vk_auth_mode"], "teams");
    assert_eq!(repo.state.subscriptions[0].url, url);
}

#[tokio::test]
async fn wrapped_qwdtt_import_saves_a_local_profile_and_copies_the_original_link() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    let url = "qwdtt://config?peer=192.0.2.1%3A56000&hashes=fixture&pass=a%26b%2Bc#Home%20VPN";
    let link = format!("lunaris://import://{url}");
    let snapshot = engine
        .dispatch("add_subscription", json!({"url":link,"kind":"http"}))
        .await
        .unwrap();
    let sub = &snapshot["subscriptions"][0];
    assert_eq!(sub["kind"], "qwdtt");
    assert_eq!(sub["name"], "Home VPN");
    assert_eq!(sub["count"], 1);
    assert_eq!(snapshot["profiles"][0]["protocol"], "qwdtt");
    assert!(!snapshot.to_string().contains("pass="));
    assert_eq!(
        engine
            .dispatch("get_subscription_link", json!({"id":sub["id"]}))
            .await
            .unwrap(),
        link
    );
    for invalid in [url, "lunaris://import//qwdtt://config?peer=192.0.2.1"] {
        assert!(engine
            .dispatch("add_subscription", json!({"url":invalid,"kind":"qwdtt"}))
            .await
            .is_err());
    }
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert_eq!(repo.state.subscriptions.len(), 1);
    assert_eq!(repo.state.subscriptions[0].url, url);
    assert_eq!(repo.state.profiles[0].options["password"], "a&b+c");
}

#[tokio::test]
async fn qwdtt_connection_error_survives_an_idle_host_snapshot() {
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    let link = "qwdtt://config?name=main&peer=qwdtt.example%3A56002&hashes=fixture_hash&workers=18&port=9000&pass=fixture_pass";
    let initial = engine
        .dispatch("add_subscription", json!({"url": link}))
        .await
        .unwrap();
    assert_eq!(initial["subscriptions"][0]["count"], 1);
    host.reject_connection.store(true, Ordering::SeqCst);
    engine.dispatch("connect", json!({})).await.unwrap();
    let failed = tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            let snapshot = engine.dispatch("snapshot", json!({})).await.unwrap();
            if snapshot["status"] == "error" {
                break snapshot;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(failed["error"], "Сервер qWDTT отклонил пароль подключения.");
    let refreshed = engine.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!(refreshed["error"], failed["error"]);
    let disconnected = engine.dispatch("disconnect", json!({})).await.unwrap();
    assert_eq!(disconnected["status"], "disconnected");
    assert!(disconnected["error"].is_null());
    engine.shutdown().await.unwrap();
    drop(engine);

    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    let config = config::android(
        &repo.state.profiles[0],
        &Settings::default(),
        "api",
        "bridge",
    )
    .unwrap();
    assert_eq!(config["sever_qwdtt"]["peer"], "qwdtt.example:56003");
    assert_eq!(config["sever_qwdtt"]["mode"], "raw");
    assert_eq!(config["sever_qwdtt"]["workers"], 18);
}

#[tokio::test]
async fn proxy_get_starts_every_candidate_before_waiting_for_results() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        probe_barrier: Some(tokio::sync::Barrier::new(12)),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host, Default::default())
        .await
        .unwrap();
    let links = (0..11)
        .map(|i| format!("trojan://fixture@proxy-{i}.example"))
        .collect::<Vec<_>>()
        .join("\n");
    engine
        .dispatch("import", json!({"text":links}))
        .await
        .unwrap();
    engine
        .dispatch(
            "add_subscription",
            json!({
                "url":"qwdtt://config?peer=192.0.2.8:56000&hashes=fixture&pass=fixture"
            }),
        )
        .await
        .unwrap();
    engine
        .dispatch("measure", json!({"method":"proxy"}))
        .await
        .unwrap();
    let done = tokio::time::timeout(std::time::Duration::from_secs(2), async {
        loop {
            let snapshot = engine.snapshot().await;
            if snapshot["measuring"] == false {
                break snapshot;
            }
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(done["latency"].as_object().unwrap().len(), 12);
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn android_proxy_batch_uses_distinct_routes_and_opens_both_cores_in_parallel() {
    let state = Arc::new((Mutex::new(Vec::new()), std::sync::Condvar::new()));
    let native = state.clone();
    let host = AndroidHost {
        call: Arc::new(move |method, args| match method {
            "proxy_probe_start" => {
                let config: serde_json::Value =
                    serde_json::from_str(args["config"].as_str().unwrap()).unwrap();
                let (lock, ready) = &*native;
                let mut configs = lock.lock().unwrap();
                configs.push(config);
                ready.notify_all();
                let (_guard, timeout) = ready
                    .wait_timeout_while(configs, std::time::Duration::from_secs(2), |configs| {
                        configs.len() < 2
                    })
                    .unwrap();
                assert!(!timeout.timed_out());
                Err("Локальная проверка запуска".into())
            }
            "proxy_probe_stop" => Ok(serde_json::Value::Null),
            _ => panic!("Unexpected native operation"),
        }),
    };
    let mihomo_settings = Settings {
        core: "mihomo".into(),
        ..Default::default()
    };
    let candidates = [
        "trojan://fixture@first.example",
        "trojan://fixture@second.example",
    ]
    .map(|link| parser::parse_uri(link, None).unwrap());
    let qwdtt = Profile {
        name: "qWDTT".into(),
        source_id: None,
        outbound: json!({"type":"qwdtt","server":"192.0.2.1","server_port":56000}),
        options: json!({"password":"fixture","hashes":["fixture"],"workers":9,"mode":"wg",
            "raw_port":56003,"turn_transport":"tcp","device_id":"fixture"}),
    };
    let profiles = candidates
        .into_iter()
        .chain([qwdtt])
        .map(|profile| (profile.key(), profile))
        .collect();
    use futures_util::StreamExt;
    let results = host
        .probe_many(profiles, &mihomo_settings)
        .collect::<Vec<_>>()
        .await;
    assert_eq!(results.len(), 3);
    assert!(results
        .iter()
        .all(|(_, result)| result.label == "Локальная проверка запуска"));
    let configs = state.0.lock().unwrap();
    let mihomo = configs
        .iter()
        .find_map(|config| config.get("sever_mihomo"))
        .unwrap();
    let users = mihomo["authentication"].as_array().unwrap();
    assert_eq!(users.len(), 2);
    assert_ne!(users[0], users[1]);
    for (index, outbound) in mihomo["proxies"].as_array().unwrap().iter().enumerate() {
        let tag = outbound["name"].as_str().unwrap();
        let (username, _) = users[index].as_str().unwrap().split_once(':').unwrap();
        assert_eq!(username, tag);
        assert_eq!(mihomo["rules"][index], format!("IN-USER,{tag},{tag}"));
    }
    assert_eq!(mihomo["rules"][2], "MATCH,REJECT");
    let sing_box = configs
        .iter()
        .find(|config| config.get("sever_probe_sidecars").is_some())
        .unwrap();
    assert_eq!(
        sing_box["sever_probe_sidecars"][0]["port"],
        sing_box["outbounds"][1]["server_port"]
    );
}

#[tokio::test]
async fn android_selected_proxy_check_starts_the_candidate_when_disconnected() {
    let dir = tempfile::tempdir().unwrap();
    let calls = Arc::new(Mutex::new(Vec::new()));
    let native_calls = calls.clone();
    let host = Arc::new(AndroidHost {
        call: Arc::new(move |method, args| match method {
            "snapshot" => Ok(json!({"status":"disconnected"})),
            "vault_encrypt" => Ok(args["data"].clone()),
            "proxy_probe_start" => {
                native_calls
                    .lock()
                    .unwrap()
                    .push((method.to_string(), args["id"].clone()));
                let config: serde_json::Value =
                    serde_json::from_str(args["config"].as_str().unwrap()).unwrap();
                assert_eq!(config["inbounds"][0]["listen_port"], args["port"]);
                assert_eq!(
                    config["sever_xray"]["outbounds"][0]["settings"]["address"],
                    "proxy.example"
                );
                Err("Диагностика сервиса проверки".into())
            }
            "proxy_probe_stop" => {
                native_calls
                    .lock()
                    .unwrap()
                    .push((method.to_string(), args["id"].clone()));
                Ok(serde_json::Value::Null)
            }
            _ => Err("Unexpected Android operation".into()),
        }),
    });
    let engine = Engine::new(dir.path().into(), host, Default::default())
        .await
        .unwrap();
    let imported = engine
        .dispatch("import", json!({"text":"trojan://fixture@proxy.example"}))
        .await
        .unwrap();
    let key = imported["snapshot"]["selected"].as_str().unwrap();
    engine
        .dispatch("measure", json!({"selected":true}))
        .await
        .unwrap();
    let snapshot = tokio::time::timeout(std::time::Duration::from_secs(2), async {
        loop {
            let snapshot = engine.snapshot().await;
            if snapshot["measuring"] == false {
                break snapshot;
            }
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(
        snapshot["latency"][key]["error"],
        "Диагностика сервиса проверки"
    );
    let calls = calls.lock().unwrap();
    assert_eq!(calls.len(), 2);
    assert_eq!(calls[0].0, "proxy_probe_start");
    assert_eq!(calls[1].0, "proxy_probe_stop");
    assert_eq!(calls[0].1, calls[1].1);
}

// Advance the monotonic timer without waiting for real minutes. Let the monitor,
// measurement and connector tasks run while the clock stays at the requested time.
async fn tick_server_timer(seconds: u64) {
    tokio::time::advance(std::time::Duration::from_secs(seconds)).await;
    for _ in 0..12 {
        tokio::task::yield_now().await;
    }
}

#[tokio::test(start_paused = true)]
async fn periodic_server_check_respects_exclusions_and_only_switches_to_a_faster_server() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine.dispatch("import", json!({"text":
        "trojan://a@example.com:443#First\ntrojan://b@example.com:444#Second\ntrojan://c@example.com:445#Excluded"
    })).await.unwrap();
    let before = engine.snapshot().await;
    let keys = before["profiles"]
        .as_array()
        .unwrap()
        .iter()
        .map(|p| p["key"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert_eq!(before["settings"]["auto_server_minutes"], 10);
    assert_eq!(before["settings"]["keep_working_auto_server"], false);
    engine
        .dispatch(
            "settings",
            // This fixture explicitly checks raw GET times, not an Incy estimate.
            json!({"auto_server":true, "latency_method":"proxy", "server_exclusions":[keys[2]]}),
        )
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    assert_eq!(engine.snapshot().await["active"], keys[0]);
    host.probes.lock().unwrap().clear();
    *host.active_ms.lock().unwrap() = 10.0;
    tick_server_timer(599).await;
    assert!(host.probes.lock().unwrap().is_empty());
    tick_server_timer(1).await;
    let tied = engine.snapshot().await;
    assert_eq!(tied["latency"][&keys[0]]["milliseconds"], 10.0);
    assert_eq!(tied["latency"][&keys[1]]["milliseconds"], 10.0);
    assert!(tied["latency"].get(&keys[2]).is_none());
    assert_eq!(host.starts.lock().unwrap().len(), 1);
    *host.active_ms.lock().unwrap() = 20.0;
    tick_server_timer(600).await;
    let switched = engine.snapshot().await;
    assert_eq!(switched["status"], "connected");
    for field in ["active", "selected", "auto_server_result"] {
        assert_eq!(switched[field], keys[1]);
    }
    assert_eq!(switched["settings"]["auto_server"], true);
    assert_eq!(
        *host.probes.lock().unwrap(),
        [keys[1].clone(), keys[1].clone()]
    );
    assert_eq!(*host.starts.lock().unwrap(), keys[..2]);

    *host.active_ms.lock().unwrap() = 5.0;
    tick_server_timer(600).await;
    assert_eq!(host.probes.lock().unwrap().last(), Some(&keys[0]));
    host.no_reply.store(true, Ordering::SeqCst);
    tick_server_timer(600).await;
    assert_eq!(engine.snapshot().await["status"], "connected");
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    engine.dispatch("disconnect", json!({})).await.unwrap();
    host.probes.lock().unwrap().clear();
    tick_server_timer(600).await;
    assert!(host.probes.lock().unwrap().is_empty());
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_server_check_keeps_a_working_server_until_it_stops_responding() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        active_ms: Mutex::new(50.0),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine
        .dispatch(
            "import",
            json!({"text":"trojan://a@example.com:443#A\ntrojan://b@example.com:444#B"}),
        )
        .await
        .unwrap();
    engine
        .dispatch(
            "settings",
            // This fixture explicitly checks raw GET times, not an Incy estimate.
            json!({"auto_server":true, "latency_method":"proxy", "keep_working_auto_server":true}),
        )
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    let initial = engine.snapshot().await;
    let first = initial["active"].as_str().unwrap();
    let second = initial["profiles"][1]["key"].as_str().unwrap();

    tick_server_timer(600).await;
    let checked = engine.snapshot().await;
    assert_eq!(checked["latency"][first]["milliseconds"], 50.0);
    assert_eq!(checked["latency"][second]["milliseconds"], 10.0);
    assert_eq!(checked["active"], first);
    assert_eq!(checked["auto_server_result"], first);
    assert_eq!(*host.starts.lock().unwrap(), [first]);

    host.active_no_reply.store(true, Ordering::SeqCst);
    tick_server_timer(600).await;
    let switched = engine.snapshot().await;
    assert_eq!(switched["active"], second);
    assert_eq!(switched["auto_server_result"], second);
    assert_eq!(*host.starts.lock().unwrap(), [first, second]);
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(repo.state.settings.keep_working_auto_server);
}

#[tokio::test(start_paused = true)]
async fn network_change_rechecks_after_handover_without_waiting_for_interval() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        android: true,
        network: Mutex::new(Some(10)),
        active_ms: Mutex::new(25.0),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default()).await.unwrap();
    engine.dispatch("import", json!({"text":
        "trojan://a@example.com:443#First\ntrojan://b@example.com:444#Second\ntrojan://c@example.com:445#Excluded"
    })).await.unwrap();
    let state = engine.snapshot().await;
    assert_eq!(state["settings"]["auto_server_on_network_change"], false);
    let keys: Vec<_> = state["profiles"].as_array().unwrap().iter()
        .map(|p| p["key"].as_str().unwrap().to_owned()).collect();
    engine.dispatch("settings", json!({
        "auto_server":true, "keep_working_auto_server":true,
        "latency_method":"proxy", "server_exclusions":[keys[2]]
    })).await.unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    host.probes.lock().unwrap().clear();
    tick_server_timer(1).await;
    *host.network.lock().unwrap() = Some(11);
    tick_server_timer(5).await;
    engine.dispatch("settings", json!({"auto_server_on_network_change":true})).await.unwrap();
    tick_server_timer(1).await;
    tick_server_timer(5).await;
    // Drop Wi-Fi, touch cellular, then settle on a different Wi-Fi.
    *host.network.lock().unwrap() = None;
    host.state.lock().unwrap().status = "connecting".into();
    tick_server_timer(2).await;
    *host.network.lock().unwrap() = Some(12);
    tick_server_timer(1).await;
    *host.network.lock().unwrap() = Some(13);
    tick_server_timer(1).await;
    tick_server_timer(2).await;
    assert!(host.probes.lock().unwrap().is_empty());
    host.state.lock().unwrap().status = "connected".into();
    tick_server_timer(1).await;
    assert_eq!(*host.probes.lock().unwrap(), [keys[1].clone()]);
    assert_eq!(*host.starts.lock().unwrap(), keys[..2]);
    // The same server wins on the next network. Do not reconnect or loop.
    *host.active_ms.lock().unwrap() = 5.0;
    tick_server_timer(1).await;
    *host.network.lock().unwrap() = Some(14);
    tick_server_timer(1).await;
    tick_server_timer(3).await;
    tick_server_timer(10).await;
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    engine.dispatch("select", json!({"key":keys[1]})).await.unwrap();
    *host.network.lock().unwrap() = Some(15);
    tick_server_timer(1).await;
    tick_server_timer(5).await;
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    engine.dispatch("disconnect", json!({})).await.unwrap();
    engine.dispatch("settings", json!({"auto_server":true})).await.unwrap();
    *host.network.lock().unwrap() = Some(16);
    tick_server_timer(1).await;
    tick_server_timer(5).await;
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn network_change_during_probes_invalidates_the_old_winner() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        network: Mutex::new(Some(1)),
        active_ms: Mutex::new(25.0),
        probe_barrier: Some(tokio::sync::Barrier::new(2)),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default()).await.unwrap();
    engine.dispatch("import", json!({"text":
        "trojan://a@example.com:443#First\ntrojan://b@example.com:444#Second"
    })).await.unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    engine.dispatch("settings", json!({
        "auto_server":true, "auto_server_on_network_change":true, "latency_method":"proxy"
    })).await.unwrap();
    tick_server_timer(1).await;
    *host.network.lock().unwrap() = Some(2);
    tick_server_timer(1).await;
    tick_server_timer(3).await;
    assert_eq!(host.probes.lock().unwrap().len(), 1);
    *host.network.lock().unwrap() = Some(3);
    host.probe_barrier.as_ref().unwrap().wait().await;
    tick_server_timer(1).await;
    assert_eq!(host.starts.lock().unwrap().len(), 1);
    tick_server_timer(3).await;
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    host.probe_barrier.as_ref().unwrap().wait().await;
    tick_server_timer(0).await;
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_server_check_follows_android_service_without_ui_polling() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        android: true,
        active_ms: Mutex::new(25.0),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine
        .dispatch("import", json!({"text":"trojan://a@example.com:443#A\ntrojan://b@example.com:444#B"}))
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    tick_server_timer(600).await;
    assert!(host.probes.lock().unwrap().is_empty());
    engine
        .dispatch("settings", json!({"auto_server":true, "auto_server_minutes":1}))
        .await
        .unwrap();
    tick_server_timer(60).await;
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    // The user stops the VPN from Android's notification, outside dispatch().
    host.disconnect().await.unwrap();
    tick_server_timer(60).await;
    assert_eq!(host.probes.lock().unwrap().len(), 1);
    assert_eq!(engine.snapshot().await["status"], "disconnected");
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_server_check_restores_previous_server_only_if_allowed() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine
        .dispatch(
            "import",
            json!({"text":"trojan://a@example.com:443#A\ntrojan://b@example.com:444#B"}),
        )
        .await
        .unwrap();
    engine
        .dispatch("settings", json!({"auto_server":true}))
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    let before = engine.snapshot().await;
    let first = before["active"].as_str().unwrap();
    let second = before["profiles"][1]["key"].as_str().unwrap();
    *host.active_ms.lock().unwrap() = 50.0;
    host.reject_connection.store(true, Ordering::SeqCst);
    tick_server_timer(600).await;
    let restored = engine.snapshot().await;
    assert_eq!(*host.starts.lock().unwrap(), [first, second, first]);
    assert_eq!(restored["active"], first);
    assert_eq!(restored["auto_server_result"], first);
    assert_eq!(restored["status"], "connected");
    engine
        .dispatch("settings", json!({"server_exclusions":[first]}))
        .await
        .unwrap();
    host.reject_connection.store(true, Ordering::SeqCst);
    tick_server_timer(600).await;
    assert_eq!(*host.starts.lock().unwrap(), [first, second, first, second]);
    assert_eq!(engine.snapshot().await["status"], "error");
    engine.shutdown().await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn periodic_server_check_reschedules_and_cancels_stale_results() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake {
        block_probes: true,
        active_ms: Mutex::new(50.0),
        ..Default::default()
    });
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine
        .dispatch(
            "import",
            json!({"text":"trojan://a@example.com:443#A\ntrojan://b@example.com:444#B"}),
        )
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tick_server_timer(0).await;
    let initial = engine.snapshot().await;
    let other = initial["profiles"][1]["key"].clone();
    for minutes in [0, 10081] {
        assert!(engine
            .dispatch("settings", json!({"auto_server_minutes":minutes}))
            .await
            .is_err());
    }
    engine
        .dispatch("settings", json!({"auto_server":true}))
        .await
        .unwrap();
    tick_server_timer(60).await;
    engine
        .dispatch("settings", json!({"auto_server_minutes":1}))
        .await
        .unwrap();
    tick_server_timer(59).await;
    assert!(host.probes.lock().unwrap().is_empty());
    tick_server_timer(1).await;
    assert_eq!(engine.snapshot().await["measuring"], true);
    tick_server_timer(60).await;
    assert_eq!(host.probes.lock().unwrap().len(), 1);
    engine
        .dispatch("settings", json!({"server_exclusions":[other]}))
        .await
        .unwrap();
    tick_server_timer(60).await;
    assert_eq!(engine.snapshot().await["measuring"], false);
    assert_eq!(engine.snapshot().await["active"], initial["active"]);
    assert_eq!(host.probes.lock().unwrap().len(), 1);
    engine
        .dispatch("settings", json!({"server_exclusions":[]}))
        .await
        .unwrap();
    tick_server_timer(60).await;
    assert_eq!(engine.snapshot().await["measuring"], true);
    engine
        .dispatch("select", json!({"key":initial["active"]}))
        .await
        .unwrap();
    tick_server_timer(600).await;
    assert_eq!(engine.snapshot().await["measuring"], false);
    assert_eq!(host.probes.lock().unwrap().len(), 2);
    assert_eq!(host.starts.lock().unwrap().len(), 1);
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert_eq!(repo.state.settings.auto_server_minutes, 1);
}

#[tokio::test]
async fn automatic_server_selection_skips_exclusions_and_saves_the_result() {
    use std::time::Duration;
    use tokio::net::TcpListener;

    let excluded = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let candidate = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    let text = format!(
        "trojan://one@{}#Excluded\ntrojan://two@{}#Candidate",
        excluded.local_addr().unwrap(),
        candidate.local_addr().unwrap()
    );
    engine
        .dispatch("import", json!({"text":text}))
        .await
        .unwrap();
    let before = engine.snapshot().await;
    let excluded_key = before["profiles"][0]["key"].clone();
    let candidate_key = before["profiles"][1]["key"].clone();
    assert_eq!(before["selected"], excluded_key);
    assert_eq!(before["settings"]["auto_server"], false);
    engine
        .dispatch(
            "settings",
            json!({"server_exclusions":[excluded_key],"latency_method":"tcp"}),
        )
        .await
        .unwrap();
    engine
        .dispatch("select_auto_server", json!({}))
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["auto_selecting"] == true {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    let preview = engine.snapshot().await;
    assert_eq!(preview["status"], "disconnected");
    assert_eq!(preview["settings"]["auto_server"], true);
    assert_eq!(preview["auto_server_result"], candidate_key);
    assert_eq!(preview["selected"], candidate_key);
    assert!(preview["active"].is_null());
    candidate.accept().await.unwrap();

    engine.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["status"] != "connected" {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    let after = engine.snapshot().await;
    assert_eq!(after["selected"], candidate_key);
    assert_eq!(after["active"], candidate_key);
    assert_eq!(after["auto_selecting"], false);
    assert!(
        tokio::time::timeout(Duration::from_millis(25), excluded.accept())
            .await
            .is_err()
    );
    candidate.accept().await.unwrap();
    let manual = engine
        .dispatch("select", json!({"key":candidate_key}))
        .await
        .unwrap();
    assert_eq!(manual["settings"]["auto_server"], false);
    assert!(manual["auto_server_result"].is_null());
    assert_eq!(manual["status"], "connected");
    engine
        .dispatch("select", json!({"key":excluded_key}))
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["status"] != "connected" {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(engine.snapshot().await["active"], excluded_key);
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(!repo.state.settings.auto_server);
    assert_eq!(
        repo.state.settings.server_exclusions,
        [excluded_key.as_str().unwrap()]
    );
}

#[tokio::test]
async fn automatic_server_selection_keeps_scope_and_uses_selected_proxy_method() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut state = State {
        subscriptions: ["one", "two"]
            .map(|id| Subscription {
                id: id.into(),
                ..Default::default()
            })
            .into(),
        ..Default::default()
    };
    let choices = [
        (Some("one"), "Медленный"),
        (Some("two"), "Быстрый"),
        (None, "Ручной"),
    ];
    for (source, name) in choices {
        let mut profile = parser::parse_uri("trojan://fixture@127.0.0.1:9", source).unwrap();
        profile.name = name.into();
        state.profiles.push(profile);
    }
    state.selected = Some(state.profiles[0].key());
    let keys = state.profiles.iter().map(Profile::key).collect::<Vec<_>>();
    repo.commit(state).await.unwrap();
    drop(repo);

    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    assert_eq!(engine.snapshot().await["server_source"], "one");
    for (source, expected, probed) in [
        ("one", &keys[0], &keys[..1]),
        ("manual", &keys[2], &keys[2..]),
        ("all", &keys[1], &keys[..]),
    ] {
        host.probes.lock().unwrap().clear();
        engine
            .dispatch("set_server_source", json!({"source":source}))
            .await
            .unwrap();
        engine
            .dispatch("select_auto_server", json!({}))
            .await
            .unwrap();
        let result = tokio::time::timeout(std::time::Duration::from_secs(2), async {
            loop {
                let snapshot = engine.snapshot().await;
                if snapshot["auto_selecting"] == false {
                    break snapshot;
                }
                tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        assert_eq!(result["auto_server_result"], expected.as_str());
        assert_eq!(result["server_source"], source);
        assert_eq!(*host.probes.lock().unwrap(), probed);
    }
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert_eq!(repo.state.server_source(), "all");
}

#[tokio::test]
async fn dns_presets_save_all_three_fields_in_one_request() {
    let dir = tempfile::tempdir().unwrap();
    let engine = Engine::new(
        dir.path().into(),
        Arc::new(Fake::default()),
        Default::default(),
    )
    .await
    .unwrap();
    let state = engine.snapshot().await;
    let presets = state["dns_presets"].as_array().unwrap();
    // Cloudflare is now an opt-in preset.
    engine.dispatch("settings", json!({"cloudflare_dns":true})).await.unwrap();
    for (id, server, bootstrap, tls) in [
        ("google", "8.8.8.8", "8.8.8.8", "dns.google"),
        ("cloudflare", "1.1.1.1", "1.1.1.1", "cloudflare-dns.com"),
        (
            "yandex",
            "77.88.8.8",
            "77.88.8.8",
            "common.dot.dns.yandex.net",
        ),
        ("yandex_quad9", "9.9.9.9", "77.88.8.8", "dns.quad9.net"),
        ("quad9", "9.9.9.9", "9.9.9.9", "dns.quad9.net"),
    ] {
        let preset = presets.iter().find(|p| p["id"] == id).unwrap();
        let fields = json!({
            "dns_server": preset["dns_server"],
            "bootstrap_dns": preset["bootstrap_dns"],
            "dns_tls_name": preset["dns_tls_name"],
        });
        engine.dispatch("settings", fields).await.unwrap();
        let saved = &engine.snapshot().await["settings"];
        assert_eq!(saved["dns_server"], server);
        assert_eq!(saved["bootstrap_dns"], bootstrap);
        assert_eq!(saved["dns_tls_name"], tls);
    }
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn cloudflare_dns_switch_is_persistent_and_blocks_manual_and_automatic_use() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    assert_eq!(engine.snapshot().await["settings"]["cloudflare_dns"], false);
    engine.dispatch("settings", json!({
        "cloudflare_dns": true, "dns_server": "1.1.1.1",
        "dns_tls_name": "cloudflare-dns.com", "bootstrap_dns": "1.1.1.1"
    })).await.unwrap();
    engine
        .dispatch(
            "settings",
            json!({
                "cloudflare_dns":false, "dns_exclusions":["google"], "auto_dns":true
            }),
        )
        .await
        .unwrap();
    let saved = engine.snapshot().await["settings"].clone();
    assert_eq!(saved["dns_server"], "77.88.8.8");
    assert_eq!(saved["bootstrap_dns"], "77.88.8.8");
    assert_eq!(saved["dns_tls_name"], "common.dot.dns.yandex.net");
    for patch in [
        json!({"dns_server":"1.1.1.1"}),
        json!({"dns_server":"::ffff:1.0.0.1"}),
        json!({"bootstrap_dns":"1.0.0.3"}),
        json!({"bootstrap_dns":"2606:4700:4700:0:0:0:0:1111"}),
        json!({"dns_tls_name":"Cloudflare-DNS.com."}),
        json!({"dns_tls_name":"one.one.one.one"}),
        json!({"dns_tls_name":"family.cloudflare-dns.com"}),
    ] {
        assert!(engine.dispatch("settings", patch).await.is_err());
        assert_eq!(engine.snapshot().await["settings"], saved);
    }
    engine.shutdown().await.unwrap();
    drop(engine);
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    assert_eq!(engine.snapshot().await["settings"], saved);
    engine
        .dispatch("import", json!({"text":uri()}))
        .await
        .unwrap();
    let exclusions = json!(["google", "yandex", "quad9"]);
    engine
        .dispatch("settings", json!({"dns_exclusions":exclusions}))
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(2), async {
        while engine.snapshot().await["status"] == "connecting" {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(
        engine.snapshot().await["error"],
        "Все DNS-сервисы исключены из автоподбора."
    );
    assert!(host.starts.lock().unwrap().is_empty());
    engine
        .dispatch("settings", json!({"cloudflare_dns":true}))
        .await
        .unwrap();
    assert_eq!(
        engine.snapshot().await["settings"]["dns_exclusions"],
        exclusions
    );
    engine
        .dispatch("settings", json!({"bootstrap_dns":"1.1.1.1"}))
        .await
        .unwrap();
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn automatic_dns_keeps_the_error_when_all_providers_are_excluded() {
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(dir.path().into(), host.clone(), Default::default())
        .await
        .unwrap();
    engine
        .dispatch("import", json!({"text":uri()}))
        .await
        .unwrap();
    let before = engine.snapshot().await;
    assert_eq!(before["settings"]["auto_dns"], false);
    assert!(engine
        .dispatch("settings", json!({"dns_exclusions":["unknown"]}))
        .await
        .is_err());
    let providers = before["dns_presets"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|p| p["manual_only"] != true)
        .map(|p| p["id"].clone())
        .collect::<Vec<_>>();
    assert!(providers.contains(&json!("quad9")));
    assert!(!providers.contains(&json!("yandex_quad9")));
    engine
        .dispatch(
            "settings",
            json!({"auto_dns":true,"dns_exclusions":providers}),
        )
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["status"] != "error" {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    let after = engine.dispatch("snapshot", json!({})).await.unwrap();
    assert_eq!(after["error"], "Все DNS-сервисы исключены из автоподбора.");
    assert_eq!(after["auto_selecting"], false);
    assert_eq!(after["active_dns"], serde_json::Value::Null);
    assert!(host.starts.lock().unwrap().is_empty());
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn tray_connect_is_idempotent_and_disconnect_stops_the_core() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    assert!(engine.dispatch("connect", json!({})).await.is_err());
    engine
        .dispatch("import", json!({"text":uri()}))
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    engine.dispatch("connect", json!({})).await.unwrap();
    assert_eq!(host.starts.lock().unwrap().len(), 1);
    assert_eq!(engine.snapshot().await["status"], "connected");
    engine.dispatch("disconnect", json!({})).await.unwrap();
    assert_eq!(engine.snapshot().await["status"], "disconnected");
    engine.shutdown().await.unwrap();
}
#[tokio::test]
async fn engine_switch_waits_for_stop_acknowledgement() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    engine
        .dispatch(
            "import",
            json!({"text":"trojan://first@one.example#One\ntrojan://second@two.example#Two"}),
        )
        .await
        .unwrap();
    engine.dispatch("toggle", json!({})).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    let key = engine.snapshot().await["profiles"][1]["key"].clone();
    host.wait_stop.store(true, Ordering::SeqCst);
    let e = engine.clone();
    let switch = tokio::spawn(async move { e.dispatch("select", json!({"key":key})).await });
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    assert!(!switch.is_finished());
    assert_eq!(host.starts.lock().unwrap().len(), 1);
    host.wait_stop.store(false, Ordering::SeqCst);
    host.stop.notify_one();
    switch.await.unwrap().unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    assert_eq!(host.starts.lock().unwrap().len(), 2);
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn subscription_metadata_survives_restart_and_failed_refresh_then_clears() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/subscription", listener.local_addr().unwrap());
    let description = "Новости от создателя\nВторая строка";
    let body = "trojan://synthetic@example.com#Server";
    let encoded = subscriptions::b64(description.as_bytes());
    let responses = [
        format!("HTTP/1.1 200 OK\r\nAnnounce: base64:{encoded}\r\nSubscription-Userinfo: expire=1893456000\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()),
        "HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_string(),
        format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()),
    ];
    let server = tokio::spawn(async move {
        for response in responses {
            let (mut stream, _) =
                tokio::time::timeout(std::time::Duration::from_secs(10), listener.accept())
                    .await
                    .unwrap()
                    .unwrap();
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                let mut byte = [0];
                stream.read_exact(&mut byte).await.unwrap();
                request.extend(byte);
                assert!(request.len() <= 8192);
            }
            stream.write_all(response.as_bytes()).await.unwrap();
        }
    });
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    engine
        .dispatch(
            "settings",
            json!({"update_on_start":false,"update_minutes":0}),
        )
        .await
        .unwrap();
    let snapshot = engine
        .dispatch("add_subscription", json!({"url":url}))
        .await
        .unwrap();
    let id = snapshot["subscriptions"][0]["id"].clone();
    assert_eq!(snapshot["subscriptions"][0]["description"], description);
    assert_eq!(
        snapshot["subscriptions"][0]["userinfo"]["expire"],
        1893456000u64
    );
    engine.shutdown().await.unwrap();
    drop(engine);
    let engine = Engine::new(
        dir.path().into(),
        host,
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    assert_eq!(
        engine.snapshot().await["subscriptions"][0]["description"],
        description
    );
    assert!(engine
        .dispatch("update_subscription", json!({"id":id}))
        .await
        .is_err());
    let failed = engine.snapshot().await;
    assert_eq!(failed["subscriptions"][0]["description"], description);
    assert_eq!(
        failed["subscriptions"][0]["userinfo"]["expire"],
        1893456000u64
    );
    let refreshed = engine
        .dispatch("update_subscription", json!({"id":id}))
        .await
        .unwrap();
    assert!(refreshed["subscriptions"][0]["description"].is_null());
    assert_eq!(refreshed["subscriptions"][0]["userinfo"], json!({}));
    engine.shutdown().await.unwrap();
    server.await.unwrap();
}

// Keep the HTTP response pending until the test has exercised other commands.
async fn delayed_subscription() -> (
    String,
    Arc<tokio::sync::Notify>,
    Arc<tokio::sync::Notify>,
    tokio::task::JoinHandle<()>,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/subscription", listener.local_addr().unwrap());
    let requested = Arc::new(tokio::sync::Notify::new());
    let release = Arc::new(tokio::sync::Notify::new());
    let (started, ready) = (requested.clone(), release.clone());
    let task = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let mut request = Vec::new();
        while !request.ends_with(b"\r\n\r\n") {
            let mut byte = [0];
            stream.read_exact(&mut byte).await.unwrap();
            request.extend(byte);
            assert!(request.len() <= 8192);
        }
        started.notify_one();
        ready.notified().await;
        let body = "trojan://fresh@127.0.0.1:1#Fresh";
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        stream.write_all(response.as_bytes()).await.unwrap();
    });
    (url, requested, release, task)
}

async fn subscribed_engine(
    url: String,
    startup: bool,
) -> (tempfile::TempDir, Arc<Engine>, Arc<Fake>) {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Fake::default());
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut state = State::default();
    state.settings.update_on_start = startup;
    state.settings.update_minutes = 0;
    state.subscriptions.push(Subscription {
        id: "slow".into(),
        name: "Slow subscription".into(),
        url,
        userinfo: json!({}),
        ..Default::default()
    });
    state.profiles = vec![
        parser::parse_uri("trojan://old@127.0.0.1:1#Old", Some("slow")).unwrap(),
        parser::parse_uri("trojan://manual@127.0.0.1:1#Manual", None).unwrap(),
    ];
    state.selected = Some(state.profiles[0].key());
    repo.commit(state).await.unwrap();
    drop(repo);
    let engine = Engine::new(
        dir.path().into(),
        host.clone(),
        Arc::new(Mutex::new(Default::default())),
    )
    .await
    .unwrap();
    (dir, engine, host)
}

#[tokio::test]
async fn automatic_server_selection_keeps_exclusions_after_subscription_refresh() {
    use std::time::Duration;
    use tokio::time::timeout;

    let (url, requested, release, server) = delayed_subscription().await;
    let (_dir, engine, host) = subscribed_engine(url, false).await;
    engine
        .dispatch("select_auto_server", json!({}))
        .await
        .unwrap();
    let previous = timeout(Duration::from_secs(2), async {
        loop {
            let snapshot = engine.snapshot().await;
            if snapshot["auto_selecting"] == false {
                break snapshot["auto_server_result"].clone();
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert!(previous.is_string());

    let refresh = {
        let engine = engine.clone();
        tokio::spawn(async move {
            engine
                .dispatch("update_subscription", json!({"id":"slow"}))
                .await
                .unwrap()
        })
    };
    timeout(Duration::from_secs(2), requested.notified())
        .await
        .unwrap();
    let settings = engine
        .dispatch("settings", json!({"server_exclusions":[previous]}))
        .await
        .unwrap();
    assert!(settings["auto_server_result"].is_null());
    assert!(settings["active"].is_null());

    release.notify_one();
    let refreshed = refresh.await.unwrap();
    server.await.unwrap();
    let updated = &refreshed["selected"];
    assert_ne!(updated, &previous);
    assert_eq!(refreshed["settings"]["server_exclusions"], json!([updated]));
    for command in ["select_auto_server", "connect"] {
        let error = engine.dispatch(command, json!({})).await.unwrap_err();
        assert!(error.contains("исключены из автоподбора"));
    }

    engine
        .dispatch("select", json!({"key":updated}))
        .await
        .unwrap();
    engine.dispatch("connect", json!({})).await.unwrap();
    timeout(Duration::from_secs(2), async {
        while engine.snapshot().await["status"] != "connected" {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(engine.snapshot().await["active"], *updated);
    assert_eq!(*host.probes.lock().unwrap(), [previous.as_str().unwrap()]);
    engine.shutdown().await.unwrap();
}

#[tokio::test]
async fn subscription_downloads_do_not_block_vpn_selection_measurement_or_settings() {
    use std::time::Duration;
    use tokio::time::timeout;
    for method in [
        "update_subscription",
        "update_all",
        "add_subscription",
        "startup",
    ] {
        let (url, requested, release, server) = delayed_subscription().await;
        let (_dir, engine, host) = subscribed_engine(url.clone(), method == "startup").await;
        let pending = if method == "startup" {
            None
        } else {
            let e = engine.clone();
            Some(tokio::spawn(async move {
                e.dispatch(method, json!({"id":"slow","url":url})).await
            }))
        };
        timeout(Duration::from_secs(3), requested.notified())
            .await
            .unwrap();
        let snapshot = timeout(
            Duration::from_secs(1),
            engine.dispatch("snapshot", json!({})),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(snapshot["profiles"].as_array().unwrap().len(), 2);
        // Selection and settings changed during download must survive the merge.
        assert_eq!(snapshot["settings"]["ipv6"], false);
        let key = snapshot["profiles"][1]["key"].clone();
        for (command, args) in [
            ("select", json!({"key":key})),
            ("settings", json!({"ipv6":true})),
            ("toggle", json!({})),
        ] {
            timeout(Duration::from_secs(1), engine.dispatch(command, args))
                .await
                .expect("subscription download blocked a VPN command")
                .unwrap();
        }
        timeout(Duration::from_secs(1), async {
            while engine.snapshot().await["status"] != "connected" {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        assert_eq!(host.starts.lock().unwrap().len(), 1);
        for command in ["measure", "cancel_measure", "disconnect"] {
            timeout(
                Duration::from_secs(1),
                engine.dispatch(command, json!({"selected":true,"method":"tcp"})),
            )
            .await
            .expect("subscription download blocked ping/disconnect")
            .unwrap();
        }
        if let Some(pending) = &pending {
            assert!(!pending.is_finished());
        }
        release.notify_one();
        if let Some(pending) = pending {
            pending.await.unwrap().unwrap();
        }
        server.await.unwrap();
        timeout(Duration::from_secs(2), async {
            while !engine.snapshot().await["profiles"]
                .as_array()
                .unwrap()
                .iter()
                .any(|p| p["name"] == "Fresh")
            {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        let snapshot = engine.snapshot().await;
        assert_eq!(snapshot["selected"], key);
        assert_eq!(snapshot["settings"]["ipv6"], true);
        engine.shutdown().await.unwrap();
    }
}

#[tokio::test]
async fn removing_a_subscription_during_download_does_not_restore_its_profiles() {
    use std::time::Duration;
    use tokio::time::timeout;
    let (url, requested, release, server) = delayed_subscription().await;
    let (dir, engine, host) = subscribed_engine(url, false).await;
    let e = engine.clone();
    let pending = tokio::spawn(async move {
        e.dispatch("update_subscription", json!({"id":"slow"}))
            .await
    });
    timeout(Duration::from_secs(3), requested.notified())
        .await
        .unwrap();
    timeout(
        Duration::from_secs(1),
        engine.dispatch("remove_subscription", json!({"id":"slow"})),
    )
    .await
    .expect("subscription download blocked deletion")
    .unwrap();
    release.notify_one();
    assert!(pending.await.unwrap().is_err());
    server.await.unwrap();
    let snapshot = engine.snapshot().await;
    assert!(snapshot["subscriptions"].as_array().unwrap().is_empty());
    assert_eq!(snapshot["profiles"].as_array().unwrap().len(), 1);
    assert_eq!(snapshot["profiles"][0]["name"], "Manual");
    engine.shutdown().await.unwrap();
    drop(engine);
    let repo = Repository::open(dir.path().into(), host).await.unwrap();
    assert!(repo.state.subscriptions.is_empty());
    assert_eq!(repo.state.profiles.len(), 1);
}

#[tokio::test]
async fn shutdown_does_not_wait_for_subscription_download_or_accept_its_result() {
    use std::time::Duration;
    use tokio::time::timeout;
    let (url, requested, release, server) = delayed_subscription().await;
    let (_dir, engine, _host) = subscribed_engine(url, false).await;
    let before = engine.snapshot().await;
    let e = engine.clone();
    let pending = tokio::spawn(async move { e.dispatch("update_all", json!({})).await });
    timeout(Duration::from_secs(3), requested.notified())
        .await
        .unwrap();
    timeout(Duration::from_secs(1), engine.shutdown())
        .await
        .expect("subscription download blocked shutdown")
        .unwrap();
    release.notify_one();
    pending.await.unwrap().unwrap();
    server.await.unwrap();
    assert_eq!(engine.snapshot().await["profiles"], before["profiles"]);
    assert_eq!(
        engine.snapshot().await["subscriptions"],
        before["subscriptions"]
    );
}

#[test]
fn old_subscriptions_without_description_remain_readable() {
    let subscription: Subscription = serde_json::from_value(
        json!({"id":"old","name":"Existing","url":"https://example.com/sub"}),
    )
    .unwrap();
    assert!(subscription.description.is_none());
    assert_eq!(subscription.name, "Existing");
}

#[cfg(windows)]
#[test]
fn dpapi_roundtrip_and_wrong_data_fails() {
    let plain = b"synthetic credentials";
    let cipher = lunaris_backend::windows::dpapi(plain, false).unwrap();
    assert_ne!(cipher, plain);
    assert_eq!(
        lunaris_backend::windows::dpapi(&cipher, true).unwrap(),
        plain
    );
    assert!(lunaris_backend::windows::dpapi(b"invalid", true).is_err());
}
