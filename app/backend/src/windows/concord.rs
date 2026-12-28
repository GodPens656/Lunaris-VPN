//! Downloaded Concord always runs as the interactive non-elevated user. For TUN,
//! the existing trusted adapter service forwards to its loopback SOCKS port; it
//! never receives code, shell arguments or configuration from this module.
use super::{wide, Job, NativeHandle, Result};
use crate::concord_package::VerifiedWindowsCore;
use std::{
    ffi::{OsStr, OsString},
    fs,
    mem::{size_of, size_of_val, zeroed},
    os::windows::{
        ffi::{OsStrExt, OsStringExt},
        fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Path, PathBuf},
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::*,
    NetworkManagement::IpHelper::*,
    Networking::WinSock::AF_INET,
    Security::*,
    System::{SystemInformation::GetSystemDirectoryW, Threading::*},
};

const DENY_ELEVATED: &str = "Concord запускается только без прав администратора. Закройте Lunaris и запустите его обычным способом.";
const SECURE_START: &str = "Не удалось безопасно запустить Concord. Проверьте, что установлена Microsoft Visual C++ Redistributable x64.";
const PREFIX: &str = "session-concord-";

pub(super) fn require_standard_user() -> Result<()> {
    // Refuse to execute a per-user package with a privileged token. Do not rely on
    // the process name, environment, manifest, or membership in Administrators.
    unsafe {
        let mut token = null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token) == 0 {
            return Err(DENY_ELEVATED.into());
        }
        let _owned = NativeHandle(token as usize);
        let mut elevated: TOKEN_ELEVATION = zeroed();
        let mut bytes = 0;
        if GetTokenInformation(
            token,
            TokenElevation,
            (&mut elevated as *mut TOKEN_ELEVATION).cast(),
            size_of_val(&elevated) as u32,
            &mut bytes,
        ) == 0
            || elevated.TokenIsElevated != 0
        {
            return Err(DENY_ELEVATED.into());
        }
        let mut info = [0usize; 128];
        if GetTokenInformation(
            token,
            TokenIntegrityLevel,
            info.as_mut_ptr().cast(),
            size_of_val(&info) as u32,
            &mut bytes,
        ) == 0
        {
            return Err(DENY_ELEVATED.into());
        }
        let sid = (*info.as_ptr().cast::<TOKEN_MANDATORY_LABEL>()).Label.Sid;
        if sid.is_null() || IsValidSid(sid) == 0 {
            return Err(DENY_ELEVATED.into());
        }
        let count = *GetSidSubAuthorityCount(sid);
        if count == 0 || *GetSidSubAuthority(sid, (count - 1) as u32) > 0x2000 {
            return Err(DENY_ELEVATED.into());
        }
    }
    Ok(())
}

pub(super) struct Home {
    path: PathBuf,
    lease: Option<fs::File>,
}
impl Home {
    fn create(parent: &Path) -> Result<Self> {
        fs::create_dir_all(parent).map_err(|_| "Не удалось создать каталог сеанса Concord.")?;
        let path = parent.join(format!("{PREFIX}{}", uuid::Uuid::new_v4()));
        fs::create_dir(&path).map_err(|_| "Не удалось открыть новый каталог сеанса Concord.")?;
        let mut home = Self { path, lease: None };
        super::service::protect_directory(&home.path)
            .map_err(|_| "Не удалось защитить настройки Concord.")?;
        home.lease = Some(
            fs::OpenOptions::new()
                .read(true)
                .write(true)
                .create_new(true)
                .share_mode(0)
                .open(home.path.join("active.lock"))
                .map_err(|_| "Не удалось заблокировать каталог сеанса Concord.")?,
        );
        Ok(home)
    }
}
impl Drop for Home {
    fn drop(&mut self) {
        // Concord can write its own config.yaml copy even when -c is elsewhere.
        // We own this freshly created UUID directory, not the input or the cache.
        self.lease.take();
        let _ = fs::remove_dir_all(&self.path);
    }
}
pub(super) fn remove_stale_homes(runtime: &Path) -> Result<()> {
    // Never perform optional user-cache maintenance with an elevated token.
    if require_standard_user().is_err() {
        return Ok(());
    }
    let dir = fs::read_dir(runtime).map_err(|_| "Не удалось прочитать каталог сеансов.")?;
    for entry in dir {
        let entry = entry.map_err(|_| "Не удалось прочитать каталог сеансов.")?;
        let name = entry.file_name();
        let Some(id) = name.to_str().and_then(|n| n.strip_prefix(PREFIX)) else {
            continue;
        };
        if !uuid::Uuid::parse_str(id).is_ok_and(|u| u.hyphenated().to_string() == id) {
            continue;
        }
        let meta = fs::symlink_metadata(entry.path())
            .map_err(|_| "Не удалось проверить старый сеанс Concord.")?;
        if meta.is_dir()
            && meta.file_attributes()
                & windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_REPARSE_POINT
                == 0
        {
            // Diagnostic CLI probes can overlap a GUI startup. Never open/remove
            // another active session's profile. The OS releases its lease on crash.
            match fs::OpenOptions::new()
                .read(true)
                .share_mode(0)
                .custom_flags(windows_sys::Win32::Storage::FileSystem::FILE_FLAG_OPEN_REPARSE_POINT)
                .open(entry.path().join("active.lock"))
            {
                Ok(lease) => drop(lease),
                Err(e) if e.raw_os_error() == Some(ERROR_SHARING_VIOLATION as i32) => continue,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
                Err(_) => return Err("Не удалось проверить старый сеанс Concord.".into()),
            }
            // std::fs::remove_dir_all does not descend into symbolic links on Windows.
            fs::remove_dir_all(entry.path())
                .map_err(|_| "Не удалось удалить настройки старого сеанса Concord.")?;
        }
    }
    Ok(())
}

fn system_directory() -> Result<PathBuf> {
    let mut buffer = vec![0u16; 32768];
    let len = unsafe { GetSystemDirectoryW(buffer.as_mut_ptr(), buffer.len() as u32) } as usize;
    if len == 0 || len >= buffer.len() {
        return Err(SECURE_START.into());
    }
    let path = PathBuf::from(OsString::from_wide(&buffer[..len]));
    if !path.is_absolute() {
        return Err(SECURE_START.into());
    }
    Ok(path)
}

fn quoted_command(exe: &Path, args: &[&OsStr]) -> Result<Vec<u16>> {
    // Every argument is a fixed switch or a native filesystem path. Quotes/NUL
    // cannot occur in a valid Windows path. Reject them rather than invoking a shell.
    let mut command = Vec::new();
    for arg in std::iter::once(exe.as_os_str()).chain(args.iter().copied()) {
        let units: Vec<u16> = arg.encode_wide().collect();
        if units.contains(&0) || units.contains(&34) {
            return Err(SECURE_START.into());
        }
        if !command.is_empty() {
            command.push(32);
        }
        command.push(34);
        command.extend_from_slice(&units);
        command.extend(std::iter::repeat_n(
            92,
            units.iter().rev().take_while(|&&v| v == 92).count(),
        ));
        command.push(34);
    }
    if command.len() >= 32767 {
        return Err(SECURE_START.into());
    }
    command.push(0);
    Ok(command)
}

fn environment(system: &Path, home: &Path) -> Result<Vec<u16>> {
    let windows = system.parent().ok_or(SECURE_START)?;
    // No inherited proxy, TLS-key-log, configuration, tracing, PATH, plugin
    // locations or DLL overrides. Explicit -d points at a new private home.
    let mut env = Vec::new();
    for (name, value) in [
        ("PATH", system),
        ("SystemRoot", windows),
        ("TEMP", home),
        ("TMP", home),
        ("USERPROFILE", home),
        ("windir", windows),
    ] {
        env.extend(name.encode_utf16());
        env.push(61);
        env.extend(value.as_os_str().encode_wide());
        env.push(0);
    }
    env.push(0);
    Ok(env)
}

struct Attributes(Vec<usize>);
impl Attributes {
    fn new() -> Result<Self> {
        let mut bytes = 0;
        unsafe {
            InitializeProcThreadAttributeList(null_mut(), 2, 0, &mut bytes);
        }
        if bytes == 0 || bytes > 64 * 1024 {
            return Err(SECURE_START.into());
        }
        let mut data = vec![0usize; bytes.div_ceil(size_of::<usize>())];
        if unsafe { InitializeProcThreadAttributeList(data.as_mut_ptr().cast(), 2, 0, &mut bytes) }
            == 0
        {
            return Err(SECURE_START.into());
        }
        Ok(Self(data))
    }
    fn add<T>(&mut self, key: u32, value: &T) -> Result<()> {
        if unsafe {
            UpdateProcThreadAttribute(
                self.0.as_mut_ptr().cast(),
                0,
                key as usize,
                (value as *const T).cast(),
                size_of_val(value),
                null_mut(),
                null(),
            )
        } == 0
        {
            return Err(SECURE_START.into());
        }
        Ok(())
    }
}
impl Drop for Attributes {
    fn drop(&mut self) {
        unsafe {
            DeleteProcThreadAttributeList(self.0.as_mut_ptr().cast());
        }
    }
}

pub(super) struct Process {
    process: NativeHandle,
    pid: u32,
    _image: VerifiedWindowsCore,
    _home: Home,
}
impl Process {
    pub(super) fn handle(&self) -> HANDLE {
        self.process.0 as HANDLE
    }
    pub(super) fn alive(&self) -> bool {
        unsafe { WaitForSingleObject(self.handle(), 0) == WAIT_TIMEOUT }
    }

    fn launch(image: VerifiedWindowsCore, home: Home, cfg: &Path, job: &Job) -> Result<Self> {
        require_standard_user()?;
        let system = system_directory()?;
        let exe = image.path();
        let args = [
            "run".as_ref(),
            "-d".as_ref(),
            home.path.as_os_str(),
            "-c".as_ref(),
            cfg.as_os_str(),
        ];
        let path = wide(exe);
        let mut cmd = quoted_command(exe, &args)?;
        let env = environment(&system, &home.path)?;
        let cwd = wide(&system);
        // winnt.h PROCESS_CREATION_MITIGATION_POLICY_*_ALWAYS_ON:
        // BLOCK_NON_MICROSOFT_BINARIES, IMAGE_LOAD_NO_REMOTE, IMAGE_LOAD_PREFER_SYSTEM32.
        // Normal Windows/MSVC runtime libraries qualify; never relax on failure. This
        // is per child, not a global process/registry DLL-search setting.
        let mitigate = (1u64 << 44) | (1u64 << 52) | (1u64 << 60);
        let job_handle = job.0 .0 as HANDLE;
        let mut attrs = Attributes::new()?;
        attrs.add(PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY, &mitigate)?;
        attrs.add(PROC_THREAD_ATTRIBUTE_JOB_LIST, &job_handle)?;
        let mut info: STARTUPINFOEXW = unsafe { zeroed() };
        info.StartupInfo.cb = size_of::<STARTUPINFOEXW>() as u32;
        info.lpAttributeList = attrs.0.as_mut_ptr().cast();
        let mut child: PROCESS_INFORMATION = unsafe { zeroed() };
        let success = unsafe {
            CreateProcessW(
                path.as_ptr(),
                cmd.as_mut_ptr(),
                null(),
                null(),
                0,
                EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW | CREATE_UNICODE_ENVIRONMENT,
                env.as_ptr().cast(),
                cwd.as_ptr(),
                &info.StartupInfo,
                &mut child,
            )
        };
        if success == 0 {
            return Err(SECURE_START.into());
        }
        let _thread = NativeHandle(child.hThread as usize);
        Ok(Self {
            process: NativeHandle(child.hProcess as usize),
            pid: child.dwProcessId,
            _image: image,
            _home: home,
        })
    }
}
impl Drop for Process {
    fn drop(&mut self) {
        unsafe {
            if self.alive() {
                TerminateProcess(self.handle(), 0);
            }
            WaitForSingleObject(self.handle(), 1500);
        }
    }
}

fn owns_listeners(pid: u32, mixed: u16, api: u16) -> bool {
    // Never direct traffic or disclose the REST secret to some existing process.
    // The pinned generated profile binds IPv4 loopback; reject wildcard listeners.
    let mut bytes = 0u32;
    unsafe {
        GetExtendedTcpTable(
            null_mut(),
            &mut bytes,
            0,
            AF_INET as u32,
            TCP_TABLE_OWNER_PID_LISTENER,
            0,
        );
    }
    for _ in 0..3 {
        if bytes < 4 || bytes > 16 * 1024 * 1024 {
            return false;
        }
        let mut data = vec![0u32; (bytes as usize).div_ceil(4)];
        let r = unsafe {
            GetExtendedTcpTable(
                data.as_mut_ptr().cast(),
                &mut bytes,
                0,
                AF_INET as u32,
                TCP_TABLE_OWNER_PID_LISTENER,
                0,
            )
        };
        if r == ERROR_INSUFFICIENT_BUFFER {
            continue;
        }
        if r != 0 || bytes < 4 {
            return false;
        }
        let count = data[0] as usize;
        if count > (bytes as usize - 4) / size_of::<MIB_TCPROW_OWNER_PID>() {
            return false;
        }
        let rows = unsafe {
            std::slice::from_raw_parts(data.as_ptr().add(1).cast::<MIB_TCPROW_OWNER_PID>(), count)
        };
        return [mixed, api].into_iter().all(|port| {
            rows.iter().any(|r| {
                r.dwOwningPid == pid
                    && r.dwLocalAddr.to_ne_bytes() == [127, 0, 0, 1]
                    && u16::from_be(r.dwLocalPort as u16) == port
            })
        });
    }
    false
}

pub(super) async fn verify_outbound(
    client: &reqwest::Client,
    base: &str,
    token: &str,
    url: &str,
) -> Result<()> {
    let result = client
        .get(format!("{base}/proxies/proxy/delay"))
        .bearer_auth(token)
        .query(&[("url", url), ("timeout", "10000")])
        .send()
        .await
        .map_err(|_| "Не удалось проверить соединение через Concord.")?;
    if !result.status().is_success()
        || !result
            .json::<serde_json::Value>()
            .await
            .ok()
            .is_some_and(|v| v["delay"].as_f64().is_some())
    {
        return Err("Сервер не прошёл проверку через Concord. Подключение не подтверждено.".into());
    }
    Ok(())
}

impl super::WindowsHost {
    pub(super) async fn start_concord(
        &self,
        session: &mut super::Session,
        p: &crate::models::Profile,
        settings: &crate::models::Settings,
    ) -> Result<crate::models::CoreState> {
        require_standard_user()?;
        if !matches!(p.protocol(), "vless" | "trojan" | "hysteria2") {
            return Err("Для этого типа сервера Concord не поддерживается.".into());
        }
        let root = self.repository_root.clone();
        let image = tokio::task::spawn_blocking(move || {
            crate::concord_package::open_verified_windows(&root)
        })
        .await
        .map_err(|_| "Проверка установленного Concord прервана.")??;
        let mut s = settings.clone();
        s.mode = "proxy".into(); // The service (not Concord) owns the real TUN adapter.
        let token = crate::engine::secret();
        let hosts = if settings.mode == "tun" {
            Some(super::resolve(p, settings, &self.log).await?)
        } else {
            None
        };
        let mut cfg = crate::config::concord(p, &s, &token, hosts.as_ref())?;
        super::uplink::bind(&mut cfg, p, hosts.as_ref());
        let client = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(std::time::Duration::from_secs(12))
            .build()
            .map_err(|_| "Не удалось открыть локальное управление Concord.")?;
        for port in [s.mixed_port, s.api_port] {
            std::net::TcpListener::bind(("127.0.0.1", port))
                .map_err(|_| "Локальный порт Concord занят. Измените порты в настройках.")?;
        }
        let home = Home::create(&self.concord_runtime)?;
        let path = home.path.join("profile.json");
        self.log
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .register(&cfg);
        crate::storage::atomic_write(&path, cfg.to_string().as_bytes())?;
        let job = Job::new()?;
        let child = Process::launch(image, home, &path, &job)?;
        let pid = child.pid;
        session.concord_process = Some(child);
        session.job = Some(job);
        let base = format!("http://127.0.0.1:{}", s.api_port);
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(12);
        loop {
            if !session.alive() {
                return Err("Concord завершился при запуске. Проверьте совместимость профиля и наличие Microsoft Visual C++ Redistributable x64.".into());
            }
            if owns_listeners(pid, s.mixed_port, s.api_port) {
                // In standalone mode an unusable node is set aside; a listener alone
                // is not proof of the requested outbound. Never accept DIRECT fallback.
                let node = client
                    .get(format!("{base}/proxies/proxy"))
                    .bearer_auth(&token)
                    .timeout(std::time::Duration::from_secs(1))
                    .send()
                    .await;
                if let Ok(resp) = node {
                    if resp.status().is_success() {
                        if let Ok(v) = resp.json::<serde_json::Value>().await {
                            if v["name"] == "proxy"
                                && v["type"]
                                    .as_str()
                                    .is_some_and(|t| t.eq_ignore_ascii_case(p.protocol()))
                            {
                                break;
                            }
                        }
                    } else if resp.status() == reqwest::StatusCode::NOT_FOUND {
                        return Err("Concord не смог применить настройки этого сервера. Выберите другое ядро.".into());
                    }
                }
            }
            if std::time::Instant::now() > deadline {
                return Err(
                    "Concord не подтвердил запуск локального прокси с выбранным сервером.".into(),
                );
            }
            tokio::time::sleep(std::time::Duration::from_millis(60)).await;
        }
        if !self.probe && s.verify_connection {
            verify_outbound(&client, &base, &token, &s.probe_url).await?;
        }
        session.api = Some(super::CoreApi::Clash {
            client,
            base,
            secret: token,
        });
        self.connected(session, settings)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        engine::Host,
        models::Settings,
        windows::{free_port, WindowsHost},
    };
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
    };

    #[test]
    fn concord_launch_identity_and_dll_policy_inputs_are_not_inherited() {
        let system = system_directory().unwrap();
        let home = system.join("fixture-not-created");
        let env = environment(&system, &home).unwrap();
        let strings = env
            .split(|n| *n == 0)
            .filter(|s| !s.is_empty())
            .map(String::from_utf16_lossy)
            .collect::<Vec<_>>();
        assert_eq!(strings.len(), 6);
        assert_eq!(strings[0], format!("PATH={}", system.display()));
        assert!(!strings
            .iter()
            .any(|e| e.starts_with("HTTP_PROXY=") || e.starts_with("CONCORD_")));
        assert!(quoted_command(
            Path::new(r"C:\dir x\concord.exe"),
            &[OsStr::new("bad\"arg")]
        )
        .is_err());
        assert!(quoted_command(
            Path::new(r"C:\dir x\concord.exe"),
            &[OsStr::new("bad\0arg")]
        )
        .is_err());
        assert!(quoted_command(
            Path::new(r"C:\что-то\concord.exe"),
            &[OsStr::new("run"), OsStr::new("-d"), home.as_os_str()]
        )
        .is_ok());
    }

    #[test]
    fn concord_listener_identity_checks_pid_and_both_loopback_ports() {
        let one = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let two = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let a = one.local_addr().unwrap().port();
        let b = two.local_addr().unwrap().port();
        assert!(owns_listeners(std::process::id(), a, b));
        assert!(!owns_listeners(0, a, b));
        let unused = free_port(&[a, b]).unwrap();
        assert!(!owns_listeners(std::process::id(), a, unused));
    }

    #[test]
    fn concord_cleanup_only_owns_namespaced_session() {
        let root = tempfile::tempdir().unwrap();
        let h = Home::create(root.path()).unwrap();
        let home = h.path.clone();
        fs::write(home.join("config.yaml"), "fixture").unwrap();
        remove_stale_homes(root.path()).unwrap();
        assert_eq!(
            fs::read_to_string(home.join("config.yaml")).unwrap(),
            "fixture"
        );
        drop(h);
        assert!(!home.exists());
        let stale = root
            .path()
            .join(format!("{PREFIX}{}", uuid::Uuid::new_v4()));
        fs::create_dir(&stale).unwrap();
        fs::write(stale.join("config.yaml"), "fixture").unwrap();
        let unrelated = root.path().join("session-concord-owner-data");
        fs::create_dir(&unrelated).unwrap();
        remove_stale_homes(root.path()).unwrap();
        assert_eq!(stale.exists(), require_standard_user().is_err());
        assert!(unrelated.is_dir());
    }

    fn vless(addr: u16, id: uuid::Uuid) -> crate::models::Profile {
        crate::parser::parse_uri(
            &format!("vless://{id}@127.0.0.1:{addr}?encryption=none&type=tcp"),
            None,
        )
        .unwrap()
    }
    fn settings() -> Settings {
        let mixed = free_port(&[]).unwrap();
        Settings {
            core: "concord".into(),
            mode: "proxy".into(),
            mixed_port: mixed,
            api_port: free_port(&[mixed]).unwrap(),
            verify_connection: false,
            ..Default::default()
        }
    }
    #[tokio::test]
    async fn concord_missing_package_never_starts_another_core_or_adapter() {
        let root = tempfile::tempdir().unwrap();
        let host = WindowsHost::isolated_repository_probe(
            root.path().into(),
            root.path().into(),
            Default::default(),
        );
        let p = vless(1, uuid::Uuid::new_v4());
        let mut s = settings();
        s.mode = "tun".into();
        let e = host.connect(&p, &s).await.err().expect("missing package");
        assert!(!e.is_empty());
        let active = host.session.lock().await;
        assert!(
            active.privileged.is_none()
                && active.children.is_empty()
                && active.concord_process.is_none()
                && active.job.is_none()
        );
        assert!(std::net::TcpListener::bind(("127.0.0.1", s.mixed_port)).is_ok());
    }

    #[tokio::test]
    #[ignore = "requires LUNARIS_TEST_CONCORD_EXE pinned upstream Windows artifact; does not change Windows settings"]
    async fn concord_real_verified_windows_proxy_sends_vless_on_loopback() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().join("репозиторий с пробелами");
        let cache = root.join("optional-cores/concord/windows-x64-0.1.1.3");
        fs::create_dir_all(&cache).unwrap();
        let source = std::env::var_os("LUNARIS_TEST_CONCORD_EXE")
            .expect("set path to official pinned executable");
        let exe = cache.join("concord.exe");
        fs::copy(source, &exe).unwrap();
        let host = WindowsHost::isolated_repository_probe(
            root.clone(),
            temp.path().join("no-bundled-cores"),
            Default::default(),
        );
        let remote = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let id = uuid::Uuid::new_v4();
        let p = vless(remote.local_addr().unwrap().port(), id);
        let s = settings();
        let status = host
            .connect(&p, &s)
            .await
            .expect("verified engine starts, ports belong to it, checked proxy node exists");
        assert_eq!(status.status, "connected");
        let peer = tokio::spawn(async move {
            let (mut sock, _) = remote.accept().await.unwrap();
            let mut head = [0; 17];
            sock.read_exact(&mut head).await.unwrap();
            assert_eq!(head[0], 0);
            assert_eq!(&head[1..], id.as_bytes());
            let ext = sock.read_u8().await.unwrap() as usize;
            let mut addon = vec![0; ext];
            sock.read_exact(&mut addon).await.unwrap();
            assert_eq!(sock.read_u8().await.unwrap(), 1);
            assert_eq!(sock.read_u16().await.unwrap(), 1);
            assert_eq!(sock.read_u8().await.unwrap(), 1);
            let mut addr = [0; 4];
            sock.read_exact(&mut addr).await.unwrap();
            assert_eq!(addr, [127, 0, 0, 2]);
            let mut text = Vec::new();
            while !text.ends_with(b"\r\n\r\n") {
                assert!(text.len() < 16384);
                text.push(sock.read_u8().await.unwrap());
            }
            assert!(text.starts_with(b"GET /concord-proof HTTP/1."));
            sock.write_all(
                b"\0\0HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nlunaris",
            )
            .await
            .unwrap();
            sock.shutdown().await.unwrap();
        });
        let client = reqwest::Client::builder()
            .no_proxy()
            .proxy(reqwest::Proxy::http(format!("http://127.0.0.1:{}", s.mixed_port)).unwrap())
            .timeout(std::time::Duration::from_secs(8))
            .build()
            .unwrap();
        let response = client
            .get("http://127.0.0.2:1/concord-proof")
            .send()
            .await
            .unwrap();
        assert_eq!(response.text().await.unwrap(), "lunaris");
        peer.await.unwrap();
        assert_eq!(host.snapshot().await.unwrap().status, "connected");
        assert_eq!(host.disconnect().await.unwrap().status, "disconnected");
        for port in [s.mixed_port, s.api_port] {
            assert!(std::net::TcpListener::bind(("127.0.0.1", port)).is_ok());
        }
        assert!(fs::read_dir(root.join("runtime")).unwrap().all(|e| !e
            .unwrap()
            .file_name()
            .to_string_lossy()
            .starts_with(PREFIX)));
        let foreign = std::net::TcpListener::bind(("127.0.0.1", s.api_port)).unwrap();
        let err = host
            .connect(&p, &s)
            .await
            .err()
            .expect("occupied port is not a healthy core");
        assert!(err.contains("порт Concord занят"));
        assert!(host.session.lock().await.concord_process.is_none());
        drop(foreign);
        fs::write(&exe, b"corrupt").unwrap();
        assert!(host.connect(&p, &s).await.is_err());
    }
}
