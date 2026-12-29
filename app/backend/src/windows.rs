//! Windows platform operations: DPAPI, process lifetime, WinINET and URL inbox.
use crate::{
    config,
    engine::{secret, Host, Log},
    flclash,
    latency::{self, Latency},
    models::*,
    qwdtt,
    storage::atomic_write,
    zapret, Result,
};
use async_trait::async_trait;
use futures_util::{stream, stream::BoxStream, StreamExt};
use serde_json::{json, Value};
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncRead, BufReader},
    net::windows::named_pipe::ServerOptions,
    process::{Child, Command},
    sync::{watch, Mutex},
    task::JoinHandle,
};
use windows_sys::Win32::{
    Foundation::*,
    Security::Cryptography::*,
    System::{JobObjects::*, Threading::*},
};
use winreg::{enums::*, RegKey};

#[cfg(feature = "compose")]
mod compose_window;
pub mod service;
mod uplink;
mod concord;
#[cfg(test)]
mod auto_core_tests;

fn wide(s: impl AsRef<std::ffi::OsStr>) -> Vec<u16> {
    use std::os::windows::ffi::OsStrExt;
    s.as_ref().encode_wide().chain(Some(0)).collect()
}
pub fn dpapi(data: &[u8], decrypt: bool) -> Result<Vec<u8>> {
    unsafe {
        let input = CRYPT_INTEGER_BLOB {
            cbData: data.len() as u32,
            pbData: data.as_ptr() as *mut u8,
        };
        let mut output: CRYPT_INTEGER_BLOB = std::mem::zeroed();
        let ok = if decrypt {
            CryptUnprotectData(
                &input,
                std::ptr::null_mut(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                1,
                &mut output,
            )
        } else {
            CryptProtectData(
                &input,
                wide("Lunaris client").as_ptr(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                1,
                &mut output,
            )
        };
        if ok == 0 {
            return Err("Не удалось получить доступ к защищённому хранилищу Windows.".into());
        }
        let result = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        LocalFree(output.pbData as _);
        Ok(result)
    }
}
struct NativeHandle(usize);
impl Drop for NativeHandle {
    fn drop(&mut self) {
        if self.0 != 0 {
            unsafe {
                CloseHandle(self.0 as HANDLE);
            }
        }
    }
}
fn instance_name(directory: &Path) -> String {
    use sha2::{Digest, Sha256};
    if std::env::var_os("LUNARIS_DATA_DIR").is_some() {
        format!(
            "Local\\SeverVPN-{}",
            &format!(
                "{:x}",
                Sha256::digest(directory.to_string_lossy().as_bytes())
            )[..16]
        )
    } else {
        "Local\\SeverVPN".into()
    }
}
fn single_instance(directory: &Path) -> Result<NativeHandle> {
    let name = instance_name(directory);
    let h = unsafe { CreateMutexW(std::ptr::null(), 0, wide(name).as_ptr()) };
    if h.is_null() {
        return Err("Не удалось создать блокировку приложения.".into());
    }
    let handle = NativeHandle(h as usize);
    if unsafe { GetLastError() } == 183 {
        return Err("Lunaris client уже запущен. Закройте другой экземпляр приложения.".into());
    }
    Ok(handle)
}
struct Job(NativeHandle);
impl Job {
    fn new() -> Result<Self> {
        unsafe {
            let h = CreateJobObjectW(std::ptr::null(), std::ptr::null());
            if h.is_null() {
                return Err("Не удалось создать Job Object.".into());
            }
            let job = Self(NativeHandle(h as usize));
            let mut limits: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if SetInformationJobObject(
                h,
                JobObjectExtendedLimitInformation,
                &limits as *const _ as _,
                std::mem::size_of_val(&limits) as u32,
            ) == 0
            {
                return Err("Windows не разрешил защиту процесса ядра Job Object.".into());
            }
            Ok(job)
        }
    }
    fn assign(&self, pid: u32) -> Result<()> {
        unsafe {
            let p = OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, 0, pid);
            if p.is_null() {
                return Err("Не удалось взять процесс ядра под контроль.".into());
            }
            let guard = NativeHandle(p as usize);
            if AssignProcessToJobObject(self.0 .0 as HANDLE, guard.0 as HANDLE) == 0 {
                return Err("Не удалось привязать процесс ядра к приложению.".into());
            }
            Ok(())
        }
    }
}
const PROXY_NAMES: [&str; 4] = [
    "ProxyEnable",
    "ProxyServer",
    "ProxyOverride",
    "AutoConfigURL",
];
fn internet_key() -> Result<RegKey> {
    RegKey::predef(HKEY_CURRENT_USER)
        .open_subkey_with_flags(
            r"Software\Microsoft\Windows\CurrentVersion\Internet Settings",
            KEY_READ | KEY_WRITE,
        )
        .map_err(|_| "Не удалось открыть настройки системного прокси.".into())
}
fn reg_read(key: &RegKey, name: &str) -> Result<Value> {
    match key.get_raw_value(name) {
        Ok(v) => {
            use winreg::types::FromRegValue;
            let data = match v.vtype {
                REG_DWORD => {
                    json!(u32::from_reg_value(&v).map_err(|_| "Некорректный параметр прокси.")?)
                }
                REG_SZ | REG_EXPAND_SZ => {
                    json!(String::from_reg_value(&v).map_err(|_| "Некорректный параметр прокси.")?)
                }
                _ => return Err("Неизвестный тип параметра прокси. Настройки сохранены.".into()),
            };
            Ok(json!([data, v.vtype as u32]))
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Value::Null),
        Err(_) => Err("Не удалось прочитать системный прокси.".into()),
    }
}
fn reg_write(key: &RegKey, name: &str, value: &Value) -> Result<()> {
    let result = if value.is_null() {
        match key.delete_value(name) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            v => v,
        }
    } else {
        let kind = value[1].as_u64().ok_or("Некорректный журнал прокси.")?;
        let (bytes, vtype) = if kind == 4 {
            (
                (value[0].as_u64().ok_or("Некорректный журнал прокси.")? as u32)
                    .to_le_bytes()
                    .to_vec(),
                REG_DWORD,
            )
        } else if kind == 1 || kind == 2 {
            let bytes = wide(value[0].as_str().ok_or("Некорректный журнал прокси.")?)
                .iter()
                .flat_map(|v| v.to_le_bytes())
                .collect();
            (bytes, if kind == 1 { REG_SZ } else { REG_EXPAND_SZ })
        } else {
            return Err("Некорректный журнал прокси.".into());
        };
        key.set_raw_value(name, &winreg::RegValue { bytes, vtype })
    };
    result.map_err(|_| "Не удалось изменить системный прокси.".into())
}
fn notify() {
    unsafe {
        windows_sys::Win32::Networking::WinInet::InternetSetOptionW(
            std::ptr::null(),
            39,
            std::ptr::null(),
            0,
        );
        windows_sys::Win32::Networking::WinInet::InternetSetOptionW(
            std::ptr::null(),
            37,
            std::ptr::null(),
            0,
        );
    }
}
pub fn restore_proxy(journal: &Path) -> Result<()> {
    if !journal.exists() {
        return Ok(());
    }
    let error = "Не удалось восстановить системный прокси. Журнал восстановления сохранён.";
    let encrypted = fs::read(journal).map_err(|_| error)?;
    let record: Value = serde_json::from_slice(&dpapi(&encrypted, true)?).map_err(|_| error)?;
    let key = internet_key()?;
    for name in PROXY_NAMES {
        let applied = record["applied"].get(name).ok_or(error)?;
        let previous = record["previous"].get(name).ok_or(error)?;
        if reg_read(&key, name)? == *applied {
            reg_write(&key, name, previous)?;
        }
    }
    notify();
    fs::remove_file(journal).map_err(|_| error)?;
    Ok(())
}
struct Proxy {
    journal: PathBuf,
    guardian: Option<std::process::Child>,
}
impl Proxy {
    fn new(directory: &Path) -> Self {
        Self {
            journal: directory.join("proxy.dpapi"),
            guardian: None,
        }
    }
    fn apply(&mut self, port: u16) -> Result<()> {
        restore_proxy(&self.journal)?;
        let key = internet_key()?;
        let mut previous = json!({});
        for name in PROXY_NAMES {
            previous[name] = reg_read(&key, name)?;
        }
        let applied = json!({"ProxyEnable":[1,4],"ProxyServer":[format!("http=127.0.0.1:{port};https=127.0.0.1:{port};socks=127.0.0.1:{port}"),1],"ProxyOverride":["<local>;localhost;127.*;[::1]",1],"AutoConfigURL":null});
        atomic_write(
            &self.journal,
            &dpapi(
                json!({"previous":previous,"applied":applied})
                    .to_string()
                    .as_bytes(),
                false,
            )?,
        )?;
        let ready = self.journal.with_extension("ready");
        let _ = fs::remove_file(&ready);
        use std::os::windows::process::CommandExt;
        self.guardian = Some(
            std::process::Command::new(
                std::env::current_exe().map_err(|_| "Не найден исполняемый файл приложения.")?,
            )
            .arg("--proxy-guardian")
            .arg(std::process::id().to_string())
            .arg(&self.journal)
            .arg(&ready)
            .creation_flags(0x08000000)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|_| "Не удалось запустить восстановление системного прокси.")?,
        );
        let deadline = Instant::now() + Duration::from_secs(8);
        while !ready.exists() {
            if Instant::now() > deadline
                || self
                    .guardian
                    .as_mut()
                    .unwrap()
                    .try_wait()
                    .map_or(true, |v| v.is_some())
            {
                self.restore()?;
                return Err(
                    "Не удалось запустить восстановление системного прокси. Прокси не включён."
                        .into(),
                );
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        let _ = fs::remove_file(ready);
        for name in PROXY_NAMES {
            if let Err(error) = reg_write(&key, name, &applied[name]) {
                let _ = self.restore();
                return Err(error);
            }
        }
        notify();
        Ok(())
    }
    fn restore(&mut self) -> Result<()> {
        restore_proxy(&self.journal)?;
        if let Some(mut child) = self.guardian.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        Ok(())
    }
}
impl Drop for Proxy {
    fn drop(&mut self) {
        let _ = self.restore();
    }
}
/// Called before Tauri starts. A Rust helper restores the journal after a crash.
pub fn guardian_from_args() -> bool {
    let args = std::env::args_os().collect::<Vec<_>>();
    if args.get(1).is_none_or(|v| v != "--proxy-guardian") {
        return false;
    }
    if args.len() == 5 {
        if let Ok(pid) = args[2].to_string_lossy().parse::<u32>() {
            unsafe {
                let parent = OpenProcess(0x00100000, 0, pid);
                if !parent.is_null() {
                    let guard = NativeHandle(parent as usize);
                    let _ = fs::write(&args[4], b"ready");
                    WaitForSingleObject(guard.0 as HANDLE, INFINITE);
                }
                let _ = restore_proxy(Path::new(&args[3]));
            }
        }
    }
    true
}
fn command(exe: impl AsRef<std::ffi::OsStr>) -> Command {
    let mut c = Command::new(exe);
    c.creation_flags(0x08000000).kill_on_drop(true);
    c
}
async fn checked(exe: impl AsRef<std::ffi::OsStr>, args: &[&str], log: &Log) -> Result<String> {
    let mut c = command(exe);
    c.args(args);
    let output = tokio::time::timeout(Duration::from_secs(15), c.output())
        .await
        .map_err(|_| "Ядро не ответило за 15 секунд.")?
        .map_err(|_| "Не удалось запустить ядро.")?;
    let text = format!(
        "{}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    if !output.status.success() {
        log.lock().unwrap_or_else(|e| e.into_inner()).add(&text);
        return Err(
            "Ядро отклонило конфигурацию. Подробности доступны в очищенном журнале.".into(),
        );
    }
    Ok(text)
}
fn restrict(directory: &Path) -> Result<()> {
    fs::create_dir_all(directory).map_err(|_| "Не удалось создать каталог конфигурации.")?;
    service::protect_directory(directory)
        .map_err(|_| "Не удалось защитить каталог конфигурации.".into())
}
pub fn free_port(excluded: &[u16]) -> Result<u16> {
    for attempt in 0..128 {
        // Windows can return hundreds of consecutive TCP ports reserved for UDP.
        // After the first OS choice, sample the dynamic range for a usable pair.
        let candidate = if attempt == 0 {
            0
        } else {
            49152 + rand::random::<u16>() % 16384
        };
        let tcp = match std::net::TcpListener::bind(("127.0.0.1", candidate)) {
            Ok(socket) => socket,
            Err(_) if candidate != 0 => continue,
            Err(_) => return Err("Не удалось выбрать локальный порт.".into()),
        };
        let p = tcp
            .local_addr()
            .map_err(|_| "Не удалось выбрать локальный порт.")?
            .port();
        if !excluded.contains(&p) && std::net::UdpSocket::bind(("127.0.0.1", p)).is_ok() {
            return Ok(p);
        }
    }
    Err("Не удалось выбрать свободный TCP/UDP-порт.".into())
}

static PROBE_PORTS: std::sync::Mutex<Vec<u16>> = std::sync::Mutex::new(Vec::new());

struct ProbePort(u16);

impl ProbePort {
    fn reserve(excluded: &[u16]) -> Result<Self> {
        let mut reserved = PROBE_PORTS
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let unavailable = [reserved.as_slice(), excluded].concat();
        let port = free_port(&unavailable)?;
        reserved.push(port);
        Ok(Self(port))
    }
}

impl Drop for ProbePort {
    fn drop(&mut self) {
        let mut reserved = PROBE_PORTS
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        reserved.retain(|port| *port != self.0);
    }
}

struct ProbeDirectory(PathBuf);

impl ProbeDirectory {
    fn create(parent: &Path) -> Result<Self> {
        fs::create_dir_all(parent).map_err(|_| "Не удалось создать каталог замера.")?;
        let path = parent.join(format!("probe-{}", uuid::Uuid::new_v4()));
        fs::create_dir(&path).map_err(|_| "Не удалось создать изолированный каталог замера.")?;
        let owned = Self(path);
        service::protect_directory(&owned.0)
            .map_err(|_| "Не удалось защитить каталог замера.")?;
        Ok(owned)
    }
}
impl Drop for ProbeDirectory {
    fn drop(&mut self) {
        // Only this fresh, exclusively created child belongs to the trial.
        // On cancellation the host and job are dropped first; bundled cores may
        // still be closing handles (e.g. FlClash's cache.db). No shared data here.
        for _ in 0..10 {
            match fs::remove_dir_all(&self.0) {
                Ok(()) => break,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => break,
                Err(_) => std::thread::sleep(Duration::from_millis(10)),
            }
        }
    }
}

enum CoreApi {
    Zapret,
    FlClash(flclash::Monitor),
    Clash {
        client: reqwest::Client,
        base: String,
        secret: String,
    },
}

struct Session {
    privileged: Option<service::Lease>,
    children: Vec<Child>,
    concord_process: Option<concord::Process>,
    job: Option<Job>,
    paths: Vec<PathBuf>,
    readers: Vec<JoinHandle<()>>,
    proxy: Option<Proxy>,
    api: Option<CoreApi>,
    started: Option<Instant>,
    http_check_proxy: watch::Sender<Option<u16>>,
    state: CoreState,
}
impl Session {
    fn new(directory: &Path, probe: bool) -> Self {
        Self {
            privileged: None,
            children: Vec::new(),
            concord_process: None,
            job: None,
            paths: Vec::new(),
            readers: Vec::new(),
            proxy: (!probe).then(|| Proxy::new(directory)),
            api: None,
            started: None,
            http_check_proxy: watch::channel(None).0,
            state: CoreState::default(),
        }
    }
    async fn stop(&mut self) -> Result<()> {
        self.http_check_proxy.send_replace(None);
        if let Some(lease) = self.privileged.take() {
            lease.stop().await;
        }
        if let Some(CoreApi::FlClash(core)) = self.api.take() {
            core.stop().await;
            if let Some(child) = self.children.last_mut() {
                let _ = tokio::time::timeout(Duration::from_secs(2), child.wait()).await;
            }
        }
        self.job.take();
        self.concord_process.take();
        for child in &mut self.children {
            let _ = child.kill().await;
            let _ = child.wait().await;
        }
        self.children.clear();
        for task in self.readers.drain(..) {
            task.abort();
            let _ = task.await;
        }
        let restore = self.proxy.as_mut().map(|p| p.restore()).transpose();
        for path in self.paths.drain(..) {
            let _ = fs::remove_file(path);
        }
        self.started = None;
        restore?;
        self.state = CoreState::default();
        Ok(())
    }
    async fn spawn(
        &mut self,
        exe: &Path,
        args: &[&str],
        log: &Log,
    ) -> Result<Option<watch::Receiver<Option<&'static str>>>> {
        let carrier = exe
            .file_name()
            .is_some_and(|name| name == qwdtt::WINDOWS_CORE);
        let mut process = command(exe);
        process.args(args);
        self.spawn_command(process, carrier, log)
    }
    // Only the ordinary Go VPN cores are eligible. Do not modify the parent process
    // environment, unrelated helpers, or the user's own environment.
    async fn spawn_go(&mut self, exe: &Path, args: &[&str], log: &Log, memory: crate::models::CoreMemory)
        -> Result<Option<watch::Receiver<Option<&'static str>>>> {
        let mut process = command(exe);
        process.args(args);
        if let Some(mib) = memory.target_mib() {
            process.env("GOMEMLIMIT", format!("{mib}MiB"));
        }
        self.spawn_command(process, false, log)
    }
    fn spawn_command(
        &mut self,
        mut process: Command,
        carrier: bool,
        log: &Log,
    ) -> Result<Option<watch::Receiver<Option<&'static str>>>> {
        let (diagnostics, receiver) = if carrier {
            let (sender, receiver) = watch::channel(None);
            (Some(sender), Some(receiver))
        } else {
            (None, None)
        };
        let mut child = process
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .spawn()
            .map_err(|_| "Не удалось запустить процесс ядра.")?;
        self.job
            .as_ref()
            .ok_or("Job Object не создан.")?
            .assign(child.id().ok_or("Процесс ядра завершился.")?)?;
        if let Some(stdout) = child.stdout.take() {
            self.readers
                .push(read_core_output(stdout, log.clone(), diagnostics.clone()));
        }
        if let Some(stderr) = child.stderr.take() {
            self.readers
                .push(read_core_output(stderr, log.clone(), diagnostics));
        }
        self.children.push(child);
        Ok(receiver)
    }
    fn config(
        &mut self,
        directory: &Path,
        label: &str,
        value: &Value,
        log: &Log,
    ) -> Result<PathBuf> {
        let path = directory.join(format!("session-{label}-{}.json", uuid::Uuid::new_v4()));
        self.write_config(&path, value, log)?;
        Ok(path)
    }
    fn write_config(&mut self, path: &Path, value: &Value, log: &Log) -> Result<()> {
        log.lock()
            .unwrap_or_else(|e| e.into_inner())
            .register(value);
        atomic_write(path, value.to_string().as_bytes())?;
        self.paths.push(path.to_owned());
        Ok(())
    }
    fn alive(&mut self) -> bool {
        self.privileged.as_mut().is_none_or(service::Lease::alive)
            && self.concord_process.as_ref().is_none_or(concord::Process::alive)
            && self.children.iter_mut().all(|c| matches!(c.try_wait(), Ok(None)))
    }
    async fn traffic(&mut self) -> Result<Stats> {
        if !self.alive() {
            return Err("Ядро аварийно завершилось. Соединение остановлено.".into());
        }
        let (upload, download) = match self.api.as_mut().ok_or("API ядра недоступен.")?
        {
            CoreApi::Zapret => (0, 0),
            CoreApi::FlClash(core) => core.poll().await?.unwrap_or((
                self.state.stats.upload,
                self.state.stats.download,
            )),
            CoreApi::Clash {
                client,
                base,
                secret,
            } => {
                let response = client
                    .get(format!("{base}/connections"))
                    .bearer_auth(secret)
                    .timeout(Duration::from_secs(2))
                    .send()
                    .await
                    .and_then(reqwest::Response::error_for_status)
                    .map_err(|_| "Потеряна связь с ядром. Соединение остановлено.")?;
                let value: Value = response
                    .json()
                    .await
                    .map_err(|_| "Некорректная статистика ядра.")?;
                (
                    value["uploadTotal"]
                        .as_u64()
                        .ok_or("Некорректная статистика ядра.")?,
                    value["downloadTotal"]
                        .as_u64()
                        .ok_or("Некорректная статистика ядра.")?,
                )
            }
        };
        Ok(Stats {
            upload,
            download,
            duration: self.started.map_or(0, |time| time.elapsed().as_secs()),
        })
    }
}

fn read_core_output(
    stream: impl AsyncRead + Send + Unpin + 'static,
    log: Log,
    diagnostics: Option<watch::Sender<Option<&'static str>>>,
) -> JoinHandle<()> {
    tokio::spawn(async move {
        let mut lines = BufReader::new(stream).lines();
        let mut stages = Vec::new();
        while let Ok(Some(line)) = lines.next_line().await {
            if let Some(sender) = &diagnostics {
                if let Some(error) = qwdtt::startup_error(&line) {
                    sender.send_if_modified(|previous| {
                        if previous.is_some() {
                            return false;
                        }
                        *previous = Some(error);
                        true
                    });
                }
                if let Some(stage) = qwdtt::startup_stage(&line) {
                    if !stages.contains(&stage) {
                        stages.push(stage);
                        log.lock().unwrap_or_else(|e| e.into_inner()).add(stage);
                    }
                }
            } else {
                log.lock().unwrap_or_else(|e| e.into_inner()).add(&line);
            }
        }
    })
}
impl Drop for Session {
    fn drop(&mut self) {
        self.privileged.take();
        self.api.take();
        self.job.take();
        self.concord_process.take();
        for child in &mut self.children {
            let _ = child.start_kill();
        }
        for task in self.readers.drain(..) {
            task.abort();
        }
        if let Some(p) = self.proxy.as_mut() {
            let _ = p.restore();
        }
        for path in self.paths.drain(..) {
            let _ = fs::remove_file(path);
        }
    }
}
pub struct WindowsHost {
    directory: PathBuf,
    // Shared across isolated probe instances; never search their temporary paths for code.
    repository_root: PathBuf,
    concord_runtime: PathBuf,
    vk_profile_dir: PathBuf,
    assets: PathBuf,
    zapret: Option<zapret::Bundle>,
    zapret_probe: Mutex<()>,
    session: Mutex<Session>,
    log: Log,
    probe: bool,
    _instance: Option<NativeHandle>,
}
impl WindowsHost {
    /// An independent loopback proxy used by latency checks and integration tests.
    /// It never changes WinINET, registers URLs, or restores another session.
    pub fn isolated_probe(directory: PathBuf, assets: PathBuf, log: Log) -> Self {
        let vk_profile_dir = directory.join("qwdtt-vk-profile");
        Self::isolated_probe_with_vk_profile(
            directory.clone(), vk_profile_dir, directory.clone(), directory, assets, log,
        )
    }
    pub fn isolated_repository_probe(repository_root: PathBuf, assets: PathBuf, log: Log) -> Self {
        let runtime = repository_root.join("runtime");
        Self::isolated_probe_with_vk_profile(
            runtime.clone(), runtime.join("qwdtt-vk-profile"), repository_root, runtime, assets, log,
        )
    }
    fn isolated_probe_with_vk_profile(
        directory: PathBuf,
        vk_profile_dir: PathBuf,
        repository_root: PathBuf,
        concord_runtime: PathBuf,
        assets: PathBuf,
        log: Log,
    ) -> Self {
        Self {
            session: Mutex::new(Session::new(&directory, true)),
            directory,
            repository_root,
            concord_runtime,
            vk_profile_dir,
            zapret: None,
            zapret_probe: Mutex::new(()),
            assets,
            log,
            probe: true,
            _instance: None,
        }
    }
    pub async fn new(directory: PathBuf, assets: PathBuf, log: Log) -> Result<Self> {
        let instance = single_instance(&directory)?;
        let runtime = directory.join("runtime");
        fs::create_dir_all(&runtime).map_err(|_| "Не удалось создать каталог приложения.")?;
        restore_proxy(&runtime.join("proxy.dpapi"))?;
        if concord::remove_stale_homes(&runtime).is_err() {
            // Protected stale optional profiles are retried on the next launch.
            // A locked leftover must not prevent use of any other core.
            log.lock().unwrap_or_else(|e| e.into_inner())
                .add("Не удалось очистить один из старых сеансов Concord.");
        }
        match fs::remove_file(runtime.join("flclash/config.yaml")) {
            Ok(()) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => return Err("Не удалось удалить старую конфигурацию FlClashCore.".into()),
        }
        for path in fs::read_dir(&runtime)
            .map_err(|_| "Не удалось открыть каталог приложения.")?
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.file_name()
                    .is_some_and(|s| s.to_string_lossy().starts_with("session-"))
                    && p.extension().is_some_and(|s| s == "json")
            })
        {
            fs::remove_file(path).map_err(|_| "Не удалось удалить старую конфигурацию.")?;
        }
        if std::env::var_os("LUNARIS_DATA_DIR").is_none() && register_protocol(&directory).is_err()
        {
            log.lock()
                .unwrap_or_else(|e| e.into_inner())
                .add("Не удалось зарегистрировать ссылки lunaris://.");
        }
        Ok(Self {
            session: Mutex::new(Session::new(&runtime, false)),
            vk_profile_dir: runtime.join("qwdtt-vk-profile"),
            repository_root: directory,
            concord_runtime: runtime.clone(),
            directory: runtime,
            zapret: zapret::Bundle::load(&assets),
            zapret_probe: Mutex::new(()),
            assets,
            log,
            probe: false,
            _instance: Some(instance),
        })
    }
    fn executable(&self, s: &Settings) -> PathBuf {
        let path = if s.core == "mihomo" {
            &s.mihomo_path
        } else {
            &s.core_path
        };
        if path.is_empty() {
            self.assets.join("core").join(if s.core == "mihomo" {
                "mihomo.exe"
            } else {
                "sing-box.exe"
            })
        } else {
            PathBuf::from(path)
        }
    }
    async fn start_flclash(
        &self,
        session: &mut Session,
        exe: &Path,
        profile: &Profile,
        settings: &Settings,
        hosts: Option<&Value>,
    ) -> Result<()> {
        let home = if self.probe {
            self.directory.clone()
        } else {
            self.directory.join("flclash")
        };
        if !self.probe {
            restrict(&home)?;
        }
        let mut config = config::mihomo(profile, settings, "", hosts)?;
        uplink::bind(&mut config, profile, hosts);
        if let Some(map) = config.as_object_mut() {
            map.remove("external-controller");
            map.remove("secret");
        }
        session.write_config(&home.join("config.yaml"), &config, &self.log)?;
        let address = format!(r"\\.\pipe\LunarisCore-{}", uuid::Uuid::new_v4());
        let pipe = ServerOptions::new()
            .first_pipe_instance(true)
            .reject_remote_clients(true)
            .create(&address)
            .map_err(|_| "Не удалось создать именованный канал FlClashCore.")?;
        session.spawn_go(exe, &[&address], &self.log, settings.core_memory).await?;
        let pid = session
            .children
            .last()
            .and_then(Child::id)
            .ok_or("FlClashCore завершился.")?;
        let mut core = flclash::Core::accept(pipe, pid, self.log.clone()).await?;
        core.start(&home, &settings.probe_url).await?;
        wait_for_flclash_port(session, settings.mixed_port).await?;
        if !self.probe && settings.verify_connection {
            if let Err(error) = core.check(&settings.probe_url).await {
                core.stop().await;
                return Err(error);
            }
        }
        session.api = Some(CoreApi::FlClash(flclash::Monitor::Ready(core)));
        Ok(())
    }

    fn qwdtt_vk_profile_dir(&self) -> PathBuf {
        self.vk_profile_dir.clone()
    }

    fn log_qwdtt(&self, message: &str) {
        self.log.lock().unwrap_or_else(|e| e.into_inner()).add(message);
    }

    async fn start_qwdtt(
        &self,
        session: &mut Session,
        profile: &Profile,
        settings: &Settings,
    ) -> Result<Value> {
        let exe = self.assets.join("core").join(qwdtt::WINDOWS_CORE);
        if !exe.is_file() {
            return Err("Ядро qWDTT отсутствует в комплекте приложения.".into());
        }
        let socks = ProbePort::reserve(&[settings.mixed_port, settings.api_port])?;
        let socks_port = socks.0;
        let udp_port = std::net::UdpSocket::bind(("127.0.0.1", 0))
            .and_then(|socket| socket.local_addr())
            .map_err(|_| "Не удалось выделить UDP-порт для qWDTT.")?
            .port();
        let password = secret();
        let mut config = qwdtt::bridge(profile, settings, &password)?;
        config["probe_only"] = json!(self.probe);
        config["listen"] = json!(format!("127.0.0.1:{udp_port}"));
        config["socks"] = json!(format!("127.0.0.1:{socks_port}"));
        let auth = qwdtt::auth_mode(profile, settings);
        if auth == "account" {
            config["vk_profile_dir"] = json!(self.qwdtt_vk_profile_dir().to_string_lossy());
        }
        let path = session.config(&self.directory, "qwdtt", &config, &self.log)?;
        if !self.probe {
            self.log_qwdtt(match auth {
                "teams" => "qWDTT: запускаем ядро с гостевым входом через VK Teams.",
                "account" => "qWDTT: запускаем ядро с входом через аккаунт VK.",
                _ => "qWDTT: запускаем ядро с анонимным входом в звонок VK.",
            });
        }
        let mut diagnostics = session
            .spawn(&exe, &["-config", &path.to_string_lossy()], &self.log)
            .await?
            .ok_or("Не удалось отследить запуск qWDTT.")?;
        let startup_timeout = if auth == "account" && !self.probe {
            Duration::from_secs(310)
        } else {
            qwdtt::STARTUP_TIMEOUT
        };
        let deadline = Instant::now() + startup_timeout;
        loop {
            if let Some(error) = *diagnostics.borrow() {
                return Err(error.into());
            }
            if !session.alive() {
                let _ =
                    tokio::time::timeout(Duration::from_millis(150), diagnostics.changed()).await;
                return Err(diagnostics.borrow().unwrap_or(
                    "Ядро qWDTT завершилось при подключении. Проверьте профиль и хеши VK-звонков.",
                ).into());
            }
            if local_port_ready(socks_port).await {
                let _ = fs::remove_file(&path);
                if !self.probe {
                    self.log_qwdtt("qWDTT: получена конфигурация туннеля, локальный прокси готов.");
                }
                return Ok(config::sidecar(socks_port, &password));
            }
            if Instant::now() >= deadline {
                return Err(format!(
                    "qWDTT не получил конфигурацию туннеля за {} секунд. Проверьте адрес сервера и хеши VK-звонков.",
                    startup_timeout.as_secs()
                ));
            }
            tokio::time::sleep(Duration::from_millis(75)).await;
        }
    }

    async fn start_zapret(&self, session: &mut Session, profile: &Profile) -> Result<()> {
        let bundle = self
            .zapret
            .as_ref()
            .ok_or("Ядро zapret 2 отсутствует в комплекте приложения.")?;
        bundle.args(profile)?;
        let strategy = profile.outbound["strategy"]
            .as_str()
            .ok_or("Не выбрана стратегия zapret 2.")?;
        session.privileged =
            Some(service::zapret(&self.assets, strategy, session.proxy.is_some()).await?);
        session.api = Some(CoreApi::Zapret);
        Ok(())
    }

    fn connected(&self, session: &mut Session, settings: &Settings) -> Result<CoreState> {
        if settings.mode == "proxy" {
            if let Some(proxy) = session.proxy.as_mut() {
                proxy.apply(settings.mixed_port)?;
            }
        }
        session.started = Some(Instant::now());
        session
            .http_check_proxy
            .send_replace(Some(settings.mixed_port));
        session.state = CoreState {
            status: "connected".into(),
            ..Default::default()
        };
        Ok(session.state.clone())
    }
    async fn start(
        &self,
        session: &mut Session,
        p: &Profile,
        settings: &Settings,
    ) -> Result<CoreState> {
        settings.validate()?;
        if settings.core == "concord" {
            return self.start_concord(session, p, settings).await;
        }
        if p.protocol() == zapret::SOURCE {
            self.start_zapret(session, p).await?;
            if settings.verify_connection
                && latency::direct_get(&settings.probe_url, settings.server_timeout())
                    .await
                    .milliseconds
                    .is_none()
            {
                return Err("Стратегия zapret 2 не прошла проверку HTTPS.".into());
            }
            session.started = Some(Instant::now());
            session.state.status = "connected".into();
            return Ok(session.state.clone());
        }
        let connection_settings = settings;
        let mut settings = settings.clone();
        let qwdtt = p.protocol() == "qwdtt";
        if qwdtt {
            settings.core = "sing-box".into();
            if !self.probe {
                self.log_qwdtt("qWDTT: проверяем настройки и готовим подключение.");
            }
        }
        if p.xray_grpc() && settings.core == "mihomo" {
            settings.core = "sing-box".into();
            self.log.lock().unwrap_or_else(|e|e.into_inner()).add("gRPC mode=multi или authority требует Xray; для этого соединения используется sing-box / Xray.");
        }
        let s = &settings;
        let mihomo = s.core == "mihomo";
        let flclash = mihomo && s.mihomo_path.is_empty();
        let exe = match s.core.as_str() {
            "mihomo" if flclash => self.assets.join("core/FlClashCore.exe"),
            _ => self.executable(s),
        };
        if !exe.is_file() {
            return Err(
                "Ядро не найдено. Проверьте комплект приложения или путь в настройках.".into(),
            );
        }
        let a = std::net::TcpListener::bind(("127.0.0.1", s.mixed_port))
            .map_err(|_| "Локальный порт занят. Измените порты в настройках.")?;
        if !flclash {
            std::net::TcpListener::bind(("127.0.0.1", s.api_port))
                .map_err(|_| "Локальный порт управления занят.")?;
        }
        drop(a);
        let bootstrap = async {
            if s.mode == "tun" && !qwdtt {
                resolve(p, s, &self.log).await.map(Some)
            } else {
                Ok(None)
            }
        };
        // Version checks need no profile data. Finish both before writing the config.
        let (_, hosts) = tokio::try_join!(
            check_core_version(&exe, &s.core, flclash, &self.log),
            bootstrap
        )?;
        // The adapter runs separately. Keep the original mode for WinINET and
        // bootstrap resolution, but never start a second TUN in a user core.
        settings.mode = "proxy".into();
        let s = &settings;
        restrict(&self.directory)?;
        session.job = Some(Job::new()?);
        if flclash {
            self.start_flclash(session, &exe, p, s, hosts.as_ref())
                .await?;
            return self.connected(session, connection_settings);
        }
        let secret = secret();
        let mut config = if mihomo {
            config::mihomo(p, s, &secret, hosts.as_ref())?
        } else {
            let sidecar = if qwdtt {
                let sidecar = self.start_qwdtt(session, p, s).await?;
                if !self.probe {
                    self.log_qwdtt("qWDTT: подключаем локальный прокси к sing-box.");
                }
                Some(sidecar)
            } else if let Some(mut config) =
                config::xray_for_sing_box(p, &secret, s, hosts.as_ref())?
            {
                uplink::bind(&mut config, p, hosts.as_ref());
                let reserved = ProbePort::reserve(&[s.mixed_port, s.api_port])?;
                let port = reserved.0;
                config["inbounds"][0]["port"] = json!(port);
                let adjacent = exe.parent().unwrap_or(&self.assets).join("xray.exe");
                let xray = if adjacent.is_file() {
                    adjacent
                } else {
                    self.assets.join("core/xray.exe")
                };
                check_xray(&xray, &self.log).await?;
                let password = secret.clone();
                let path = session.config(&self.directory, "xray", &config, &self.log)?;
                let path = path.to_string_lossy().to_string();
                checked(&xray, &["run", "-test", "-c", &path], &self.log).await?;
                session
                    .spawn_go(&xray, &["run", "-c", &path], &self.log, s.core_memory)
                    .await?;
                let deadline = Instant::now() + Duration::from_secs(10);
                loop {
                    if !session.alive() {
                        return Err("Xray завершился во время запуска.".into());
                    }
                    if local_port_ready(port).await {
                        break;
                    }
                    if Instant::now() > deadline {
                        return Err("Xray не открыл локальный порт.".into());
                    }
                    tokio::time::sleep(Duration::from_millis(25)).await;
                }
                Some(config::sidecar(port, &password))
            } else {
                None
            };
            config::sing_box(p, s, &secret, false, sidecar, hosts.as_ref())?
        };
        uplink::bind(&mut config, p, hosts.as_ref());
        let path = session.config(&self.directory, "main", &config, &self.log)?;
        let path = path.to_string_lossy().to_string();
        let directory = self.directory.to_string_lossy().to_string();
        if mihomo {
            checked(&exe, &["-t", "-d", &directory, "-f", &path], &self.log).await?;
            session
                .spawn_go(&exe, &["-d", &directory, "-f", &path], &self.log, s.core_memory)
                .await?;
        } else {
            checked(&exe, &["check", "-c", &path], &self.log).await?;
            session
                .spawn_go(&exe, &["run", "-c", &path], &self.log, s.core_memory)
                .await?;
        }
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(15))
            .build()
            .map_err(|_| "Не удалось открыть API ядра.")?;
        let api = format!("http://127.0.0.1:{}", s.api_port);
        let deadline = Instant::now() + Duration::from_secs(12);
        let mut attempt = Duration::from_millis(50);
        loop {
            if !session.alive() {
                return Err("Ядро завершилось во время запуска. Проверьте журнал.".into());
            }
            let ready = client
                .get(format!("{api}/version"))
                .bearer_auth(&secret)
                .timeout(attempt)
                .send()
                .await
                .is_ok_and(|r| r.status().is_success());
            if ready && local_port_ready(s.mixed_port).await {
                break;
            }
            if Instant::now() > deadline {
                return Err(
                    "Ядро не подтвердило запуск API управления и локального прокси.".into(),
                );
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
            attempt = (attempt * 2).min(Duration::from_secs(1));
        }
        if !self.probe && s.verify_connection {
            if qwdtt {
                self.log_qwdtt("qWDTT: проверяем HTTPS через туннель.");
            }
            let response = client
                .get(format!("{api}/proxies/proxy/delay"))
                .bearer_auth(&secret)
                .timeout(s.server_timeout() + Duration::from_secs(1))
                .query(&[("url", s.probe_url.as_str()), ("timeout", &s.server_timeout().as_millis().to_string())])
                .send()
                .await
                .map_err(|_| "Сервер не прошёл проверку HTTPS через ядро.")?;
            if !response.status().is_success()
                || response
                    .json::<Value>()
                    .await
                    .ok()
                    .and_then(|v| v["delay"].as_f64())
                    .is_none()
            {
                return Err(
                    "Сервер не прошёл проверку HTTPS через ядро. Подключение не подтверждено."
                        .into(),
                );
            }
        }
        session.api = Some(CoreApi::Clash {
            client,
            base: api,
            secret,
        });
        let state = self.connected(session, connection_settings)?;
        if qwdtt && !self.probe {
            self.log_qwdtt("qWDTT: подключение установлено.");
        }
        Ok(state)
    }
}

async fn wait_for_flclash_port(session: &mut Session, port: u16) -> Result<()> {
    let deadline = Instant::now() + Duration::from_secs(3);
    while session.alive() {
        if local_port_ready(port).await {
            return Ok(());
        }
        if Instant::now() >= deadline {
            return Err("FlClashCore не открыл локальный прокси.".into());
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
    Err("FlClashCore завершился во время запуска.".into())
}

// A loopback connect started before bind can linger on Windows even after
// the listener is ready. Retry with a fresh socket under the caller's deadline.
async fn local_port_ready(port: u16) -> bool {
    matches!(
        tokio::time::timeout(
            Duration::from_millis(60),
            tokio::net::TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, port)),
        )
        .await,
        Ok(Ok(_))
    )
}

async fn check_core_version(exe: &Path, core: &str, flclash: bool, log: &Log) -> Result<()> {
    let valid = match core {
        "mihomo" if flclash => return Ok(()),
        "mihomo" => checked(exe, &["-v"], log)
            .await?
            .starts_with(&format!("Mihomo Meta v{} ", crate::MIHOMO)),
        _ => checked(exe, &["version"], log)
            .await?
            .replace("\r\n", "\n")
            .contains(&format!("sing-box version {}\n", crate::SING_BOX)),
    };
    if !valid {
        return Err("Версия ядра не совпадает с проверенным комплектом приложения.".into());
    }
    Ok(())
}

async fn check_xray(exe: &Path, log: &Log) -> Result<()> {
    let version = checked(exe, &["version"], log).await?;
    if !version.starts_with(&format!("Xray {} ", crate::XRAY)) {
        return Err(format!(
            "Нужен Xray {} из проверенного комплекта ядер.",
            crate::XRAY
        ));
    }
    Ok(())
}

#[cfg(test)]
#[tokio::test]
async fn flclash_waits_for_a_delayed_listener() {
    let mut session = Session::new(Path::new("."), true);
    let port = free_port(&[]).unwrap();
    let (ready, _listener) = tokio::join!(wait_for_flclash_port(&mut session, port), async {
        tokio::time::sleep(Duration::from_millis(150)).await;
        std::net::TcpListener::bind(("127.0.0.1", port)).unwrap()
    });
    ready.unwrap();
}

#[cfg(test)]
mod http_check_tests {
    use super::*;
    use crate::latency::check_site_urls;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
    };

    #[tokio::test]
    async fn sites_follow_redirects_through_socks_and_time_successful_responses() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let proxy = tokio::spawn(async move {
            for _ in 0..5 {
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
                assert_eq!(socket.read_u16().await.unwrap(), 80);
                socket
                    .write_all(&[5, 0, 0, 1, 127, 0, 0, 1, 0, 80])
                    .await
                    .unwrap();

                let mut input = BufReader::new(&mut socket);
                let mut line = String::new();
                input.read_line(&mut line).await.unwrap();
                let redirected = line == "GET /final HTTP/1.1\r\n";
                assert!(redirected || line == "GET / HTTP/1.1\r\n");
                loop {
                    line.clear();
                    if input.read_line(&mut line).await.unwrap() == 0 || line == "\r\n" {
                        break;
                    }
                }
                let response = match host.as_slice() {
                    b"yandex.ru" if !redirected => "301 Moved Permanently\r\nLocation: /final",
                    b"yandex.ru" => "204 No Content",
                    b"youtube.com" => "403 Forbidden",
                    b"google.com" => "200 OK",
                    b"github.com" => continue,
                    other => panic!("Unexpected request to {other:?}"),
                };
                socket
                    .write_all(
                        format!(
                            "HTTP/1.1 {response}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        )
                        .as_bytes(),
                    )
                    .await
                    .unwrap();
            }
        });
        let results = check_site_urls(
            Some(port),
            &[
                ("yandex.ru", "http://yandex.ru/"),
                ("youtube.com", "http://youtube.com/"),
                ("google.com", "http://google.com/"),
                ("github.com", "http://github.com/"),
            ],
        )
        .await
        .unwrap();
        assert_eq!(results[0]["domain"], "yandex.ru");
        assert_eq!(results[0]["status"], 204);
        assert!(results[0]["milliseconds"].as_f64().unwrap() >= 0.);
        assert_eq!(results[1], json!({"domain":"youtube.com","status":403}));
        assert_eq!(results[2]["status"], 200);
        assert!(results[2]["milliseconds"].as_f64().unwrap() >= 0.);
        assert_eq!(
            results[3],
            json!({"domain":"github.com","error":"unreachable"})
        );
        proxy.await.unwrap();
    }

    #[tokio::test]
    async fn sites_time_the_response_headers_without_a_proxy() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/", listener.local_addr().unwrap());
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut request = BufReader::new(&mut socket);
            let mut line = String::new();
            request.read_line(&mut line).await.unwrap();
            assert_eq!(line, "GET / HTTP/1.1\r\n");
            loop {
                line.clear();
                if request.read_line(&mut line).await.unwrap() == 0 || line == "\r\n" {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
            socket
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n")
                .await
                .unwrap();
            // Leave the body unfinished until the check returns.
            socket.read_u8().await.ok();
        });
        let results = check_site_urls(None, &[("local", &url)]).await.unwrap();
        assert_eq!(results[0]["status"], 200);
        assert!(results[0]["milliseconds"].as_f64().unwrap() >= 25.);
        server.abort();
    }
}

#[cfg(test)]
mod settings_reset_host_tests {
    use super::*;
    #[tokio::test]
    async fn reset_guard_is_passive_even_when_active_session_has_no_stats_api() {
        let tmp = tempfile::tempdir().unwrap();
        let host = WindowsHost::isolated_probe(tmp.path().into(), tmp.path().into(), Default::default());
        assert!(host.idle_for_settings_reset().await.unwrap());
        {
            let mut s = host.session.lock().await;
            s.state.status = "connected".into();
            assert!(s.api.is_none());
            assert!(!host.idle_for_settings_reset().await.unwrap(), "held session lock must not block");
        }
        assert!(!host.idle_for_settings_reset().await.unwrap());
        assert_eq!(host.session.lock().await.state.status, "connected",
                   "no traffic polling, stop, or error transition");
        {
            let mut s = host.session.lock().await;
            s.state.status = "disconnected".into();
            s.started = Some(Instant::now());
        }
        assert!(!host.idle_for_settings_reset().await.unwrap(), "owned resource is not idle");
    }
}

#[async_trait]
impl Host for WindowsHost {
    async fn bundled_core_directory(&self) -> Option<PathBuf> { Some(self.assets.join("core")) }
    async fn core_version_proxy(&self) -> std::result::Result<Option<u16>, ()> {
        let session = self.session.lock().await;
        let port = *session.http_check_proxy.borrow();
        if matches!(port, Some(0)) || (port.is_none() && session.proxy.is_some()) { return Err(()); }
        Ok(port)
    }
    async fn prepare_zapret_selection(&self) -> Result<()> {
        service::prepare(&self.assets, true).await.map(|_| ())
    }
    fn builtin_profiles(&self) -> Vec<Profile> {
        self.zapret
            .as_ref()
            .map_or_else(Vec::new, zapret::Bundle::profiles)
    }
    async fn encrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        dpapi(data, false)
    }
    async fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        dpapi(data, true)
    }
    async fn diagnostic(&self, check: latency::Diagnostic<'_>) -> Result<Value> {
        let (port, mut connection, check) = {
            let session = self.session.lock().await;
            // zapret works on direct traffic and has no local SOCKS listener.
            let check = match check {
                latency::Diagnostic::Ip { connected: true } if matches!(session.api, Some(CoreApi::Zapret)) =>
                    latency::Diagnostic::Ip { connected: false },
                other => other,
            };
            let mut connection = session.http_check_proxy.subscribe();
            let port = *connection.borrow_and_update();
            (port, connection, check)
        };
        tokio::select! {
            biased;
            _ = connection.changed() => Err("Подключение изменилось во время проверки.".into()),
            results = check.run(port) => results,
        }
    }
    async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
        let _probe = self.zapret_probe.lock().await;
        let mut session = self.session.lock().await;
        session.stop().await?;
        let start = async {
            if s.mode != "tun" || p.protocol() == zapret::SOURCE {
                return self.start(&mut session, p, s).await;
            }
            s.validate()?;
            // When the optional core is selected verify and start it before even
            // requesting the adapter. Missing/tampered packages must not prompt for UAC.
            let prepared = if s.core == "concord" {
                None
            } else {
                Some(service::prepare(&self.assets, !self.probe).await?)
            };
            // Keep subscription data, custom executables and core APIs unprivileged.
            // The service only routes the adapter to this session's local SOCKS port.
            let state = self.start(&mut session, p, s).await?;
            let pid = match prepared {
                Some(pid) => pid,
                None => service::prepare(&self.assets, !self.probe).await?,
            };
            session.privileged = Some(service::tunnel(
                pid, s, &session.children, session.concord_process.as_ref(), p.protocol() == "qwdtt",
            ).await?);
            Ok(state)
        };
        let result = if p.protocol() == "qwdtt" {
            let timeout = if qwdtt::auth_mode(p, s) == "account" {
                Duration::from_secs(340)
            } else {
                qwdtt::STARTUP_TIMEOUT + Duration::from_secs(45)
            };
            tokio::time::timeout(timeout, start)
                .await
                .unwrap_or_else(|_| Err("Истекло время запуска подключения qWDTT.".into()))
        } else {
            start.await
        };
        match result {
            Ok(s) => Ok(s),
            Err(e) => {
                let cleanup = session.stop().await;
                session.state = CoreState {
                    status: "error".into(),
                    error: Some(cleanup.err().unwrap_or(e)),
                    stats: Default::default(),
                };
                Err(session.state.error.clone().unwrap())
            }
        }
    }
    async fn disconnect(&self) -> Result<CoreState> {
        let mut session = self.session.lock().await;
        session.stop().await?;
        Ok(session.state.clone())
    }
    async fn idle_for_settings_reset(&self) -> Result<bool> {
        // Unlike snapshot(), this never samples traffic or calls stop() when a
        // core fails. A busy session is not an invitation to tear anything down.
        let Ok(session) = self.session.try_lock() else { return Ok(false); };
        Ok(session.state.status == "disconnected" && session.privileged.is_none()
            && session.children.is_empty() && session.concord_process.is_none() && session.job.is_none() && session.api.is_none()
            && session.started.is_none() && session.readers.is_empty() && session.paths.is_empty()
            && session.proxy.as_ref().is_none_or(|p| p.guardian.is_none()))
    }
    async fn snapshot(&self) -> Result<CoreState> {
        let mut session = self.session.lock().await;
        if session.state.status == "connected" {
            match session.traffic().await {
                Ok(stats) => session.state.stats = stats,
                Err(e) => {
                    let cleanup = session.stop().await;
                    session.state = CoreState {
                        status: "error".into(),
                        error: Some(cleanup.err().unwrap_or(e)),
                        stats: Default::default(),
                    };
                }
            }
        }
        Ok(session.state.clone())
    }
    async fn subscription_device_model(&self) -> String {
        // SMBIOS product/manufacturer description, not the user-assigned Windows machine name.
        // No machine GUID, username, serial or UUID is read here.
        let bios = RegKey::predef(HKEY_LOCAL_MACHINE)
            .open_subkey_with_flags(r"HARDWARE\DESCRIPTION\System\BIOS", KEY_READ);
        let Ok(bios) = bios else { return "Windows PC".into(); };
        let manufacturer: String = bios.get_value("SystemManufacturer").unwrap_or_default();
        let model: String = bios.get_value("SystemProductName").unwrap_or_default();
        crate::subscriptions::device_model_name(&manufacturer, &model, "Windows PC")
    }
    async fn physical_network(&self) -> Option<u64> {
        tokio::task::spawn_blocking(uplink::network_id).await.ok().flatten()
    }
    async fn startup_network_available(&self) -> bool {
        // This is a local OS status query, not an outbound connectivity request.
        let mut flags = 0u32;
        unsafe { windows_sys::Win32::Networking::WinInet::InternetGetConnectedState(&mut flags, 0) != 0 }
    }
    async fn take_import_link(&self) -> Result<Value> {
        let directory = self.directory.parent().unwrap_or(&self.directory);
        take_import_link(directory)
    }
    async fn open_update_url(&self, url: &str) -> Result<()> {
        crate::updates::validate_download_url(url)?;
        let url = wide(url);
        let result = unsafe {
            windows_sys::Win32::UI::Shell::ShellExecuteW(
                std::ptr::null_mut(),
                wide("open").as_ptr(),
                url.as_ptr(),
                std::ptr::null(),
                std::ptr::null(),
                windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL,
            )
        };
        if result as isize <= 32 {
            return Err("Не удалось открыть браузер для скачивания обновления.".into());
        }
        Ok(())
    }
    async fn qwdtt_vk_status(&self) -> Result<Value> {
        let marker = self.qwdtt_vk_profile_dir().join("lunaris_vk_session.json");
        Ok(json!({"logged_in": marker.is_file()}))
    }
    async fn qwdtt_vk_login(&self) -> Result<Value> {
        let exe = self.assets.join("core").join(qwdtt::WINDOWS_CORE);
        if !exe.is_file() {
            return Err("Ядро qWDTT отсутствует в комплекте приложения.".into());
        }
        let profile_dir = self.qwdtt_vk_profile_dir();
        let _ = fs::create_dir_all(&profile_dir);
        let mut command = Command::new(&exe);
        command
            .arg("-lunaris-vk-login")
            .arg(&profile_dir)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::piped())
            .creation_flags(CREATE_NO_WINDOW)
            .kill_on_drop(true);
        let child = command
            .spawn()
            .map_err(|_| "Не удалось запустить окно входа VK.")?;
        let output = tokio::time::timeout(Duration::from_secs(315), child.wait_with_output()).await;
        match output {
            Ok(Ok(out)) if out.status.success() => Ok(json!({"logged_in": true})),
            Ok(Ok(out)) => {
                let stderr = String::from_utf8_lossy(&out.stderr);
                if stderr.contains("flag provided but not defined") {
                    Err("Установлена устаревшая версия ядра qWDTT. Пересоберите ядро qWDTT.".into())
                } else if stderr.contains("LUNARIS_VK_LOGIN_ERROR browser_unavailable") {
                    Err("Не найден поддерживаемый браузер (Firefox, Edge или Chrome) для входа в VK.".into())
                } else if stderr.contains("LUNARIS_VK_LOGIN_ERROR timeout") {
                    Err("Истекло время ожидания входа в аккаунт VK.".into())
                } else {
                    Err("Вход в аккаунт VK не выполнен или отменён.".into())
                }
            }
            Ok(Err(_)) => Err("Не удалось завершить вход в аккаунт VK.".into()),
            Err(_) => Err("Истекло время ожидания входа в аккаунт VK.".into()),
        }
    }
    async fn qwdtt_vk_logout(&self) -> Result<Value> {
        let profile_dir = self.qwdtt_vk_profile_dir();
        if profile_dir.exists() {
            let _ = fs::remove_dir_all(&profile_dir);
        }
        Ok(json!({"logged_in": false}))
    }
    async fn probe_active(&self, settings: &Settings, proxy_only: bool) -> Latency {
        let (mut connection, zapret_active) = {
            let session = self.session.lock().await;
            (
                session.http_check_proxy.subscribe(),
                matches!(session.api, Some(CoreApi::Zapret)),
            )
        };
        if zapret_active && proxy_only {
            return Latency::error("Нет активного маршрута через прокси");
        }
        if zapret_active {
            return tokio::select! {
                biased;
                _ = connection.changed() => Latency::error("Подключение изменилось во время проверки"),
                result = latency::direct_get(&settings.probe_url, settings.server_timeout()) => result,
            };
        }
        let port = *connection.borrow_and_update();
        let Some(port) = port else {
            return Latency::error("VPN уже отключён");
        };
        let proxy_url = format!("http://127.0.0.1:{port}");
        tokio::select! {
            biased;
            _ = connection.changed() => Latency::error("Подключение изменилось во время проверки"),
            result = latency::proxy_get(&settings.probe_url, &proxy_url, None, settings.server_timeout()) => result,
        }
    }
    fn probe_many<'a>(
        &'a self,
        profiles: Vec<(String, Profile)>,
        settings: &'a Settings,
    ) -> BoxStream<'a, (String, Latency)> {
        let (local, remote): (Vec<_>, Vec<_>) = profiles
            .into_iter()
            .partition(|(_, profile)| profile.protocol() == zapret::SOURCE);
        // Each probe starts a native core, sometimes also an Xray sidecar.
        let concurrency = settings.core_memory.launch_probe_width();
        let measure = move |(key, profile)| async move { (key, self.probe(&profile, settings).await) };
        // WinDivert handles system traffic, so test strategies one at a time after the remote checks.
        stream::iter(remote)
            .map(measure)
            .buffer_unordered(concurrency)
            .chain(stream::iter(local).then(measure))
            .boxed()
    }
    async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
        if s.core == "concord" && !matches!(p.protocol(), "vless" | "trojan" | "hysteria2") {
            return Latency::error("Для этого типа сервера Concord не поддерживается");
        }
        if p.protocol() == zapret::SOURCE {
            let _probe = self.zapret_probe.lock().await;
            if self.session.lock().await.state.status == "connected" {
                return Latency::error("Отключите текущее подключение");
            }
            let mut probe = Session::new(&self.directory, true);
            let result = match self.start_zapret(&mut probe, p).await {
                Ok(()) => latency::direct_get(&s.probe_url, s.server_timeout()).await,
                Err(error) => Latency::error(&error),
            };
            let _ = probe.stop().await;
            return result;
        }
        let directory = match ProbeDirectory::create(&self.directory) {
            Ok(dir) => dir,
            Err(error) => return Latency::error(&error),
        };
        let mut settings = s.clone();
        settings.mode = "proxy".into();
        settings.bypass_russian_domains = false;
        settings.bypass_domains.clear();
        let Ok(mixed) = ProbePort::reserve(&[]) else {
            return Latency::error("Нет свободного порта");
        };
        settings.mixed_port = mixed.0;
        let Ok(api) = ProbePort::reserve(&[]) else {
            return Latency::error("Нет свободного порта");
        };
        settings.api_port = api.0;
        let host = WindowsHost::isolated_probe_with_vk_profile(
            directory.0.clone(),
            self.qwdtt_vk_profile_dir(),
            self.repository_root.clone(),
            self.concord_runtime.clone(),
            self.assets.clone(),
            Arc::new(std::sync::Mutex::new(Default::default())),
        );
        let timeout = Duration::from_secs(if p.protocol() == "qwdtt" { 140 } else { 30 }) + s.server_timeout();
        let result = tokio::time::timeout(timeout, async {
            host.connect(p, &settings).await?;
            Ok::<_, String>(latency::proxy(&settings).await)
        })
        .await;
        let _ = host.disconnect().await;
        match result {
            Ok(Ok(result)) => result,
            Ok(Err(error)) if p.protocol() == "qwdtt" || s.core == "concord" => Latency::error(&error),
            _ => Latency::error("Прокси сервера недоступен"),
        }
    }
}
async fn resolve(p: &Profile, s: &Settings, _log: &Log) -> Result<Value> {
    let name = p.outbound["server"]
        .as_str()
        .ok_or("Некорректный адрес сервера.")?;
    if name.parse::<std::net::IpAddr>().is_ok() {
        return Ok(json!({}));
    }
    Ok(json!({name:crate::bootstrap::resolve(name,&s.bootstrap_dns,s.ipv6).await?}))
}
fn register_protocol(_directory: &Path) -> Result<()> {
    let executable = std::env::current_exe().map_err(|_| "Не найден исполняемый файл.")?;
    let (key, _) = RegKey::predef(HKEY_CURRENT_USER)
        .create_subkey(r"Software\Classes\lunaris")
        .map_err(|_| "Не удалось зарегистрировать URL-протокол.")?;
    key.set_value("", &"URL:Lunaris client")
        .map_err(|_| "Не удалось зарегистрировать URL-протокол.")?;
    key.set_value("URL Protocol", &"")
        .map_err(|_| "Не удалось зарегистрировать URL-протокол.")?;
    let (action, _) = key
        .create_subkey(r"shell\open\command")
        .map_err(|_| "Не удалось зарегистрировать URL-протокол.")?;
    let command = format!("\"{}\" --import-link \"%1\"", executable.display());
    action
        .set_value("", &command)
        .map_err(|_| "Не удалось зарегистрировать URL-протокол.".into())
}
pub(crate) fn application_data_dir() -> PathBuf {
    if let Some(path) = std::env::var_os("LUNARIS_DATA_DIR") {
        return PathBuf::from(path);
    }
    let configured = RegKey::predef(HKEY_CURRENT_USER)
        .open_subkey(r"Software\LunarisClient")
        .and_then(|key| key.get_value::<String, _>("DataDirectory"))
        .ok()
        .map(PathBuf::from)
        .filter(|path| path.is_absolute());
    configured.unwrap_or_else(|| {
        PathBuf::from(std::env::var_os("LOCALAPPDATA").unwrap_or_default()).join("SeverVPN")
    })
}

pub fn import_from_args() -> bool {
    let args = std::env::args().collect::<Vec<_>>();
    if args.get(1).is_none_or(|v| v != "--import-link") {
        return false;
    }
    let Some(link) = args
        .get(2)
        .filter(|s| s.len() <= 25000 && s.to_lowercase().starts_with("lunaris://"))
    else {
        return true;
    };
    let directory = application_data_dir();
    let inbox = directory.join("imports");
    let save = || -> Result<()> {
        fs::create_dir_all(&inbox).map_err(|_| "Не удалось создать каталог импорта.")?;
        let name = format!(
            "{:020}-{}.link",
            (timestamp() * 1000.) as u64,
            uuid::Uuid::new_v4()
        );
        atomic_write(&inbox.join(name), &dpapi(link.as_bytes(), false)?)?;
        Ok(())
    };
    if save().is_err() {
        return true;
    }
    let mutex = unsafe { OpenMutexW(0x00100000, 0, wide("Local\\SeverVPN").as_ptr()) };
    if mutex.is_null() {
        if let Ok(exe) = std::env::current_exe() {
            use std::os::windows::process::CommandExt;
            let _ = std::process::Command::new(exe)
                .creation_flags(0x08000000)
                .spawn();
        }
    } else {
        drop(NativeHandle(mutex as usize));
    }
    true
}
fn take_import_link(directory: &Path) -> Result<Value> {
    let Ok(entries) = fs::read_dir(directory.join("imports")) else {
        return Ok(Value::Null);
    };
    let mut paths = entries
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.extension().is_some_and(|s| s == "link"))
        .collect::<Vec<_>>();
    paths.sort();
    for path in paths {
        let result = (|| {
            let meta = path.metadata().ok()?;
            if meta.len() > 100000 || meta.modified().ok()?.elapsed().ok()?.as_secs() > 120 {
                return None;
            }
            let plain = dpapi(&fs::read(&path).ok()?, true).ok()?;
            String::from_utf8(plain).ok()
        })();
        let _ = fs::remove_file(&path);
        if let Some(link) = result {
            return Ok(json!(link));
        }
    }
    Ok(Value::Null)
}
