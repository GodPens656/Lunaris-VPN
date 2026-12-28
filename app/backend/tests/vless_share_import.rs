use base64::{
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
    Engine,
};
use lunaris_backend::{
    config,
    models::{Profile, Settings},
    parser,
    redaction::SafeLog,
};
use serde_json::json;

const USER: &str = "11111111-1111-4111-8111-111111111111";
const PBK: &str = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE";

fn link(host: &str, query: &str) -> String {
    format!("vless://{USER}@{host}:443?{query}")
}
fn reality(extra: &str) -> String {
    link(
        "relay.example",
        &format!("security=reality&pbk={PBK}&fp=firefox{extra}"),
    )
}

#[test]
fn empty_reality_optionals_and_implicit_dns_sni_do_not_change_profile_identity() {
    let explicit = parser::parse_uri(&reality("&sni=relay.example"), Some("fixture")).unwrap();
    let defaulted = reality("&sid=&spx=&pqv=");
    // URI, local backup and plain/base64 subscriptions share one normalized profile.
    for body in [defaulted.clone(), STANDARD.encode(defaulted.as_bytes())] {
        let r = parser::parse_subscription(body.as_bytes(), Some("fixture")).unwrap();
        assert!(r.rejected.is_empty());
        assert_eq!(r.profiles.len(), 1);
        let p = &r.profiles[0];
        assert_eq!(p.key(), explicit.key());
        assert_eq!(p.outbound["tls"]["server_name"], "relay.example");
        assert_eq!(p.outbound["tls"]["reality"]["public_key"], PBK);
        assert!(p.outbound["tls"].get("insecure").is_none());
        assert_eq!(p.outbound["tls"]["utls"]["fingerprint"], "firefox");
        assert!(p.options.get("pqv").is_none() && p.options.get("spx").is_none());
    }
    let backup = json!({"version":1,"links":[defaulted]}).to_string();
    assert_eq!(
        parser::import(&backup).unwrap().profiles[0].identity(),
        explicit.identity()
    );
    let mut legacy = explicit.clone();
    legacy.options["pqv"] = json!("");
    assert!(legacy.sing_box_incompatibility().is_none());
    legacy.options["pqv"] = json!(false);
    assert!(legacy.sing_box_incompatibility().is_some());
    let peer = parser::parse_uri(&reality("&peer=sni.example"), None).unwrap();
    assert_eq!(peer.outbound["tls"]["server_name"], "sni.example");
}

#[test]
fn encryption_and_required_reality_verifier_survive_subscription_roundtrip_and_identity() {
    let pqv = URL_SAFE_NO_PAD.encode([0xef; 1952]);
    let other = URL_SAFE_NO_PAD.encode([0xde; 1952]);
    let encryption = format!("mlkem768x25519plus.native.1rtt.100-111-1111.75-0-111.{PBK}");
    let query = format!("&encryption={encryption}&sni=identity.example&sid=Ab23&spx=%2Fprobe&pqv={pqv}&type=grpc&serviceName=grpc-fixture");
    let uri = reality(&query);
    let r = parser::parse_subscription(STANDARD.encode(uri.as_bytes()).as_bytes(), Some("fixture"))
        .unwrap();
    assert!(r.rejected.is_empty());
    let p = &r.profiles[0];
    assert!(p.has_vless_encryption());
    assert_eq!(p.options["encryption"], encryption);
    assert_eq!(p.options["spx"], "/probe");
    assert_eq!(p.options["pqv"], pqv);
    assert_eq!(p.outbound["tls"]["reality"]["short_id"], "ab23");
    assert_eq!(p.outbound["tls"]["server_name"], "identity.example");
    assert_eq!(p.outbound["transport"]["service_name"], "grpc-fixture");
    assert!(p.sing_box_incompatibility().unwrap().contains("pqv"));
    let restored: Profile = serde_json::from_slice(&serde_json::to_vec(p).unwrap()).unwrap();
    assert_eq!(restored.key(), p.key());
    assert_eq!(restored.options, p.options);
    assert_ne!(
        p.identity(),
        parser::parse_uri(&uri.replace(&pqv, &other), None)
            .unwrap()
            .identity()
    );
    assert_ne!(
        p.identity(),
        parser::parse_uri(&uri.replace(&encryption, "none"), None)
            .unwrap()
            .identity()
    );
}

#[test]
fn concord_capable_alpn_is_not_rejected_just_because_xray_cannot_set_it() {
    let extra = "&sni=tls.example&spx=%2F&support-x25519mlkem768=true&alpn=h2%2Chttp%2F1.1&sid=0123&flow=xtls-rprx-vision";
    let p = parser::parse_uri(&reality(extra), None).unwrap();
    // Import does not change policy: only an adapter able to express all fields succeeds.
    let s = Settings {
        core: "concord".into(),
        ..Default::default()
    };
    assert!(config::xray(&p, 1080, "fixture", &s, None).is_err());
    let c = config::concord(&p, &s, "fixture", None).unwrap();
    let proxy = &c["proxies"][0];
    assert_eq!(proxy["alpn"], json!(["h2", "http/1.1"]));
    assert_eq!(proxy["reality-opts"]["public-key"], PBK);
    assert_eq!(proxy["reality-opts"]["short-id"], "0123");
    assert_eq!(proxy["reality-opts"]["support-x25519mlkem768"], true);
    assert_eq!(proxy["flow"], "xtls-rprx-vision");
    assert_eq!(proxy["skip-cert-verify"], false);
    let verification = URL_SAFE_NO_PAD.encode([0xef; 1952]);
    assert!(parser::parse_uri(&reality(&format!("{extra}&pqv={verification}")), None).is_err());
}

#[test]
fn log_removes_verification_values_even_when_short_or_not_yet_registered() {
    for name in ["pqv", "mldsa65Verify", "mldsa65_verify", "mldsa65-verify"] {
        let mut log = SafeLog::default();
        assert!(!log
            .redact(&format!("{name}=short-fixture-key"))
            .contains("short-fixture-key"));
        log.register(&json!({(name): "short-fixture-key"}));
        assert!(!log
            .redact("invalid verifier (short-fixture-key)")
            .contains("short-fixture-key"));
    }
}

#[test]
fn identity_inputs_are_never_mistaken_for_optional_defaults_or_echoed_on_failure() {
    let valid = URL_SAFE_NO_PAD.encode([0x5a; 1952]);
    let long_bad = URL_SAFE_NO_PAD.encode([0x5a; 1951]);
    for uri in [
        reality("&sni="),
        reality("&sni=id.example&peer=other.example"),
        reality("&pqv=not-a-valid-reality-identity-key"),
        reality(&format!("&pqv={long_bad}")),
        reality(&format!("&pqv={valid}%3D")),
        reality(&format!("&pqv=&pqv={valid}")),
        reality("&sid=ab1"),
        reality("&spx=bad-relative-path"),
        reality("&spx=%2Fpath%0d%0abroken"),
        reality("").replace(PBK, "bad"),
        reality(&format!("&pqv={valid}")).replace("security=reality", "security=tls"),
        reality("").replace("relay.example", "192.0.2.4"),
        reality("").replace("relay.example", "[2001:db8::4]"),
        link("relay.example", "encryption=&security=none"),
    ] {
        let error = parser::parse_uri(&uri, None).unwrap_err();
        assert!(!error.contains(&valid) && !error.contains(&long_bad) && !error.contains(PBK));
    }
}
#[test]
fn android_concord_firefox_raw_tcp_keeps_identity_and_vless_encryption_without_vision() {
    // Synthetic credentials independently generated for these two public-key fields. This
    // exercises the real share importer and the distinct Android connect and probe builders.
    let reality_key = URL_SAFE_NO_PAD.encode([0x3b; 32]);
    let relay_key = URL_SAFE_NO_PAD.encode([0x61; 32]);
    assert_eq!((relay_key.len(), reality_key.len()), (43, 43));
    let encryption = format!("mlkem768x25519plus.native.0rtt.{relay_key}");
    let uri = link("origin.example.invalid", &format!(
        "encryption={encryption}&fp=firefox&pbk={reality_key}&security=reality&sid=B7&sni=front.example.invalid&spx=%2Ffixture-path&support-x25519mlkem768=true&type=tcp#demo"
    ));
    let imported = parser::import(&uri).unwrap();
    assert!(imported.rejected.is_empty());
    assert_eq!(imported.profiles.len(), 1);
    let p = &imported.profiles[0];
    let original = serde_json::to_value(p).unwrap();
    let settings = Settings { core: "concord".into(), ..Settings::default() };
    for native in [
        config::android(p, &settings, "local-api", "local-password"),
        config::android_proxy_probe(p, &settings, "local-api", "local-password"),
    ] {
        let native = native.expect("native Concord must accept the share without substituting a core");
        assert!(native.get("sever_xray").is_none() && native.get("sever_mihomo").is_none());
        let proxy = &native["sever_concord"]["proxies"][0];
        assert_eq!(proxy["type"], "vless");
        assert_eq!(proxy["server"], "origin.example.invalid");
        assert_eq!(proxy["servername"], "front.example.invalid");
        assert_eq!(proxy["uuid"], USER);
        assert_eq!(proxy["encryption"], encryption);
        assert_eq!(proxy["client-fingerprint"], "firefox");
        assert!(proxy.get("flow").is_none());
        assert_eq!(proxy["tls"], true);
        assert_eq!(proxy["skip-cert-verify"], false);
        assert_eq!(proxy["reality-opts"], json!({
            "public-key":reality_key,"short-id":"b7","support-x25519mlkem768":true
        }));
    }
    assert_eq!(serde_json::to_value(p).unwrap(), original);
    assert_eq!(p.options["spx"], "/fixture-path");
    // A user who selects Xray still gets the original Xray-only non-root spider path.
    let x = config::xray(p, 1080, "local-password", &settings, None).unwrap();
    assert_eq!(x["outbounds"][0]["streamSettings"]["realitySettings"]["spiderX"], "/fixture-path");
}
