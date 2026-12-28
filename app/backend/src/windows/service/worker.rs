use super::*;
use std::process::Stdio;
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    sync::Notify,
};

static STOP: Notify = Notify::const_new();

pub(super) fn dispatch() -> io::Result<()> {
    let mut name = wide(NAME);
    let table = [
        SERVICE_TABLE_ENTRYW {
            lpServiceName: name.as_mut_ptr(),
            lpServiceProc: Some(service_main),
        },
        SERVICE_TABLE_ENTRYW {
            lpServiceName: null_mut(),
            lpServiceProc: None,
        },
    ];
    check(unsafe { StartServiceCtrlDispatcherW(table.as_ptr()) })
}

unsafe extern "system" fn control(
    code: u32,
    _: u32,
    _: *mut std::ffi::c_void,
    _: *mut std::ffi::c_void,
) -> u32 {
    match code {
        SERVICE_CONTROL_STOP | SERVICE_CONTROL_SHUTDOWN => STOP.notify_one(),
        SERVICE_CONTROL_INTERROGATE => (),
        _ => return ERROR_CALL_NOT_IMPLEMENTED,
    }
    NO_ERROR
}

unsafe extern "system" fn service_main(_: u32, _: *mut *mut u16) {
    let handle = RegisterServiceCtrlHandlerExW(wide(NAME).as_ptr(), Some(control), null());
    if handle.is_null() {
        return;
    }
    let report = |state, code| {
        let status = SERVICE_STATUS {
            dwServiceType: SERVICE_WIN32_OWN_PROCESS,
            dwCurrentState: state,
            dwControlsAccepted: if state == SERVICE_RUNNING {
                SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN
            } else {
                0
            },
            dwWin32ExitCode: code,
            dwWaitHint: if state == SERVICE_START_PENDING {
                10000
            } else {
                0
            },
            ..zeroed()
        };
        check(SetServiceStatus(handle, &status))
    };
    let run = || -> io::Result<()> {
        report(SERVICE_START_PENDING, 0)?;
        let sid = std::env::args().nth(2).ok_or(io::ErrorKind::InvalidInput)?;
        let assets = setup::root()?;
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        runtime.block_on(async {
            let mut pipe = create_pipe(PIPE, &sid, true)?;
            report(SERVICE_RUNNING, 0)?;
            loop {
                tokio::select! {
                    _ = STOP.notified() => break,
                    result = pipe.connect() => result?,
                }
                tokio::select! {
                    _ = STOP.notified() => break,
                    _ = session(&mut pipe, &assets) => (),
                }
                // Tokio may retain EOF/readiness from the previous peer after
                // DisconnectNamedPipe. Hand off to a fresh instance without
                // ever releasing ownership of the pipe name.
                let next = create_pipe(PIPE, &sid, false)?;
                let _ = pipe.disconnect();
                pipe = next;
            }
            Ok(())
        })
    };
    let code = run()
        .err()
        .map_or(0, |e| e.raw_os_error().unwrap_or(1) as u32);
    let _ = report(SERVICE_STOPPED, code);
}

fn create_pipe(name: &str, sid: &str, first: bool) -> io::Result<NamedPipeServer> {
    setup::validate_sid(sid)?;
    let acl = Descriptor::new(&format!("D:P(A;;GA;;;SY)(A;;0x12008b;;;{sid})"))?;
    let mut attrs = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as _,
        lpSecurityDescriptor: acl.0,
        bInheritHandle: 0,
    };
    unsafe {
        ServerOptions::new()
            .first_pipe_instance(first)
            .reject_remote_clients(true)
            .create_with_security_attributes_raw(name, &mut attrs as *mut _ as _)
    }
}

async fn session(pipe: &mut NamedPipeServer, assets: &Path) -> io::Result<()> {
    let request = timeout(Duration::from_secs(5), async {
        let n = pipe.read_u32().await? as usize;
        if n > LIMIT {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let mut bytes = vec![0; n];
        pipe.read_exact(&mut bytes).await?;
        Ok::<Request, io::Error>(serde_json::from_slice(&bytes)?)
    })
    .await??;
    let result = tokio::select! {
        _ = pipe.read_u8() => return Ok(()),
        result = timeout(Duration::from_secs(16), launch(assets, request)) =>
            result.unwrap_or_else(|_| Err("Истекло время запуска службы TUN.".into())),
    };
    let (child, job) = match result {
        Ok(pair) => pair,
        Err(message) => {
            pipe.write_u16(message.len() as u16).await?;
            pipe.write_all(message.as_bytes()).await?;
            // DisconnectNamedPipe discards unread bytes. Wait for the client to close.
            let _ = timeout(Duration::from_secs(2), pipe.read_u8()).await;
            return Ok(());
        }
    };
    supervise(pipe, child, job).await
}

async fn supervise(pipe: &mut NamedPipeServer, mut child: Child, _job: Job) -> io::Result<()> {
    pipe.write_u16(0).await?;
    tokio::select! {
        _ = child.wait() => (),
        _ = pipe.read_u8() => { let _ = child.kill().await; }
    }
    let _ = pipe.write_u8(0).await;
    Ok(())
}

async fn launch(assets: &Path, request: Request) -> Result<(Child, Job)> {
    let (process, config) = match request {
        Request::Zapret { strategy } => {
            let bundle = zapret::Bundle::load(assets).ok_or("Повреждён комплект zapret 2.")?;
            let profile = bundle
                .profiles()
                .into_iter()
                .find(|p| p.name == strategy)
                .ok_or("Неизвестная стратегия zapret 2.")?;
            let mut cmd = command(bundle.bin.join("winws2.exe"));
            cmd.current_dir(&bundle.bin).args(bundle.args(&profile)?);
            (cmd, None)
        }
        Request::Tunnel { .. } => {
            let cfg = request.config()?;
            let mut cmd = command(assets.join("core/sing-box.exe"));
            cmd.current_dir(assets.join("core"))
                .args(["run", "-c", "stdin"]);
            (cmd, Some(cfg))
        }
    };
    spawn_worker(process, config).await
}

async fn spawn_worker(
    mut process: tokio::process::Command,
    config: Option<Value>,
) -> Result<(Child, Job)> {
    let job = Job::new()?;
    process
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    if config.is_some() {
        process
            .stdin(Stdio::piped())
            .stderr(Stdio::piped())
            .stdout(Stdio::piped());
    }
    let mut child = process
        .spawn()
        .map_err(|e| format!("Не удалось запустить ядро службы. {e}"))?;
    job.assign(child.id().ok_or("Ядро службы завершилось.")?)?;
    if let Some(cfg) = config {
        let (ready, mut rx) = tokio::sync::mpsc::channel(1);
        drain(child.stdout.take().unwrap(), ready.clone());
        drain(child.stderr.take().unwrap(), ready);
        {
            let mut input = child.stdin.take().unwrap();
            input
                .write_all(cfg.to_string().as_bytes())
                .await
                .map_err(|_| "Ошибка передачи настроек TUN.")?;
        }
        if rx.recv().await.is_none() {
            return Err(
                "Не удалось создать адаптер TUN. Проверьте, не занят ли он другим VPN.".into(),
            );
        }
    } else {
        sleep(Duration::from_millis(650)).await;
    }
    if !matches!(child.try_wait(), Ok(None)) {
        return Err("Ядро службы завершилось при запуске. Проверьте доступность драйвера.".into());
    }
    Ok((child, job))
}

fn drain(
    stream: impl tokio::io::AsyncRead + Send + Unpin + 'static,
    ready: tokio::sync::mpsc::Sender<()>,
) {
    tokio::spawn(async move {
        let mut lines = BufReader::new(stream).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            if line.contains("sing-box started") {
                let _ = ready.try_send(());
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::UdpSocket;

    fn tunnel() -> Request {
        Request::Tunnel {
            port: 2080,
            ipv6: true,
            dns_kind: "https".into(),
            dns_server: "1.1.1.1".into(),
            dns_tls_name: "cloudflare-dns.com".into(),
            cloudflare_dns: true,
            processes: vec![r"C:\Users\Тест\sing-box.exe".into()],
            excluded_apps: Vec::new(),
            qwdtt: false,
        }
    }

    #[test]
    fn tunnel_requires_explicit_cloudflare_permission() {
        let mut wire = serde_json::to_value(tunnel()).unwrap();
        assert_eq!(wire["Tunnel"]["cloudflare_dns"], true);
        wire["Tunnel"].as_object_mut().unwrap().remove("cloudflare_dns");
        let denied: Request = serde_json::from_value(wire.clone()).unwrap();
        assert!(denied.config().unwrap_err().contains("Cloudflare DNS"));
        wire["Tunnel"]["dns_server"] = json!("8.8.8.8");
        wire["Tunnel"]["dns_tls_name"] = json!("dns.google");
        let legacy: Request = serde_json::from_value(wire.clone()).unwrap();
        assert!(legacy.config().is_ok());
        assert_eq!(serde_json::to_value(legacy).unwrap(), wire);
    }

    #[test]
    fn service_never_accepts_raw_commands_or_configurations() {
        for input in [
            json!({"Zapret":{"strategy":"ALT","args":["--lua-init=bad"]}}),
            json!({"Run":{"exe":"cmd.exe"}}),
            json!({"Tunnel":{"config":{}}}),
        ] {
            assert!(serde_json::from_value::<Request>(input).is_err());
        }
        let mut req = tunnel();
        if let Request::Tunnel { port, .. } = &mut req {
            *port = 80;
        }
        assert!(req.config().is_err());
    }

    #[test]
    fn exact_app_exclusions_are_optional_and_do_not_weaken_dns_or_default_route() {
        let mut req = tunnel();
        let old_wire = serde_json::to_value(&req).unwrap();
        assert!(old_wire["Tunnel"].get("excluded_apps").is_none());
        let restored: Request = serde_json::from_value(old_wire).unwrap();
        assert_eq!(restored.config().unwrap()["route"]["rules"].as_array().unwrap().len(), 2);

        if let Request::Tunnel { excluded_apps, .. } = &mut req {
            *excluded_apps = vec![r"C:\Games (x64)\Player+1.exe".into(), "c:/games (X64)/PLAYER+1.EXE".into()];
        }
        let cfg = req.config().unwrap();
        let rules = cfg["route"]["rules"].as_array().unwrap();
        assert_eq!(rules.len(), 3);
        assert!(rules[0].get("process_path").is_some()); // only trusted core isolation
        assert_eq!(rules[1], json!({"port":53,"action":"hijack-dns"}));
        assert_eq!(rules[2], json!({"process_path_regex":[r"(?i)^C:\\Games \(x64\)\\Player\+1\.exe$"],"action":"route","outbound":"direct"}));
        assert_eq!(cfg["route"]["final"], "proxy");
        assert_eq!(cfg["outbounds"][0]["server"], "127.0.0.1");
        if let Request::Tunnel { excluded_apps, .. } = &mut req {
            *excluded_apps = vec![r"C:\Games\*.exe".into()];
        }
        assert!(req.config().is_err()); // IPC revalidates the UI-supplied paths
    }

    #[tokio::test]
    async fn adapter_config_is_loopback_only_and_accepted_by_bundled_core() {
        let mut req = tunnel();
        if let Request::Tunnel { excluded_apps, .. } = &mut req {
            *excluded_apps = vec![r"C:\Программы (x86)\Player+1.exe".into()];
        }
        let cfg = req.config().unwrap();
        assert_eq!(cfg["inbounds"].as_array().unwrap().len(), 1);
        assert_eq!(cfg["inbounds"][0]["type"], "tun");
        assert_eq!(cfg["inbounds"][0]["stack"], "gvisor");
        assert_eq!(
            cfg["inbounds"][0]["udp_mapping"],
            "address_and_port_dependent"
        );
        assert_eq!(cfg["route"]["rules"][0]["outbound"], "direct");
        assert_eq!(
            cfg["route"]["rules"][1],
            json!({"port":53,"action":"hijack-dns"})
        );
        assert_eq!(cfg["route"]["final"], "proxy");
        assert_eq!(cfg["dns"]["servers"][1]["detour"], "proxy");
        assert_eq!(cfg["outbounds"][0]["server"], "127.0.0.1");
        assert_eq!(cfg["outbounds"][0]["server_port"], 2080);
        assert!(cfg.get("experimental").is_none());
        let exe = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets/core/sing-box.exe");
        if !exe.exists() {
            return;
        }
        let mut child = command(exe)
            .args(["check", "-c", "stdin"])
            .stdin(Stdio::piped())
            .spawn()
            .unwrap();
        child
            .stdin
            .take()
            .unwrap()
            .write_all(cfg.to_string().as_bytes())
            .await
            .unwrap();
        assert!(child.wait().await.unwrap().success());
    }

    async fn start_test_core(exe: &Path, config: Value) -> (Child, Job) {
        let mut cmd = command(exe);
        cmd.args(["run", "-c", "stdin"]);
        timeout(Duration::from_secs(8), spawn_worker(cmd, Some(config)))
            .await
            .unwrap()
            .unwrap()
    }

    async fn generate(exe: &Path, args: &[&str]) -> String {
        let output = command(exe)
            .arg("generate")
            .args(args)
            .output()
            .await
            .unwrap();
        assert!(output.status.success());
        String::from_utf8(output.stdout).unwrap()
    }

    // Exercise the service route rules and SOCKS hop on loopback without
    // installing an adapter or changing system routes.
    fn loopback_adapter(socks: u16, input: u16, destination: u16) -> Value {
        let mut req = tunnel();
        if let Request::Tunnel { port, .. } = &mut req {
            *port = socks;
        }
        let mut adapter = req.config().unwrap();
        adapter["route"]["auto_detect_interface"] = json!(false);
        adapter["inbounds"] = json!([{
            "type":"direct", "listen":"127.0.0.1", "listen_port":input,
            "override_address":"127.0.0.1", "override_port":destination
        }]);
        adapter
    }

    async fn exchange_voice_packets(input: u16, echo: &UdpSocket) {
        let mut buffer = [0u8; 1500];
        for id in 1..=12 {
            let client = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            client.connect(("127.0.0.1", input)).await.unwrap();
            let mut discovery = [0u8; 74];
            discovery[..4].copy_from_slice(&[0, 1, 0, 70]);
            discovery[7] = id;
            let mut peer = None;
            for packet in [&discovery[..], &[0x80; 160], &[0x80; 1200]] {
                timeout(Duration::from_secs(2), async {
                    client.send(packet).await.unwrap();
                    let (len, remote) = echo.recv_from(&mut buffer).await.unwrap();
                    assert_eq!(&buffer[..len], packet);
                    assert_eq!(*peer.get_or_insert(remote), remote);
                    echo.send_to(packet, remote).await.unwrap();
                    let len = client.recv(&mut buffer).await.unwrap();
                    assert_eq!(&buffer[..len], packet);
                })
                .await
                .expect("lost UDP discovery or media packet");
            }
        }
    }

    #[tokio::test]
    async fn repeated_udp_discovery_through_both_local_cores() {
        use crate::windows::{free_port, uplink};

        let exe = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets/core/sing-box.exe");
        if !exe.exists() {
            return;
        }
        let echo = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socks = free_port(&[2081]).unwrap();
        let input = free_port(&[socks]).unwrap();
        let adapter = loopback_adapter(socks, input, echo.local_addr().unwrap().port());
        let pem = generate(&exe, &["tls-keypair", "localhost"]).await;
        let (key, cert) = pem.split_at(pem.find("-----BEGIN CERTIFICATE-----").unwrap());
        let password = uuid::Uuid::new_v4().to_string();
        let server = free_port(&[socks, input]).unwrap();
        let (_server, _server_job) = start_test_core(
            &exe,
            json!({
                "inbounds":[{
                    "type":"hysteria2","listen":"127.0.0.1","listen_port":server,
                    "users":[{"password":password}],
                    "tls":{"enabled":true,"key":key,"certificate":cert}
                }],
                "outbounds":[{"type":"direct"}]
            }),
        )
        .await;
        let profile = Profile {
            name: String::new(),
            source_id: None,
            options: json!({}),
            outbound: json!({
                "type":"hysteria2","server":"127.0.0.1","server_port":server,
                "password":password,
                "tls":{"enabled":true,"server_name":"localhost","certificate":cert}
            }),
        };
        let settings = Settings {
            mixed_port: socks,
            ..Default::default()
        };
        let mut core = config::sing_box(&profile, &settings, "", false, None, None).unwrap();
        let interface = uplink::interface_for(echo.local_addr().unwrap().ip()).unwrap();
        uplink::bind_remote(&mut core, &interface);
        assert_eq!(core["outbounds"][0]["bind_interface"], interface);
        core.as_object_mut().unwrap().remove("experimental");
        let (_core, _core_job) = start_test_core(&exe, core).await;
        let (_adapter, _adapter_job) = start_test_core(&exe, adapter).await;
        exchange_voice_packets(input, &echo).await;
    }

    #[tokio::test]
    #[ignore = "requires bundled Windows cores"]
    async fn vless_reality_udp_and_tcp_through_windows_adapter() {
        use crate::engine::Host;
        use crate::windows::{free_port, WindowsHost};
        use tokio::net::{TcpListener, TcpStream};

        let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
        let exe = assets.join("core/sing-box.exe");
        let keys = generate(&exe, &["reality-keypair"]).await;
        let mut keys = keys
            .lines()
            .map(|line| line.split_whitespace().last().unwrap());
        let private = keys.next().unwrap();
        let public = keys.next().unwrap();
        let pem = generate(&exe, &["tls-keypair", "localhost"]).await;
        let (key, cert) = pem.split_at(pem.find("-----BEGIN CERTIFICATE-----").unwrap());
        let id = uuid::Uuid::new_v4();
        let cover = free_port(&[]).unwrap();
        let server = free_port(&[cover]).unwrap();
        let profile = crate::parser::parse_uri(&format!(
            "vless://{id}@127.0.0.1:{server}?encryption=none&fp=firefox&pbk={public}&security=reality&sid=0123456789&sni=localhost&spx=%2Ftest&support-x25519mlkem768=true&type=tcp"
        ), None).unwrap();
        // The local Trojan TLS listener supplies the REALITY handshake target.
        let (_server, _job) = start_test_core(&exe, json!({
            "inbounds":[
                {"type":"trojan","listen":"127.0.0.1","listen_port":cover,
                 "users":[{"password":"test"}],"tls":{"enabled":true,"key":key,"certificate":cert}},
                {"type":"vless","listen":"127.0.0.1","listen_port":server,"users":[{"uuid":id.to_string()}],
                 "tls":{"enabled":true,"server_name":"localhost","reality":{"enabled":true,
                   "handshake":{"server":"127.0.0.1","server_port":cover},
                   "private_key":private,"short_id":["0123456789"]}}}
            ],"outbounds":[{"type":"direct"}]
        })).await;
        let echo_port = free_port(&[cover, server]).unwrap();
        let echo = UdpSocket::bind(("127.0.0.1", echo_port)).await.unwrap();
        let tcp = TcpListener::bind(echo.local_addr().unwrap()).await.unwrap();
        let directory = tempfile::tempdir().unwrap();
        for core in ["mihomo", "sing-box", "sing-box-only"] {
            let log = crate::engine::Log::default();
            let host = WindowsHost::isolated_probe(
                directory.path().join(core),
                assets.clone(),
                log.clone(),
            );
            let port = free_port(&[]).unwrap();
            let settings = Settings {
                core: core.into(),
                mixed_port: port,
                api_port: free_port(&[port]).unwrap(),
                ..Default::default()
            };
            host.connect(&profile, &settings).await.unwrap();
            let input = free_port(&[port, settings.api_port]).unwrap();
            let adapter = loopback_adapter(port, input, echo.local_addr().unwrap().port());
            let (_adapter, _adapter_job) = start_test_core(&exe, adapter).await;
            exchange_voice_packets(input, &echo).await;
            let result = timeout(Duration::from_secs(6), async {
                let mut stream = TcpStream::connect(("127.0.0.1", input)).await.unwrap();
                stream
                    .write_all(b"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n")
                    .await
                    .unwrap();
                let (mut remote, _) = tcp.accept().await.unwrap();
                remote.write_all(&[0x41; 32768]).await.unwrap();
                let mut response = [0; 32768];
                stream.read_exact(&mut response).await.unwrap();
                assert_eq!(response, [0x41; 32768]);
            })
            .await;
            host.disconnect().await.unwrap();
            assert!(result.is_ok(), "{core}: {:?}", log.lock().unwrap().lines);
        }
    }


    #[tokio::test]
    #[ignore = "requires pinned LUNARIS_TEST_CONCORD_EXE and prepared adapter; loopback only, no TUN or OS proxy"]
    async fn concord_adapter_forwards_trojan_and_hysteria2_over_loopback() {
        use crate::engine::Host;
        use crate::windows::{free_port, WindowsHost};
        use tokio::net::{TcpListener, TcpStream};

        let root = tempfile::tempdir().unwrap();
        let package = root
            .path()
            .join("optional-cores/concord/windows-x64-0.1.1.3");
        std::fs::create_dir_all(&package).unwrap();
        let image = package.join("concord.exe");
        std::fs::copy(
            std::env::var_os("LUNARIS_TEST_CONCORD_EXE").unwrap(),
            &image,
        )
        .unwrap();
        let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
        let adapter_image = assets.join("core/sing-box.exe");
        assert!(adapter_image.is_file());
        let pem = generate(&adapter_image, &["tls-keypair", "localhost"]).await;
        let (key, cert) = pem.split_at(pem.find("-----BEGIN CERTIFICATE-----").unwrap());
        for protocol in ["trojan", "hysteria2"] {
            let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let target_port = target.local_addr().unwrap().port();
            let mixed = free_port(&[target_port]).unwrap();
            let api = free_port(&[target_port, mixed]).unwrap();
            let server = free_port(&[target_port, mixed, api]).unwrap();
            let input = free_port(&[target_port, mixed, api, server]).unwrap();
            let password = uuid::Uuid::new_v4().to_string();
            let (_remote, _remote_job) = start_test_core(&adapter_image, json!({
                "inbounds":[{"type":protocol,"listen":"127.0.0.1","listen_port":server,
                    "users":[{"password":password}],"tls":{"enabled":true,"key":key,"certificate":cert}}],
                "outbounds":[{"type":"direct"}]
            })).await;
            let profile = Profile {
                name: "local test".into(),
                source_id: None,
                options: json!({}),
                outbound: json!({"type":protocol,"server":"127.0.0.1","server_port":server,
                    "password":password,"tls":{"enabled":true,"server_name":"localhost","insecure":true}}),
            };
            let settings = Settings {
                core: "concord".into(),
                mode: "proxy".into(),
                mixed_port: mixed,
                api_port: api,
                verify_connection: false,
                ..Default::default()
            };
            let host = WindowsHost::isolated_repository_probe(
                root.path().into(),
                assets.clone(),
                Default::default(),
            );
            host.connect(&profile, &settings)
                .await
                .unwrap_or_else(|e| panic!("{protocol}: {e}"));
            // Exercise the same optional per-outbound verification used by the UI.
            // Use an HTTP-only fabric for this isolated server; user URLs require HTTPS.
            let ((), checked) = timeout(Duration::from_secs(8), async { tokio::join!(async {
                let (mut stream, _) = target.accept().await.unwrap();
                let mut header = Vec::new();
                while !header.ends_with(b"\r\n\r\n") {
                    assert!(header.len() < 16384);
                    header.push(stream.read_u8().await.unwrap());
                }
                assert!(String::from_utf8_lossy(&header).contains(" /verify "));
                stream.write_all(b"HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").await.unwrap();
            }, async {
                let session = host.session.lock().await;
                let Some(crate::windows::CoreApi::Clash{client,base,secret}) = &session.api else { panic!("no Concord controller") };
                crate::windows::concord::verify_outbound(client, base, secret, &format!("http://127.0.0.1:{target_port}/verify")).await
            }) }).await.unwrap_or_else(|_| panic!("No response from verified Concord/{protocol} delay probe"));
            checked.unwrap_or_else(|e| panic!("Concord/{protocol} verification: {e}"));
            // Only a process-match string crosses the existing service boundary.
            // Swap its one TUN inlet for a loopback inlet to verify forwarding
            // and the real selected outbound without changing any OS setup.
            let mut req = tunnel();
            if let Request::Tunnel {
                port, processes, ..
            } = &mut req
            {
                *port = mixed;
                *processes = vec![image.to_string_lossy().to_string()];
            }
            let mut cfg = req.config().unwrap();
            assert_eq!(
                cfg["route"]["rules"][0]["process_path"],
                json!([image.to_string_lossy()])
            );
            assert_eq!(cfg["outbounds"][0]["type"], "socks");
            assert_eq!(cfg["outbounds"][0]["server"], "127.0.0.1");
            assert_eq!(cfg["outbounds"][0]["server_port"], mixed);
            assert!(cfg.get("experimental").is_none());
            cfg["route"]["auto_detect_interface"] = json!(false);
            cfg["inbounds"] = loopback_adapter(mixed, input, target_port)["inbounds"].clone();
            let (_adapter, _adapter_job) = start_test_core(&adapter_image, cfg).await;
            timeout(Duration::from_secs(8), async {
                let mut stream = TcpStream::connect(("127.0.0.1", input)).await.unwrap();
                stream.write_all(b"concord request").await.unwrap();
                let (mut peer, _) = target.accept().await.unwrap();
                let mut request = [0; 15];
                peer.read_exact(&mut request).await.unwrap();
                assert_eq!(&request, b"concord request");
                peer.write_all(b"concord reply").await.unwrap();
                let mut reply = [0; 13];
                stream.read_exact(&mut reply).await.unwrap();
                assert_eq!(&reply, b"concord reply");
            })
            .await
            .unwrap_or_else(|_| panic!("No loopback reply through Concord/{protocol}"));
            host.disconnect().await.unwrap();
        }
    }

    #[tokio::test]
    async fn worker_stops_on_disconnect_and_client_exit_without_changing_system_routes() {
        let exe = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets/core/sing-box.exe");
        if !exe.exists() {
            return;
        }
        for graceful in [true, false] {
            let name = format!(r"\\.\pipe\LunarisTest-{}", uuid::Uuid::new_v4());
            let mut pipe = create_pipe(&name, &setup::user_sid().unwrap(), true).unwrap();
            let mut client = open_pipe(&name, std::process::id()).unwrap();
            pipe.connect().await.unwrap();
            let mut cmd = command(&exe);
            cmd.args(["run", "-c", "stdin"]);
            // Exercise the real child process, readiness message and pipe without a TUN.
            let mut config = tunnel().config().unwrap();
            config["inbounds"] = json!([]);
            config["route"]["auto_detect_interface"] = json!(false);
            let (child, job) = timeout(Duration::from_secs(8), spawn_worker(cmd, Some(config)))
                .await
                .unwrap()
                .unwrap();
            let handle = unsafe { OpenProcess(SYNCHRONIZE, 0, child.id().unwrap()) };
            assert!(!handle.is_null());
            let _guard = NativeHandle(handle as usize);
            timeout(Duration::from_secs(5), async {
                let client_task = async {
                    assert_eq!(client.read_u16().await.unwrap(), 0);
                    let mut lease = Lease(client);
                    assert!(lease.alive());
                    if graceful {
                        lease.stop().await;
                    }
                };
                let (result, _) = tokio::join!(supervise(&mut pipe, child, job), client_task);
                result.unwrap();
            })
            .await
            .unwrap();
            assert_eq!(unsafe { WaitForSingleObject(handle, 1000) }, WAIT_OBJECT_0);
        }
    }

    #[tokio::test]
    async fn pipe_checks_server_identity_and_supports_reconnects() {
        let name = format!(r"\\.\pipe\LunarisTest-{}", uuid::Uuid::new_v4());
        let other = format!("{name}-other");
        let _server = create_pipe(&other, &setup::user_sid().unwrap(), true).unwrap();
        let pid = std::process::id();
        let err = open_pipe(&other, pid + 1).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::PermissionDenied, "{err}");
        assert_eq!(err.raw_os_error(), None);
        // A non-SYSTEM test process cannot create additional instances under
        // the production DACL. Use the creator's default ACL for the handoff.
        let mut server = ServerOptions::new()
            .first_pipe_instance(true)
            .create(&name)
            .unwrap();
        for _ in 0..3 {
            let request = br#"{"Zapret":{"strategy":"INVALID"}}"#;
            let task = async {
                let mut client = open_pipe(&name, pid).unwrap();
                client.write_u32(request.len() as _).await.unwrap();
                client.write_all(request).await.unwrap();
                let n = client.read_u16().await.unwrap();
                assert!(n > 0);
                let mut buf = vec![0; n as usize];
                client.read_exact(&mut buf).await.unwrap();
                drop(client);
            };
            let (result, _) = timeout(Duration::from_secs(5), async {
                tokio::join!(biased; async {
                    server.connect().await.unwrap();
                    session(&mut server,Path::new("missing-assets")).await
                },task)
            })
            .await
            .unwrap();
            result.unwrap();
            let next = ServerOptions::new().create(&name).unwrap();
            server.disconnect().unwrap();
            server = next;
        }
    }
}
