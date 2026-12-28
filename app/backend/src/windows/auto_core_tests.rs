//! Windows coverage for the exact effective settings that automatic selection passes
//! to the host. Native fixture servers are loopback-only: no real VPN adapter,
//! proxy settings, installed subscription, internet or trust-store mutation.
use super::*;
use crate::{engine::Host, transport_preferences::TransportPreferences};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
};

fn fixture_settings(core: &str, profile: &Profile, mode: &str, target: u16) -> Settings {
    use crate::models::AutomaticCoreRecipe::*;
    let recipe = match (core, mode) {
        ("concord", "baseline") => Concord,
        ("mihomo", "baseline") => Mihomo,
        ("mihomo", "mux") => MihomoMux,
        ("sing-box-only", "baseline") => Sing,
        ("sing-box-only", "fragment") => SingFragment,
        ("sing-box-only", "mux") => SingMux,
        ("sing-box", "baseline") => Hybrid,
        ("sing-box", "fragment") => HybridFragment,
        ("sing-box", "mux") => HybridMux,
        _ => unreachable!(),
    };
    let mixed = free_port(&[target]).unwrap();
    let mut baseline = Settings {
        core: "mihomo".into(), // unrelated saved user setting
        mode: "proxy".into(),
        mixed_port: mixed,
        api_port: free_port(&[mixed, target]).unwrap(),
        verify_connection: false,
        dns_kind: "udp".into(),
        dns_server: "127.0.0.1".into(),
        bootstrap_dns: "127.0.0.1".into(),
        dns_tls_name: "localhost".into(),
        bypass_russian_domains: false,
        probe_url: format!("https://127.0.0.1:{target}/verify"),
        ..Default::default()
    };
    baseline.profile_transports.insert(
        profile.key(),
        TransportPreferences {
            fragment: true,
            mux: "xray".into(),
            streams: 5,
            size: "11-24".into(),
            ..Default::default()
        },
    );
    let before = baseline.clone();
    let trial = crate::engine::windows_test_candidate(profile, &baseline, recipe)
        .unwrap_or_else(|| panic!("planner unexpectedly rejected fixture: {core}/{mode}"));
    // Reconstruct the same remembered recipe without touching saved preference.
    let cached = crate::engine::windows_test_candidate(profile, &baseline, recipe).unwrap();
    assert!(trial == cached);
    assert!(baseline == before);
    assert_eq!(trial.automatic_strict_hybrid, core == "sing-box");
    trial
}

async fn start_fixture(
    assets: &Path,
    work: &Path,
    binary: &str,
    cfg: Value,
    port: u16,
) -> (Session, Log) {
    let mut session = Session::new(work, true);
    let log = Log::default();
    let path = session.config(work, "fixture", &cfg, &log).unwrap();
    let path = path.to_string_lossy();
    let exe = assets.join("core").join(binary);
    let xray_args: [&str; 4] = ["run", "-test", "-c", &path];
    let sing_args: [&str; 3] = ["check", "-c", &path];
    checked(
        &exe,
        if binary == "xray.exe" {
            &xray_args
        } else {
            &sing_args
        },
        &log,
    )
    .await
    .unwrap_or_else(|e| panic!("fixture config: {e}; {:?}", log.lock().unwrap().lines));
    session.job = Some(Job::new().unwrap());
    session
        .spawn(&exe, &["run", "-c", &path], &log)
        .await
        .unwrap();
    let deadline = Instant::now() + Duration::from_secs(8);
    loop {
        assert!(session.alive(), "fixture exited");
        if local_port_ready(port).await {
            break;
        }
        assert!(Instant::now() < deadline, "fixture not ready");
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
    (session, log)
}

fn read_remote_cfg(session: &Session, core: &str) -> Value {
    // All fixture credentials are generated; nothing from user settings or records.
    let wanted = match core {
        "mihomo" => "config.yaml",
        "sing-box" => "session-xray-",
        _ => "session-main-",
    };
    let path = session
        .paths
        .iter()
        .find(|p| p.file_name().unwrap().to_string_lossy().starts_with(wanted))
        .unwrap();
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

async fn check_exchange(mixed: u16, target: &TcpListener) -> crate::Result<()> {
    let addr = target.local_addr().unwrap();
    tokio::time::timeout(Duration::from_secs(8), async {
        let task = async {
            let client = reqwest::Client::builder()
                .no_proxy()
                .proxy(reqwest::Proxy::http(format!("http://127.0.0.1:{mixed}")).unwrap())
                .timeout(Duration::from_secs(7))
                .build()
                .unwrap();
            let response = client
                .get(format!("http://{addr}/native-auto-fixture"))
                .send()
                .await
                .map_err(|e| format!("{e}"))?;
            let status = response.status();
            let text = response.text().await.map_err(|e| e.to_string())?;
            if !status.is_success() || text != "ok" {
                return Err(format!(
                    "fixture response status={status}, body bytes={}",
                    text.len()
                ));
            }
            Ok::<_, String>(())
        };
        let peer = async {
            let (mut stream, _) = target.accept().await.unwrap();
            let mut head = Vec::new();
            while !head.ends_with(b"\r\n\r\n") {
                assert!(head.len() < 16384);
                head.push(stream.read_u8().await.unwrap());
            }
            assert!(head.starts_with(b"GET /native-auto-fixture HTTP/1."));
            stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                .await
                .unwrap();
            Ok::<_, String>(())
        };
        tokio::try_join!(task, peer).map(|_| ())
    })
    .await
    .map_err(|_| "loopback outbound exchange timed out".to_string())?
}

#[tokio::test]
#[ignore = "requires prepared Windows cores and LUNARIS_TEST_CONCORD_EXE pinned asset; loopback only"]
async fn native_auto_trials_keep_effective_core_and_transport() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path();
    let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
    let pin = std::env::var_os("LUNARIS_TEST_CONCORD_EXE").expect("pinned asset");
    let home = root.join("optional-cores/concord/windows-x64-0.1.1.3");
    fs::create_dir_all(&home).unwrap();
    fs::copy(pin, home.join("concord.exe")).unwrap();
    let id = uuid::Uuid::new_v4().to_string();
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    let a = free_port(&[target_port]).unwrap();
    let b = free_port(&[target_port, a]).unwrap();
    let c = free_port(&[target_port, a, b]).unwrap();
    let cert_bundle = checked(
        assets.join("core/sing-box.exe"),
        &["generate", "tls-keypair", "localhost"],
        &Log::default(),
    )
    .await
    .unwrap();
    let (key, cert) =
        cert_bundle.split_at(cert_bundle.find("-----BEGIN CERTIFICATE-----").unwrap());
    let keys = checked(
        assets.join("core/sing-box.exe"),
        &["generate", "reality-keypair"],
        &Log::default(),
    )
    .await
    .unwrap();
    let mut keys = keys
        .lines()
        .map(|line| line.split_whitespace().last().unwrap());
    let private = keys.next().unwrap();
    let public = keys.next().unwrap();
    let (_remote,remote_log) = start_fixture(&assets, root, "sing-box.exe", json!({
        "inbounds":[{"type":"vless","listen":"127.0.0.1","listen_port":a,"users":[{"uuid":id}],
            "multiplex":{"enabled":true},
            "tls":{"enabled":true,"key":key,"certificate":cert}},
            {"type":"trojan","listen":"127.0.0.1","listen_port":b,"users":[{"password":"fixture-local"}],
             "tls":{"enabled":true,"key":key,"certificate":cert}},
            {"type":"vless","listen":"127.0.0.1","listen_port":c,"users":[{"uuid":id}],
             "tls":{"enabled":true,"server_name":"localhost","reality":{"enabled":true,
                "handshake":{"server":"127.0.0.1","server_port":b},"private_key":private,"short_id":["0123456789"]}}}],
        "outbounds":[{"type":"direct"}]
    }), a).await;
    let x = free_port(&[target_port, a, b, c]).unwrap();
    let (_xray_remote,xray_log) = start_fixture(
        &assets,
        root,
        "xray.exe",
        json!({
            "inbounds":[{"protocol":"vless","listen":"127.0.0.1","port":x,
                 "settings":{"clients":[{"id":id}],"decryption":"none"}}],
            "outbounds":[{"protocol":"freedom", "settings":{"firewall":[{"action":"allow","network":"tcp","ip":["127.0.0.1/32"],"port":target_port.to_string()},{"action":"block","network":"tcp,udp"}]}}]
        }),
        x,
    )
    .await;
    for (core, variant) in [
        ("concord", "baseline"),
        ("mihomo", "baseline"),
        ("mihomo", "mux"),
        ("sing-box-only", "baseline"),
        ("sing-box-only", "fragment"),
        ("sing-box-only", "mux"),
        ("sing-box", "baseline"),
        ("sing-box", "fragment"),
        ("sing-box", "mux"),
    ] {
        let name = format!("{core}-{variant}");
        let mut profile = crate::parser::parse_uri(&format!("vless://{id}@127.0.0.1:{a}?encryption=none&security=tls&sni=localhost&allowInsecure=1&type=tcp"), None).unwrap();
        // Xray's current version refuses insecure TLS. Its fragment fixture uses
        // locally generated REALITY; its mux fixture uses local Xray's native Mux.Cool.
        if core == "sing-box" {
            profile = crate::parser::parse_uri(&if variant=="fragment" {
                format!("vless://{id}@127.0.0.1:{c}?encryption=none&security=reality&sni=localhost&fp=firefox&pbk={public}&sid=0123456789&type=tcp")
            } else {
                format!("vless://{id}@127.0.0.1:{x}?encryption=none&type=tcp")
            },None).unwrap();
        }
        let trial = fixture_settings(core, &profile, variant, target_port);
        let before = serde_json::to_value(&trial).unwrap();
        let host = WindowsHost::isolated_probe_with_vk_profile(
            root.join(&name),
            root.join("unused-vk"),
            root.into(),
            root.join("concord-runtime"),
            assets.clone(),
            Log::default(),
        );
        host.connect(&profile, &trial)
            .await
            .unwrap_or_else(|e| panic!("{name}: {e}; {:?}", host.log.lock().unwrap().lines));
        assert_eq!(serde_json::to_value(&trial).unwrap(), before);
        {
            let session = host.session.lock().await;
            assert_eq!(
                session.children.len(),
                if core == "concord" {
                    0
                } else if core == "sing-box" {
                    2
                } else {
                    1
                }
            );
            assert!(session.privileged.is_none() && session.proxy.is_none());
            match core {
                "concord" => assert!(session.concord_process.is_some()),
                "mihomo" => {
                    let cfg = read_remote_cfg(&session, core);
                    let r = &cfg["proxies"][0];
                    assert_eq!(r["type"], "vless");
                    assert_eq!(r["smux"]["enabled"] == true, variant == "mux");
                    if variant == "mux" {
                        assert_eq!(r["smux"]["protocol"], "smux");
                        assert_eq!(r["smux"]["max-streams"], 5);
                    }
                }
                "sing-box-only" => {
                    let cfg = read_remote_cfg(&session, core);
                    let r = &cfg["outbounds"][0];
                    assert_eq!(r["type"], "vless");
                    assert_eq!(r["tls"]["record_fragment"] == true, variant == "fragment");
                    assert_eq!(r["multiplex"]["enabled"] == true, variant == "mux");
                    if variant == "mux" {
                        assert_eq!(r["multiplex"]["protocol"], "smux");
                        assert_eq!(r["multiplex"]["max_streams"], 5);
                    }
                }
                "sing-box" => {
                    let cfg = read_remote_cfg(&session, core);
                    let r = &cfg["outbounds"][0];
                    assert_eq!(r["protocol"], "vless");
                    assert_eq!(
                        r["streamSettings"]["finalmask"]["tcp"].is_array(),
                        variant == "fragment"
                    );
                    assert_eq!(r["mux"]["enabled"] == true, variant == "mux");
                    if variant == "mux" {
                        assert_eq!(r["mux"]["concurrency"], 5);
                    }
                    if variant == "fragment" {
                        assert_eq!(
                            r["streamSettings"]["finalmask"]["tcp"][0]["settings"]["length"],
                            "11-24"
                        );
                    }
                }
                _ => unreachable!(),
            }
        }
        eprintln!("fixture trial {name}");
        check_exchange(trial.mixed_port, &target)
            .await
            .unwrap_or_else(|e| {
                panic!(
                    "{name}: {e}; client={:?}; sing remote={:?}; xray remote={:?}",
                    host.log.lock().unwrap().lines,
                    remote_log.lock().unwrap().lines,
                    xray_log.lock().unwrap().lines
                )
            });
        eprintln!("fixture trial {name} passed HTTP");
        assert_eq!(host.disconnect().await.unwrap().status, "disconnected");
        assert!(std::net::TcpListener::bind(("127.0.0.1", trial.mixed_port)).is_ok());
    }

    // Exercise cancellation inside the real Host::probe path after it has sent
    // a request via the selected remote. The destination deliberately leaves
    // the TLS handshake unfinished; no public endpoint or OS trust change.
    for core in ["concord", "mihomo", "sing-box-only", "sing-box"] {
        let name = format!("cancel-{core}");
        let mut profile=crate::parser::parse_uri(&format!("vless://{id}@127.0.0.1:{a}?encryption=none&security=tls&sni=localhost&allowInsecure=1&type=tcp"),None).unwrap();
        if core == "sing-box" {
            profile = crate::parser::parse_uri(
                &format!("vless://{id}@127.0.0.1:{x}?encryption=none&type=tcp"),
                None,
            )
            .unwrap();
        }
        let trial = fixture_settings(
            core,
            &profile,
            if core == "mihomo" {
                "mux"
            } else if core == "sing-box-only" {
                "fragment"
            } else {
                "baseline"
            },
            target_port,
        );
        let before = serde_json::to_value(&trial).unwrap();
        let dir = root.join(&name);
        let cr = root.join("concord-runtime-cancel");
        let host = WindowsHost::isolated_probe_with_vk_profile(
            dir.clone(),
            root.join("unused-vk"),
            root.into(),
            cr.clone(),
            assets.clone(),
            Log::default(),
        );
        let mut future = Box::pin(host.probe(&profile, &trial));
        let peer=tokio::time::timeout(Duration::from_secs(8),async {
            tokio::select! {
                reply=&mut future=>panic!("{name} finished before the blocked target handshake: {:?}",reply.error),
                peer=target.accept()=>peer.unwrap().0
            }
        }).await.expect("probe used selected native core");
        // By now the proxy port was reserved and the runtime config written.
        let mut dirs = fs::read_dir(&dir).unwrap();
        let probe = dirs.next().unwrap().unwrap().path();
        assert!(dirs.next().is_none());
        let cfg = if core == "concord" {
            let home = fs::read_dir(&cr).unwrap().next().unwrap().unwrap().path();
            serde_json::from_slice::<Value>(&fs::read(home.join("profile.json")).unwrap()).unwrap()
        } else {
            let path = fs::read_dir(&probe)
                .unwrap()
                .filter_map(|e| e.ok())
                .map(|e| e.path())
                .find(|p| {
                    p.file_name()
                        .unwrap()
                        .to_string_lossy()
                        .starts_with(if core == "mihomo" {
                            "config.yaml"
                        } else {
                            "session-main-"
                        })
                })
                .unwrap();
            serde_json::from_slice::<Value>(&fs::read(path).unwrap()).unwrap()
        };
        let mixed = cfg["mixed-port"]
            .as_u64()
            .unwrap_or_else(|| cfg["inbounds"][0]["listen_port"].as_u64().unwrap())
            as u16;
        assert!(std::net::TcpListener::bind(("127.0.0.1", mixed)).is_err());
        drop(future);
        drop(peer);
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            let no_probe = !probe.exists();
            let no_concord = core != "concord" || fs::read_dir(&cr).unwrap().next().is_none();
            if no_probe && no_concord && std::net::TcpListener::bind(("127.0.0.1", mixed)).is_ok() {
                break;
            }
            assert!(
                Instant::now() < deadline,
                "cancelled trial cleanup {core}: probe={no_probe} concord={no_concord}"
            );
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        assert_eq!(serde_json::to_value(&trial).unwrap(), before);
        assert!(host.session.lock().await.children.is_empty());
    }
}

#[tokio::test]
#[ignore = "requires official pinned Concord (LUNARIS_TEST_CONCORD_EXE), prepared sing-box, and no existing VPN; isolated local loopback only"]
async fn concord_native_vless_reality_and_vision() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path();
    let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
    let home = root.join("optional-cores/concord/windows-x64-0.1.1.3");
    fs::create_dir_all(&home).unwrap();
    fs::copy(
        std::env::var_os("LUNARIS_TEST_CONCORD_EXE").unwrap(),
        home.join("concord.exe"),
    )
    .unwrap();

    let id = uuid::Uuid::new_v4().to_string();
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    let b = free_port(&[target_port]).unwrap();
    let a = free_port(&[target_port, b]).unwrap();
    let vision = free_port(&[target_port, b, a]).unwrap();
    let exe = assets.join("core/sing-box.exe");
    let cert_bundle = checked(
        &exe,
        &["generate", "tls-keypair", "localhost"],
        &Log::default(),
    )
    .await
    .unwrap();
    let (key, cert) =
        cert_bundle.split_at(cert_bundle.find("-----BEGIN CERTIFICATE-----").unwrap());
    let keys = checked(&exe, &["generate", "reality-keypair"], &Log::default())
        .await
        .unwrap();
    let mut keys = keys
        .lines()
        .map(|line| line.split_whitespace().last().unwrap());
    let private = keys.next().unwrap();
    let public = keys.next().unwrap();
    let (_remote,remote_log)=start_fixture(&assets,root,"sing-box.exe",json!({
        "inbounds":[{"type":"trojan","listen":"127.0.0.1","listen_port":b,"users":[{"password":"fixture-local"}],"tls":{"enabled":true,"key":key,"certificate":cert}},
            {"type":"vless","listen":"127.0.0.1","listen_port":a,"users":[{"uuid":id}],
                "tls":{"enabled":true,"server_name":"localhost","reality":{"enabled":true,
                "handshake":{"server":"127.0.0.1","server_port":b},"private_key":private,"short_id":["","0123456789abcdef"]}}},
            {"type":"vless","listen":"127.0.0.1","listen_port":vision,"users":[{"uuid":id,"flow":"xtls-rprx-vision"}],
                "tls":{"enabled":true,"server_name":"localhost","reality":{"enabled":true,
                "handshake":{"server":"127.0.0.1","server_port":b},"private_key":private,"short_id":["","0123456789abcdef"]}}}
        ],"outbounds":[{"type":"direct"}]
    }),a).await;
    for (port, flow, fp, pq, sid) in [
        (a, "", "chrome", "", "0123456789abcdef"),
        (a, "", "firefox", "", "0123456789abcdef"),
        (
            a,
            "",
            "chrome",
            "&support-x25519mlkem768=true",
            "0123456789abcdef",
        ),
        (a, "", "chrome", "&support-x25519mlkem768=false", ""),
        (
            vision,
            "&flow=xtls-rprx-vision",
            "chrome",
            "",
            "0123456789abcdef",
        ),
        (
            vision,
            "&flow=xtls-rprx-vision",
            "firefox",
            "&support-x25519mlkem768=true",
            "0123456789abcdef",
        ),
    ] {
        let label = format!("reality-{port}-{fp}-{pq}-{flow}-{sid}");
        let alpn = if fp == "firefox" && flow.is_empty() {
            "&alpn=h2%2Chttp%2F1.1&spx=%2F"
        } else {
            "&spx=&pqv="
        };
        let mut p=crate::parser::parse_uri(&format!("vless://{id}@127.0.0.1:{port}?security=reality&sni=localhost&fp={fp}&pbk={public}&sid={sid}&encryption=none&type=tcp{flow}{pq}{alpn}"),None).unwrap();
        p.name = "fixture".into();
        let s = fixture_settings("concord", &p, "baseline", target_port);
        let host = WindowsHost::isolated_probe_with_vk_profile(
            root.join(&label),
            root.join("unused-vk"),
            root.into(),
            root.join("concord-runtime"),
            assets.clone(),
            Log::default(),
        );
        let cfg = crate::config::concord(&p, &s, "fixture", None).unwrap();
        assert_eq!(cfg["proxies"][0]["reality-opts"]["public-key"], public);
        assert_eq!(cfg["proxies"][0]["reality-opts"]["short-id"], sid);
        assert_eq!(cfg["proxies"][0]["client-fingerprint"], fp);
        assert_eq!(cfg["proxies"][0]["servername"], "localhost");
        assert_eq!(
            cfg["proxies"][0]["reality-opts"]["support-x25519mlkem768"],
            !pq.ends_with("false")
        );
        if alpn.starts_with("&alpn") {
            assert_eq!(cfg["proxies"][0]["alpn"], json!(["h2", "http/1.1"]));
        }
        eprintln!("testing {label}");
        host.connect(&p, &s)
            .await
            .unwrap_or_else(|e| panic!("{label}: {e}; {:?}", host.log.lock().unwrap().lines));
        assert!(host.session.lock().await.concord_process.is_some());
        check_exchange(s.mixed_port, &target)
            .await
            .unwrap_or_else(|e| {
                panic!("{label} {e}; remote={:?}", remote_log.lock().unwrap().lines)
            });
        host.disconnect().await.unwrap();
    }
}

#[tokio::test]
#[ignore = "requires prepared Xray and official pinned Concord (LUNARIS_TEST_CONCORD_EXE); isolated local test keys and servers only"]
async fn concord_native_vless_reality_encryption_and_inner_https() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path();
    let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
    let home = root.join("optional-cores/concord/windows-x64-0.1.1.3");
    fs::create_dir_all(&home).unwrap();
    fs::copy(
        std::env::var_os("LUNARIS_TEST_CONCORD_EXE").unwrap(),
        home.join("concord.exe"),
    )
    .unwrap();

    let id = uuid::Uuid::new_v4().to_string();
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target_port = target.local_addr().unwrap().port();
    let https = free_port(&[target_port]).unwrap();
    let b = free_port(&[target_port, https]).unwrap();
    let a = free_port(&[target_port, https, b]).unwrap();
    let vision = free_port(&[target_port, https, b, a]).unwrap();
    let baseline = free_port(&[target_port, https, b, a, vision]).unwrap();
    let exe = assets.join("core/sing-box.exe");
    let cert_bundle = checked(
        &exe,
        &["generate", "tls-keypair", "localhost"],
        &Log::default(),
    )
    .await
    .unwrap();
    let (key, cert) =
        cert_bundle.split_at(cert_bundle.find("-----BEGIN CERTIFICATE-----").unwrap());
    let inner_cert_bundle = checked(
        &exe,
        &["generate", "tls-keypair", "127.0.0.1"],
        &Log::default(),
    )
    .await
    .unwrap();
    let (inner_key, inner_cert) = inner_cert_bundle.split_at(
        inner_cert_bundle
            .find("-----BEGIN CERTIFICATE-----")
            .unwrap(),
    );
    let keys = checked(&exe, &["generate", "reality-keypair"], &Log::default())
        .await
        .unwrap();
    let mut keys = keys
        .lines()
        .map(|line| line.split_whitespace().last().unwrap());
    let private = keys.next().unwrap();
    let public = keys.next().unwrap();
    let enc = checked(assets.join("core/xray.exe"), &["vlessenc"], &Log::default())
        .await
        .unwrap();
    // Generated public/secret values never leave this disposable test.
    let values = |field: &str| {
        enc.lines()
            .filter_map(|line| {
                if line.contains(&format!("\"{field}\"")) {
                    Some(
                        line.split_once(':')
                            .unwrap()
                            .1
                            .trim()
                            .trim_end_matches(',')
                            .trim_matches('"')
                            .to_owned(),
                    )
                } else {
                    None
                }
            })
            .collect::<Vec<_>>()
    };
    let decrypt = values("decryption");
    let encrypt = values("encryption");
    assert_eq!((decrypt.len(), encrypt.len()), (2, 2));
    assert!(encrypt[0].starts_with("mlkem768x25519plus."));
    assert!(encrypt[1].starts_with("mlkem768x25519plus."));

    let tls_inbound = |port, decryption: &str, flow: &str| {
        let mut user = json!({"id":id});
        if !flow.is_empty() {
            user["flow"] = json!(flow);
        }
        json!({
            "protocol":"vless","listen":"127.0.0.1","port":port,
            "settings":{"clients":[user],"decryption":decryption},
            "streamSettings":{"network":"raw","security":"reality","realitySettings":{
                "show":false,"target":format!("127.0.0.1:{b}"),"serverNames":["localhost"],
                "privateKey":private,"shortIds":["0123456789abcdef","5a"]}}
        })
    };
    let (_remote,remote_log)=start_fixture(&assets,root,"xray.exe",json!({
        "log":{"loglevel":"debug"},
        "inbounds":[{"protocol":"trojan","listen":"127.0.0.1","port":b,
            "settings":{"clients":[{"password":"fixture-local"}]},
            "streamSettings":{"network":"raw","security":"tls","tlsSettings":{"certificates":[{"key":key.lines().collect::<Vec<_>>(),"certificate":cert.lines().collect::<Vec<_>>()}]}}},
            {"protocol":"dokodemo-door","listen":"127.0.0.1","port":https,
                "settings":{"address":"127.0.0.1","port":target_port,"network":"tcp"},
                "streamSettings":{"network":"raw","security":"tls","tlsSettings":{"certificates":[{"key":inner_key.lines().collect::<Vec<_>>(),"certificate":inner_cert.lines().collect::<Vec<_>>()}]}}},
            tls_inbound(baseline,"none","xtls-rprx-vision"),
            tls_inbound(a,&decrypt[0],""),
            tls_inbound(vision,&decrypt[1],"xtls-rprx-vision")
        ],
        "outbounds":[{"protocol":"freedom","settings":{"firewall":[
            {"action":"allow","network":"tcp","ip":["127.0.0.1/32"],"port":format!("{target_port},{https}")},
            {"action":"block","network":"tcp,udp"}]}}]
    }),a).await;

    for core in ["sing-box-only", "sing-box"] {
        let p=crate::parser::parse_uri(&format!("vless://{id}@127.0.0.1:{baseline}?security=reality&sni=localhost&fp=chrome&pbk={public}&sid=0123456789abcdef&encryption=none&type=tcp&flow=xtls-rprx-vision"),None).unwrap();
        let s = fixture_settings(core, &p, "baseline", target_port);
        let host = WindowsHost::isolated_probe_with_vk_profile(
            root.join(format!("control-{core}")),
            root.join("unused-vk"),
            root.into(),
            root.join("concord-runtime"),
            assets.clone(),
            Log::default(),
        );
        host.connect(&p, &s).await.unwrap();
        check_exchange(s.mixed_port, &target)
            .await
            .unwrap_or_else(|e| {
                panic!(
                    "control/{core}: {e}; client={:?}; remote={:?}",
                    host.log.lock().unwrap().lines,
                    remote_log.lock().unwrap().lines
                )
            });
        host.disconnect().await.unwrap();
    }
    for (port, i, flow) in [
        (baseline, 2, "&flow=xtls-rprx-vision"),
        (a, 0, ""),
        (vision, 1, "&flow=xtls-rprx-vision"),
    ] {
        let label = format!("reality-encryption-{i}");
        let enc = encrypt.get(i).map_or("none", String::as_str);
        // Exact parameter shape of a common exported profile; no real URI,
        // credential, address, path or private account data is used.
        let (fingerprint, sid, custom_path) = if i == 0 {
            assert!(enc.starts_with("mlkem768x25519plus.native.0rtt."));
            assert_eq!(enc.split('.').next_back().unwrap().len(), 43);
            ("firefox", "5a", "%2Fsynthetic%2Ffallback")
        } else {
            ("chrome", "0123456789abcdef", "")
        };
        let hybrid = if i < 2 { "&support-x25519mlkem768=true" } else { "" };
        let url=format!("vless://{id}@127.0.0.1:{port}?security=reality&sni=localhost&fp={fingerprint}&pbk={public}&sid={sid}&encryption={enc}&type=tcp{flow}&pqv=&spx={custom_path}{hybrid}");
        let p = crate::parser::parse_uri(&url, None).unwrap();
        let s = fixture_settings("concord", &p, "baseline", target_port);
        let host = WindowsHost::isolated_probe_with_vk_profile(
            root.join(&label),
            root.join("unused-vk"),
            root.into(),
            root.join("concord-runtime"),
            assets.clone(),
            Log::default(),
        );
        let cfg = crate::config::concord(&p, &s, "fixture", None).unwrap();
        assert_eq!(
            cfg["proxies"][0]["encryption"].as_str().unwrap_or("none"),
            enc
        );
        assert_eq!(cfg["proxies"][0]["reality-opts"]["public-key"], public);
        assert_eq!(
            cfg["proxies"][0]["reality-opts"]["support-x25519mlkem768"],
            true
        );
        assert_eq!(p.options.get("support-x25519mlkem768").is_some(), i < 2);
        assert_eq!(cfg["proxies"][0]["client-fingerprint"], fingerprint);
        assert_eq!(cfg["proxies"][0]["reality-opts"]["short-id"], sid);
        assert_eq!(cfg["proxies"][0]["servername"], "localhost");
        assert_eq!(cfg["proxies"][0]["skip-cert-verify"], false);
        assert_eq!(p.concord_spiderx_hint(), i == 0);
        if i == 0 {
            assert!(p.outbound.get("flow").is_none());
            assert_eq!(p.options["spx"], "/synthetic/fallback");
            let x = config::xray(&p,6100,"test",&s,None).unwrap();
            assert_eq!(x["outbounds"][0]["streamSettings"]["realitySettings"]["spiderX"], "/synthetic/fallback");
        }
        host.connect(&p, &s)
            .await
            .unwrap_or_else(|e| panic!("{label}: {e}"));
        check_exchange(s.mixed_port, &target)
            .await
            .unwrap_or_else(|e| {
                panic!("{label} HTTP: {e}; {:?}", remote_log.lock().unwrap().lines)
            });
        // Real nested TLS: trust just this one generated localhost test certificate
        // inside the reqwest fixture. Do not change the OS or disable verification.
        tokio::time::timeout(Duration::from_secs(8), async {
            let client = async {
                let client = reqwest::Client::builder()
                    .no_proxy()
                    .add_root_certificate(
                        reqwest::Certificate::from_pem(inner_cert.as_bytes()).unwrap(),
                    )
                    .proxy(
                        reqwest::Proxy::http(format!("http://127.0.0.1:{}", s.mixed_port)).unwrap(),
                    )
                    .timeout(Duration::from_secs(7))
                    .build()
                    .unwrap();
                let reply = client
                    .get(format!("https://127.0.0.1:{https}/fixture-inner-https"))
                    .send()
                    .await
                    .unwrap();
                assert_eq!(reply.text().await.unwrap(), "secure");
            };
            let peer = async {
                let (mut stream, _) = target.accept().await.unwrap();
                let mut header = Vec::new();
                while !header.ends_with(b"\r\n\r\n") {
                    assert!(header.len() < 16384);
                    header.push(stream.read_u8().await.unwrap());
                }
                assert!(header.starts_with(b"GET /fixture-inner-https HTTP/1."));
                stream
                    .write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nsecure",
                    )
                    .await
                    .unwrap();
            };
            tokio::join!(client, peer);
        })
        .await
        .unwrap_or_else(|_| {
            panic!(
                "{label} HTTPS timed out; {:?}",
                remote_log.lock().unwrap().lines
            )
        });
        host.disconnect().await.unwrap();
        if i == 0 {
            // Authentication negative control: no HTTP reaches the inner
            // listener with a non-matching short ID, even with custom spx.
            let bad = crate::parser::parse_uri(&url.replace("&sid=5a&","&sid=5b&"), None).unwrap();
            assert!(bad.concord_spiderx_hint());
            host.connect(&bad, &s).await.unwrap();
            assert!(check_exchange(s.mixed_port, &target).await.is_err());
            host.disconnect().await.unwrap();
        }
    }

    if crate::XRAY == "26.12.22" {
        let p=crate::parser::parse_uri(&format!("vless://{id}@127.0.0.1:{baseline}?security=reality&sni=localhost&fp=chrome&pbk={public}&sid=0123456789abcdef&encryption=none&type=tcp&flow=xtls-rprx-vision&support-x25519mlkem768=false"),None).unwrap();
        let s = fixture_settings("concord", &p, "baseline", target_port);
        assert_eq!(
            config::concord(&p, &s, "fixture", None).unwrap()["proxies"][0]["reality-opts"]
                ["support-x25519mlkem768"],
            false
        );
        let host = WindowsHost::isolated_probe_with_vk_profile(
            root.join("explicit-false"),
            root.join("unused-vk"),
            root.into(),
            root.join("concord-runtime"),
            assets.clone(),
            Log::default(),
        );
        host.connect(&p, &s).await.unwrap();
        // The user-specified legacy offer is respected, even though this
        // exact modern test server declines it. Never route direct instead.
        assert!(check_exchange(s.mixed_port, &target).await.is_err());
        host.disconnect().await.unwrap();
    }
}

#[test]
fn concord_reality_import_preserves_required_security_or_rejects() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
    let pbk = URL_SAFE_NO_PAD.encode([7u8; 32]);
    let url = format!("vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=reality&sni=localhost&fp=chrome&pbk={pbk}&sid=0000&encryption=none&type=tcp");
    let settings = Settings {
        core: "concord".into(),
        ..Default::default()
    };
    let p = crate::parser::parse_uri(&format!("{url}&spx=&pqv="), None).unwrap();
    let cfg = config::concord(&p, &settings, "fixture", None).unwrap();
    let actual = &cfg["proxies"][0];
    assert_eq!(actual["tls"], true);
    assert_eq!(actual["skip-cert-verify"], false);
    assert_eq!(actual["reality-opts"]["public-key"], pbk);
    assert_eq!(actual["reality-opts"]["short-id"], "0000");
    assert_eq!(actual["client-fingerprint"], "chrome");
    assert_eq!(actual["servername"], "localhost");
    assert_eq!(actual["reality-opts"]["support-x25519mlkem768"], true);
    assert!(p.options.get("support-x25519mlkem768").is_none());
    let off =
        crate::parser::parse_uri(&format!("{url}&support-x25519mlkem768=false"), None).unwrap();
    assert_eq!(
        config::concord(&off, &settings, "fixture", None).unwrap()["proxies"][0]["reality-opts"]
            ["support-x25519mlkem768"],
        false
    );
    let safari = crate::parser::parse_uri(&url.replace("fp=chrome", "fp=safari"), None).unwrap();
    let safari_cfg = config::concord(&safari, &settings, "fixture", None).unwrap();
    assert_eq!(safari_cfg["proxies"][0]["client-fingerprint"], "safari");
    assert!(safari_cfg["proxies"][0]["reality-opts"]
        .get("support-x25519mlkem768")
        .is_none());
    let mut old = p.clone();
    old.options["spx"] = json!("");
    old.options["pqv"] = json!("");
    assert!(config::concord(&old, &settings, "fixture", None).is_ok());
    let refused = crate::parser::parse_uri(
        &format!("{url}&pqv={}", URL_SAFE_NO_PAD.encode([9u8; 1952])),
        None,
    )
    .unwrap();
    assert!(config::concord(&refused, &settings, "fixture", None)
        .unwrap_err()
        .contains("ML-DSA-65"));
    for kind in ["ws", "httpupgrade"] {
        let p = crate::parser::parse_uri(
            &url.replace("type=tcp", &format!("type={kind}&path=%2F")),
            None,
        )
        .unwrap();
        assert!(config::concord(&p, &settings, "fixture", None)
            .unwrap_err()
            .contains("REALITY поверх WebSocket"));
    }
    let p = crate::parser::parse_uri(&format!("{url}&spx=%2Ffixture"), None).unwrap();
    assert!(p.concord_spiderx_hint());
    assert_eq!(config::concord(&p, &settings, "fixture", None).unwrap()["proxies"][0], *actual);
    assert_eq!(p.options["spx"], "/fixture");
    let mut invalid = p.clone();
    for value in [Value::Bool(true), json!("not-a-path"), json!("/a\r\n")] {
        invalid.options["spx"] = value;
        assert!(!invalid.concord_spiderx_hint());
        assert!(config::concord(&invalid, &settings, "fixture", None).is_err());
    }
}
