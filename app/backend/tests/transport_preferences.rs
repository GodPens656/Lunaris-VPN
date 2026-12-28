use lunaris_backend::{
    config,
    models::{Profile, Settings},
    transport_preferences::TransportPreferences,
};
use serde_json::{json, Value};

fn profile(kind: &str) -> Profile {
    let mut outbound = json!({"type":kind,"server":"127.0.0.1","server_port":9443,
        "tls":{"enabled":true,"server_name":"example.test"}});
    if kind == "vless" {
        outbound["uuid"] = json!("00000000-0000-4000-8000-000000000001");
    } else {
        outbound["password"] = json!("offline-sample");
    }
    Profile {
        name: "Synthetic local profile".into(),
        outbound,
        options: json!({}),
        source_id: None,
    }
}
fn saved(core: &str, p: &Profile, mux: &str, fragment: bool) -> Settings {
    let mut s = Settings {
        core: core.into(),
        ..Settings::default()
    };
    s.profile_transports.insert(
        p.key(),
        TransportPreferences {
            mux: mux.into(),
            fragment,
            ..Default::default()
        },
    );
    s
}
fn android(p: &Profile, s: &Settings) -> Value {
    config::android(p, s, "localtest", "offline-local-only").unwrap()
}
fn sing_out(c: &Value) -> &Value {
    &c["outbounds"][0]
}
fn xray_out(c: &Value) -> &Value {
    &c["sever_xray"]["outbounds"][0]
}

#[test]
fn native_sing_box_keeps_reality_vision_and_other_transports_in_process() {
    let reality = lunaris_backend::parser::parse_uri(
        "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=reality&sni=example.org&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=1234&spx=%2Fpath&support-x25519mlkem768=true&flow=xtls-rprx-vision",
        None,
    ).unwrap();
    assert!(reality.requires_xray()); // the hybrid mode still uses Xray
    let s = Settings { core: "sing-box-only".into(), ..Default::default() };
    let mut grpc = profile("vless");
    grpc.outbound["transport"] = json!({"type":"grpc","service_name":"test"});
    for p in [reality, profile("vless"), profile("hysteria2"), profile("trojan"), grpc] {
        let key = p.key();
        let mut expected = p.outbound.clone();
        expected["tag"] = json!("proxy");
        for doc in [
            config::sing_box(&p, &s, "api", false, None, None).unwrap(),
            android(&p, &s),
            config::android_proxy_probe(&p, &s, "api", "local").unwrap(),
        ] {
            assert!(doc.get("sever_xray").is_none());
            assert_eq!(sing_out(&doc), &expected);
        }
        assert!(config::sing_box(&p, &s, "api", false, Some(config::sidecar(1080, "local")), None).is_err());
        assert_eq!(key, p.key());
    }
}

#[test]
fn native_sing_box_uses_native_fragmentation_unless_mux_cool_is_explicit() {
    let p = profile("vless");
    for mux in ["off", "smux", "yamux", "h2mux"] {
        let doc = android(&p, &saved("sing-box-only", &p, mux, true));
        assert!(doc.get("sever_xray").is_none());
        assert_eq!(sing_out(&doc)["tls"]["record_fragment"], true);
        if mux != "off" {
            assert_eq!(sing_out(&doc)["multiplex"]["protocol"], mux);
        }
    }
    let doc = android(&p, &saved("sing-box-only", &p, "xray", true));
    assert_eq!(sing_out(&doc)["type"], "socks");
    assert_eq!(xray_out(&doc)["mux"]["enabled"], true);
    assert!(xray_out(&doc)["streamSettings"]["finalmask"].is_object());
}

#[test]
fn native_sing_box_rejects_xray_only_profiles_without_losing_parameters() {
    let s = Settings { core: "sing-box-only".into(), ..Default::default() };
    for (transport, options) in [
        ("xhttp", json!({})),
        ("grpc", json!({"grpc_mode":"multi"})),
        ("grpc", json!({"grpc_authority":"example.org"})),
    ] {
        let mut p = profile("vless");
        p.outbound["transport"] = json!({"type":transport});
        p.options = options;
        assert!(config::android(&p, &s, "api", "local").unwrap_err().contains("sing-box / Xray"));
        assert!(config::sing_box(&p, &s, "api", false, None, None).is_err());
        assert!(android(&p, &Settings::default()).get("sever_xray").is_some());
    }
}

#[test]
fn old_settings_and_disabled_options_keep_original_configuration() {
    let empty: Settings = serde_json::from_value(json!({})).unwrap();
    assert!(empty.profile_transports.is_empty());
    let p = profile("vless");
    let plain = android(&p, &empty);
    assert!(plain["sever_xray"].is_object());
    assert_eq!(plain, android(&p, &saved("sing-box", &p, "off", false)));
    assert!(xray_out(&plain).get("mux").is_none());
    assert!(xray_out(&plain)["streamSettings"]
        .get("finalmask")
        .is_none());
}
#[test]
fn preferences_belong_to_only_one_server_and_do_not_mutate_identity() {
    let p = profile("vless");
    let identity = p.key();
    let mut other = p.clone();
    other.outbound["server_port"] = json!(9444);
    let s = saved("sing-box", &p, "h2mux", true);
    let _ = android(&p, &s);
    assert_eq!(p.key(), identity);
    assert_ne!(other.key(), identity);
    assert_eq!(android(&other, &s), android(&other, &Settings::default()));
}
#[test]
fn xray_hello_uses_requested_ranges_on_the_remote_not_local_socks() {
    let p = profile("trojan");
    let mut s = saved("sing-box", &p, "off", true);
    let t = s.profile_transports.get_mut(&p.key()).unwrap();
    t.size = "12-24".into();
    t.delay = "0-4".into();
    let c = android(&p, &s);
    assert_eq!(sing_out(&c)["type"], "socks");
    assert!(sing_out(&c).get("tls").is_none());
    let dest = xray_out(&c);
    assert_eq!(
        dest["streamSettings"]["finalmask"]["tcp"][0],
        json!({
        "type":"fragment","settings":{"packets":"tlshello","length":"12-24","delay":"0-4"}})
    );
    assert_eq!(
        dest["streamSettings"]["tlsSettings"]["allowInsecure"],
        false
    );
    assert_eq!(
        dest["streamSettings"]["tlsSettings"]["serverName"],
        "example.test"
    );
    assert!(dest.get("mux").is_none());
}
#[test]
fn native_sing_protocols_switch_to_real_remote_outbound_and_keep_tls() {
    for mux in ["h2mux", "smux", "yamux"] {
        let p = profile("vless");
        let mut s = saved("sing-box", &p, mux, true);
        let t = s.profile_transports.get_mut(&p.key()).unwrap();
        t.padding = true;
        t.streams = 12;
        let c = android(&p, &s);
        let remote = sing_out(&c);
        assert!(c.get("sever_xray").is_none());
        assert_eq!(remote["type"], "vless");
        assert_eq!(
            remote["multiplex"],
            json!({"enabled":true,"protocol":mux,"max_streams":12,"padding":true})
        );
        assert_eq!(remote["tls"]["record_fragment"], true);
        assert_eq!(remote["tls"]["server_name"], "example.test");
        assert!(c["dns"]["servers"]
            .as_array()
            .unwrap()
            .iter()
            .all(|server| server["tls"].get("record_fragment").is_none()));
        assert!(c["outbounds"][1].get("multiplex").is_none());
    }
}
#[test]
fn xray_mux_is_not_sing_mux_and_does_not_change_udp_443() {
    let p = profile("vless");
    let s = saved("sing-box-only", &p, "xray", true);
    let desktop = config::xray(&p, 1080, "offline", &s, None).unwrap();
    let remote = sing_out(&desktop);
    assert_eq!(
        remote["mux"],
        json!({"enabled":true,"concurrency":8,"xudpConcurrency":-1,"xudpProxyUDP443":"skip"})
    );
    assert!(remote.get("multiplex").is_none());
    assert!(remote["streamSettings"]["finalmask"].is_object());
    assert!(desktop["outbounds"]
        .as_array()
        .unwrap()
        .iter()
        .skip(1)
        .all(|o| o.get("mux").is_none()));
}
#[test]
fn mihomo_uses_per_proxy_smux_and_refuses_unavailable_fragment() {
    let p = profile("trojan");
    let s = saved("mihomo", &p, "smux", false);
    let d = config::mihomo(&p, &s, "localtest", None).unwrap();
    assert_eq!(
        d["proxies"][0]["smux"],
        json!({"enabled":true,"protocol":"smux","max-streams":8,"padding":false})
    );
    assert!(d.get("smux").is_none());
    assert!(d["proxies"][1].get("smux").is_none());
    let a = android(&p, &s);
    assert_eq!(a["sever_mihomo"]["proxies"][0], d["proxies"][0]);
    assert!(config::mihomo(&p, &saved("mihomo", &p, "smux", true), "localtest", None).is_err());
}
#[test]
fn incompatible_protocols_flow_and_transports_do_not_silently_change_settings() {
    for (kind, network, flow) in [
        ("hysteria2", "tcp", ""),
        ("vless", "tcp", "xtls-rprx-vision"),
        ("vless", "grpc", ""),
        ("trojan", "xhttp", ""),
        ("vless", "http", ""),
    ] {
        let mut p = profile(kind);
        if network != "tcp" {
            p.outbound["transport"] = json!({"type":network});
        }
        if !flow.is_empty() {
            p.outbound["flow"] = json!(flow);
        }
        for (core, mode) in [
            ("sing-box", "h2mux"),
            ("sing-box", "xray"),
            ("mihomo", "yamux"),
        ] {
            assert!(
                config::android(&p, &saved(core, &p, mode, false), "localtest", "offline").is_err(),
                "{kind} {network} {flow} {core} {mode}"
            );
        }
    }
    let mut no_tls = profile("vless");
    no_tls.outbound.as_object_mut().unwrap().remove("tls");
    assert!(config::android(
        &no_tls,
        &saved("sing-box", &no_tls, "off", true),
        "localtest",
        "offline"
    )
    .is_err());
    let p = profile("vless");
    assert!(config::xray_desktop(&p, &saved("sing-box", &p, "smux", false), None, None).is_err());
}
#[test]
fn unsupported_xray_profile_falls_back_to_real_native_fragment_and_rejects_muxcool() {
    let mut p = profile("vless");
    p.outbound["packet_encoding"] = json!("packetaddr");
    let c = android(&p, &saved("sing-box", &p, "off", true));
    assert!(c.get("sever_xray").is_none());
    assert_eq!(sing_out(&c)["tls"]["record_fragment"], true);
    assert!(config::android(
        &p,
        &saved("sing-box", &p, "xray", false),
        "localtest",
        "offline"
    )
    .is_err());
}
#[test]
fn invalid_transport_input_is_rejected_without_touching_existing_schema() {
    let p = profile("vless");
    for (size, delay) in [
        ("0-4", "1"),
        ("3-2", "1"),
        ("1", "1001"),
        ("12ms", "2"),
        ("16385", "2"),
        ("1", "-1"),
    ] {
        let mut s = saved("sing-box", &p, "off", true);
        let t = s.profile_transports.get_mut(&p.key()).unwrap();
        t.size = size.into();
        t.delay = delay.into();
        assert!(s.validate().is_err(), "{size},{delay}");
    }
    let mut s = saved("sing-box", &p, "h2mux", false);
    s.profile_transports.get_mut(&p.key()).unwrap().streams = 0;
    assert!(s.validate().is_err());
    assert!(saved("sing-box", &p, "nonsense", false).validate().is_err());
    s.profile_transports.clear();
    s.profile_transports
        .insert("bad-key".into(), Default::default());
    assert!(s.validate().is_err());
}
