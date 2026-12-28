//! VLESS Encryption is an end-to-end remote-wire requirement, not merely TLS.
//! Portable config tests plus opt-in actual pinned-core loopback transport.
use lunaris_backend::{
    config,
    models::{Profile, Settings},
    parser,
    transport_preferences::TransportPreferences,
};
use serde_json::{json, Value};

const ENC: &str = "mlkem768x25519plus.native.0rtt.jdlzvUSjcpWObhguqvFPnfW-Lrwz9dpMuKgYKwaloFM";
fn profile(port: u16, encryption: &str) -> Profile {
    parser::parse_uri(
        &format!(
            "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:{port}?encryption={encryption}"
        ),
        None,
    )
    .unwrap()
}
fn manual() -> Settings {
    Settings {
        core: "sing-box-only".into(),
        mode: "proxy".into(),
        bypass_russian_domains: false,
        bypass_domains: Default::default(),
        ..Default::default()
    }
}
fn assert_exact(doc: &Value, encryption: &str) {
    assert_eq!(
        doc["sever_xray"]["outbounds"][0]["settings"]["encryption"],
        encryption
    );
    assert_eq!(doc["outbounds"][0]["type"], "socks");
    assert_eq!(doc["outbounds"][0]["server"], "127.0.0.1");
    assert_eq!(doc["outbounds"][0]["username"], "sever");
    assert_eq!(
        doc["sever_xray"]["inbounds"][0]["settings"]["auth"],
        "password"
    );
}
#[test]
fn encrypted_profile_keeps_exact_parameter_with_manual_sing_box_and_probe() {
    let p = profile(12345, ENC);
    let s = manual();
    let before = serde_json::to_value(&p).unwrap();
    let doc = config::android(&p, &s, "api", "password").unwrap();
    assert_exact(&doc, ENC);
    let doc = config::android_proxy_probe(&p, &s, "api", "password").unwrap();
    assert_exact(&doc, ENC);
    assert_eq!(doc["inbounds"][0]["users"][0]["username"], "lunaris");
    assert_eq!(serde_json::to_value(&p).unwrap(), before);
    assert_eq!(s.core, "sing-box-only");
    assert!(config::sing_box(&p, &s, "api", false, None, None).is_err());
    // Existing incompatible native-only MUX cannot silently erase encryption.
    let mut invalid = s.clone();
    invalid.profile_transports.insert(
        p.key(),
        TransportPreferences {
            mux: "smux".into(),
            ..Default::default()
        },
    );
    assert!(config::android(&p, &invalid, "api", "password").is_err());
    invalid.profile_transports.get_mut(&p.key()).unwrap().mux = "xray".into();
    let doc = config::android(&p, &invalid, "api", "password").unwrap();
    assert_exact(&doc, ENC);
    assert_eq!(doc["sever_xray"]["outbounds"][0]["mux"]["enabled"], true);
}
#[test]
fn malformed_saved_security_fields_are_never_silently_removed() {
    let s = manual();
    let mut p = profile(12345, ENC);
    for value in [
        Value::Null,
        json!(""),
        json!("bad-encryption"),
        json!(false),
    ] {
        p.options["encryption"] = value;
        assert!(config::android(&p, &s, "api", "password").is_err());
        assert!(config::xray(&p, 1080, "password", &s, None).is_err());
        assert!(config::mihomo(&p, &s, "api", None).is_err());
    }
    let plain = profile(12345, "none");
    let doc = config::android(&plain, &s, "api", "password").unwrap();
    assert!(doc.get("sever_xray").is_none());
    assert_eq!(doc["outbounds"][0]["type"], "vless");
}

#[cfg(windows)]
mod actual {
    use super::*;
    use std::os::windows::process::CommandExt;
    use std::{
        path::{Path, PathBuf},
        process::Stdio,
        time::Duration,
    };
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::{TcpListener, TcpStream},
        process::{Child, Command},
    };
    fn cmd(exe: &Path) -> Command {
        let mut c = std::process::Command::new(exe);
        c.creation_flags(0x08000000);
        let mut cmd = Command::from(c);
        cmd.kill_on_drop(true);
        cmd
    }
    fn port() -> u16 {
        std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port()
    }
    fn json_file(dir: &Path, name: &str, value: &Value) -> PathBuf {
        let p = dir.join(name);
        std::fs::write(&p, serde_json::to_vec(value).unwrap()).unwrap();
        p
    }
    async fn wait_ready(child: &mut Child, port: u16) {
        tokio::time::timeout(Duration::from_secs(8), async {
            loop {
                assert!(
                    child.try_wait().unwrap().is_none(),
                    "core exited before listening"
                );
                if TcpStream::connect(("127.0.0.1", port)).await.is_ok() {
                    return;
                }
                tokio::time::sleep(Duration::from_millis(60)).await;
            }
        })
        .await
        .expect("loopback core startup timeout");
    }
    fn launch(exe: &Path, dir: &Path, cfg: &Path) -> Child {
        let log = std::fs::File::create(cfg.with_extension("log")).unwrap();
        cmd(exe)
            .current_dir(dir)
            .args(["run", "-c"])
            .arg(cfg)
            .stdout(Stdio::from(log.try_clone().unwrap()))
            .stderr(Stdio::from(log))
            .spawn()
            .unwrap()
    }
    fn strings(text: &str, name: &str) -> Vec<String> {
        text.lines()
            .filter_map(|line| {
                let (key, value) = line.trim().split_once(':')?;
                if key.trim_matches('"') != name {
                    return None;
                }
                Some(value.trim().trim_matches('"').to_owned())
            })
            .collect()
    }
    #[tokio::test]
    #[ignore = "requires explicit LUNARIS_TEST_PREPARED_CORES path; synthetic loopback HTTP only"]
    async fn actual_xray_encryption_through_sing_box_bridge() {
        let cores = PathBuf::from(
            std::env::var_os("LUNARIS_TEST_PREPARED_CORES").expect("prepared pinned cores path"),
        );
        let xray = cores.join("xray.exe");
        let sing = cores.join("sing-box.exe");
        let tmp = tempfile::tempdir().unwrap();
        let generated = cmd(&xray)
            .current_dir(tmp.path())
            .arg("vlessenc")
            .output()
            .await
            .unwrap();
        assert!(generated.status.success());
        let keys = String::from_utf8_lossy(&generated.stdout);
        let dec = strings(&keys, "decryption");
        let enc = strings(&keys, "encryption");
        assert_eq!(dec.len(), 2);
        assert_eq!(enc.len(), 2);
        // Official native sing-box's parser rejects the actual wire field, not just
        // a Lunaris-specific validation message.
        let mut s = manual();
        s.mixed_port = port();
        s.api_port = port();
        let plain = profile(12345, "none");
        let mut native = config::sing_box(&plain, &s, "api", false, None, None).unwrap();
        native["outbounds"][0]["encryption"] = json!(enc[0]);
        let bad = json_file(tmp.path(), "native-rejected.json", &native);
        let check = cmd(&sing)
            .current_dir(tmp.path())
            .args(["check", "-c"])
            .arg(&bad)
            .output()
            .await
            .unwrap();
        assert!(!check.status.success());
        assert!(String::from_utf8_lossy(&check.stderr).contains("encryption"));
        for i in 0..2 {
            let server_port = port();
            let sidecar_port = port();
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let http = listener.local_addr().unwrap().port();
            let body = b"encrypted-vless-loopback-ok";
            let responder = tokio::spawn(async move {
                let (mut client, _) = listener.accept().await.unwrap();
                let mut incoming = vec![0u8; 4096];
                let n = client.read(&mut incoming).await.unwrap();
                assert!(String::from_utf8_lossy(&incoming[..n]).starts_with("GET /"));
                let header = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                client.write_all(header.as_bytes()).await.unwrap();
                client.write_all(body).await.unwrap();
            });
            // The upstream server blocks private addresses by default. Allow
            // exactly this synthetic private HTTP endpoint, and nothing else.
            // Production-generated client configuration is not changed.
            let inbound = json!({"log":{"loglevel":"debug"},"inbounds":[{"listen":"127.0.0.1","port":server_port,"protocol":"vless","settings":{"clients":[{"id":"11111111-1111-4111-8111-111111111111"}],"decryption":dec[i]},"streamSettings":{"network":"raw","security":"none"}}],"outbounds":[{"protocol":"freedom","settings":{"firewall":[{"action":"allow","network":"tcp","ip":["127.0.0.1/32"],"port":http.to_string()},{"action":"block"}]}}]});
            let server_cfg = json_file(tmp.path(), &format!("server-{i}.json"), &inbound);
            let mut server = launch(&xray, tmp.path(), &server_cfg);
            wait_ready(&mut server, server_port).await;
            let p = profile(server_port, &enc[i]);
            s.mixed_port = port();
            s.api_port = port();
            let mut doc = config::android(&p, &s, "controller", "password").unwrap();
            assert_exact(&doc, &enc[i]);
            let mut sidecar = doc.as_object_mut().unwrap().remove("sever_xray").unwrap();
            sidecar["inbounds"][0]["port"] = json!(sidecar_port);
            sidecar["log"]["loglevel"] = json!("debug");
            let side_cfg = json_file(tmp.path(), &format!("sidecar-{i}.json"), &sidecar);
            let mut remote = launch(&xray, tmp.path(), &side_cfg);
            wait_ready(&mut remote, sidecar_port).await;
            let cfg = config::sing_box(
                &p,
                &s,
                "controller",
                false,
                Some(config::sidecar(sidecar_port, "password")),
                None,
            )
            .unwrap();
            let sing_cfg = json_file(tmp.path(), &format!("sing-{i}.json"), &cfg);
            let mut local = launch(&sing, tmp.path(), &sing_cfg);
            wait_ready(&mut local, s.mixed_port).await;
            let client = reqwest::Client::builder()
                .no_proxy()
                .proxy(reqwest::Proxy::http(format!("http://127.0.0.1:{}", s.mixed_port)).unwrap())
                .timeout(Duration::from_secs(15))
                .build()
                .unwrap();
            let response = client
                .get(format!("http://127.0.0.1:{http}/"))
                .send()
                .await
                .unwrap_or_else(|e| {
                    for f in [&server_cfg, &side_cfg, &sing_cfg] {
                        eprintln!(
                            "{}: {}",
                            f.file_name().unwrap().to_string_lossy(),
                            std::fs::read_to_string(f.with_extension("log")).unwrap_or_default()
                        );
                    }
                    panic!("encrypted loopback request failed: {e}");
                });
            assert_eq!(response.status(), 200);
            assert_eq!(response.bytes().await.unwrap().as_ref(), body);
            responder.await.unwrap();
            local.kill().await.unwrap();
            remote.kill().await.unwrap();
            server.kill().await.unwrap();
        }
    }
}

#[test]
fn required_reality_extra_authentication_is_not_downgraded() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
    let pv = URL_SAFE_NO_PAD.encode([7u8; 1952]);
    let p=parser::parse_uri(&format!("vless://11111111-1111-4111-8111-111111111111@127.0.0.1:12345?security=reality&sni=localhost&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=1234&fp=chrome&pqv={pv}"),None).unwrap();
    let s = manual();
    let doc = config::android(&p, &s, "api", "password").unwrap();
    assert_eq!(
        doc["sever_xray"]["outbounds"][0]["streamSettings"]["realitySettings"]["mldsa65Verify"],
        pv
    );
    assert!(config::sing_box(&p, &s, "api", false, None, None).is_err());
    assert!(config::mihomo(&p, &s, "api", None).is_err());
    assert!(config::concord(&p, &s, "api", None).is_err());
}

#[tokio::test]
async fn manual_preference_and_actual_bridge_disclosure_do_not_leak_security_fields() {
    use lunaris_backend::{
        engine::{Engine, Host},
        models::CoreState,
        storage::Repository,
        Result,
    };
    use std::{
        sync::{Arc, Mutex},
        time::Duration,
    };
    struct Local(Mutex<CoreState>);
    #[async_trait::async_trait]
    impl Host for Local {
        async fn startup_network_available(&self) -> bool {
            false
        }
        async fn encrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
            Ok(v.to_vec())
        }
        async fn decrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
            Ok(v.to_vec())
        }
        async fn snapshot(&self) -> Result<CoreState> {
            Ok(self.0.lock().unwrap().clone())
        }
        async fn disconnect(&self) -> Result<CoreState> {
            *self.0.lock().unwrap() = CoreState::default();
            self.snapshot().await
        }
        async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
            assert_eq!(s.core, "sing-box-only");
            assert_exact(&config::android(p, s, "api", "password")?, ENC);
            let result = CoreState {
                status: "connected".into(),
                ..Default::default()
            };
            *self.0.lock().unwrap() = result.clone();
            Ok(result)
        }
    }
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(Local(Mutex::new(CoreState::default())));
    let mut repo = Repository::open(dir.path().into(), host.clone())
        .await
        .unwrap();
    let mut state = repo.state.clone();
    let p = profile(12345, ENC);
    state.selected = Some(p.key());
    state.profiles = vec![p];
    state.settings = manual();
    state.settings.ping_on_start = false;
    state.settings.update_on_start = false;
    repo.commit(state).await.unwrap();
    drop(repo);
    let engine = Engine::new_with_edition(dir.path().into(), host, Default::default(), false)
        .await
        .unwrap();
    let before = engine.snapshot().await;
    assert_eq!(before["planned_core"], "sing-box");
    assert_eq!(before["profiles"][0]["vless_encryption"], true);
    assert!(before["effective_core"].is_null());
    assert!(!before.to_string().contains(ENC));
    engine.dispatch("connect", json!({})).await.unwrap();
    let active = tokio::time::timeout(Duration::from_secs(3), async {
        loop {
            let value = engine.dispatch("snapshot", json!({})).await.unwrap();
            if value["status"] == "connected" {
                break value;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(active["settings"]["core"], "sing-box-only");
    assert_eq!(active["effective_core"], "sing-box");
    assert!(!active.to_string().contains(ENC));
    engine.dispatch("disconnect", json!({})).await.unwrap();
    assert!(engine.snapshot().await["effective_core"].is_null());
    engine.shutdown().await.unwrap();
}
