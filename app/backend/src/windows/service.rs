//! Windows service contract. Only the two operations below cross the privilege boundary.
use super::{command, wide, Job, NativeHandle};
use crate::{
    config,
    models::{Profile, Settings},
    zapret, Result,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    io,
    mem::{size_of, zeroed},
    os::windows::io::AsRawHandle,
    path::{Path, PathBuf},
    ptr::{null, null_mut},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::windows::named_pipe::{NamedPipeClient, NamedPipeServer, ServerOptions},
    process::Child,
    time::{sleep, timeout},
};
use windows_sys::Win32::{
    Foundation::*,
    Security::{Authorization::*, *},
    Storage::FileSystem::*,
    System::{Pipes::GetNamedPipeServerProcessId, Services::*, Threading::*},
    UI::Shell::*,
};

mod setup;
mod worker;
pub use setup::entry;

const NAME: &str = "LunarisService";
const PIPE: &str = r"\\.\pipe\LunarisService-v1";
const EXE: &str = "lunaris-service.exe";
const LIMIT: usize = 64 * 1024;
const LOST: &str = "Нет связи со службой Lunaris. Повторите подключение.";

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
enum Request {
    Zapret {
        strategy: String,
    },
    Tunnel {
        port: u16,
        ipv6: bool,
        dns_kind: String,
        dns_server: String,
        dns_tls_name: String,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        cloudflare_dns: bool,
        processes: Vec<String>,
        // Keep the original wire format when empty, including for previously installed helpers.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        excluded_apps: Vec<String>,
        qwdtt: bool,
    },
}

impl Request {
    fn config(&self) -> Result<Value> {
        let Self::Tunnel {
            port,
            ipv6,
            dns_kind,
            dns_server,
            dns_tls_name,
            cloudflare_dns,
            processes,
            excluded_apps,
            qwdtt,
        } = self
        else {
            return Err("Не указан режим TUN.".into());
        };
        if processes.is_empty()
            || processes.len() > 2
            || processes.iter().any(|path| {
                !Path::new(path).is_absolute()
                    || path.contains('\0')
                    || !path.to_ascii_lowercase().ends_with(".exe")
            })
        {
            return Err("Не удалось определить пути к ядрам TUN.".into());
        }
        let settings = Settings {
            mode: "tun".into(),
            mixed_port: *port,
            api_port: if *port == 2081 { 2082 } else { 2081 },
            ipv6: *ipv6,
            dns_kind: dns_kind.clone(),
            dns_server: dns_server.clone(),
            dns_tls_name: dns_tls_name.clone(),
            cloudflare_dns: *cloudflare_dns,
            ..Default::default()
        };
        let profile = Profile {
            name: String::new(),
            source_id: None,
            options: json!({}),
            outbound: json!({"type": if *qwdtt {"qwdtt"} else {"socks"}}),
        };
        let local = json!({
            "type":"socks", "server":"127.0.0.1", "server_port":port,
            "version":"5", "inet4_bind_address":"127.0.0.1"
        });
        let mut cfg = config::sing_box(&profile, &settings, "", false, Some(local), None)?;
        // Process paths only match routing rules. No caller-supplied file is opened.
        cfg.as_object_mut().unwrap().remove("experimental");
        let mut tun = cfg["inbounds"]
            .as_array_mut()
            .and_then(|inbounds| inbounds.iter_mut().find(|i| i["type"] == "tun"))
            .ok_or("Не удалось настроить адаптер TUN.")?
            .take();
        // A reused local port must not attach STUN or QUIC to a previous DNS
        // session, or share a SOCKS association across unrelated destinations.
        tun["udp_mapping"] = json!("address_and_port_dependent");
        tun["stack"] = json!("gvisor");
        cfg["inbounds"] = json!([tun]);
        // The user core handles domain rules. Keep its sockets out of the
        // tunnel and intercept application DNS on both TCP and UDP.
        cfg["route"]["rules"] = json!([
            {"process_path":processes,"action":"route","outbound":"direct"},
            {"port":53,"action":"hijack-dns"}
        ]);
        let apps = crate::models::windows_exclusions::exact_patterns(excluded_apps)?;
        if !apps.is_empty() {
            // Keep DNS interception ahead of user rules; unmatched or unidentifiable processes
            // go through the VPN via route.final. Caller-supplied paths are never opened.
            cfg["route"]["rules"].as_array_mut().unwrap().push(json!({
                "process_path_regex":apps, "action":"route", "outbound":"direct"
            }));
        }
        Ok(cfg)
    }
}

struct Sc(SC_HANDLE);
impl Drop for Sc {
    fn drop(&mut self) {
        unsafe {
            CloseServiceHandle(self.0);
        }
    }
}
impl Sc {
    fn new(raw: SC_HANDLE) -> io::Result<Self> {
        if raw.is_null() {
            Err(io::Error::last_os_error())
        } else {
            Ok(Self(raw))
        }
    }
    fn manager(access: u32) -> io::Result<Self> {
        Self::new(unsafe { OpenSCManagerW(null(), null(), access) })
    }
    fn service(&self, access: u32) -> io::Result<Self> {
        Self::new(unsafe { OpenServiceW(self.0, wide(NAME).as_ptr(), access) })
    }
    fn status(&self) -> io::Result<SERVICE_STATUS_PROCESS> {
        unsafe {
            let mut status: SERVICE_STATUS_PROCESS = zeroed();
            check(QueryServiceStatusEx(
                self.0,
                SC_STATUS_PROCESS_INFO,
                &mut status as *mut _ as _,
                size_of::<SERVICE_STATUS_PROCESS>() as _,
                &mut 0,
            ))?;
            Ok(status)
        }
    }
}
fn check(ok: BOOL) -> io::Result<()> {
    if ok == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

struct Descriptor(PSECURITY_DESCRIPTOR);
impl Descriptor {
    fn new(sddl: &str) -> io::Result<Self> {
        let mut ptr = null_mut();
        unsafe {
            check(ConvertStringSecurityDescriptorToSecurityDescriptorW(
                wide(sddl).as_ptr(),
                SDDL_REVISION_1,
                &mut ptr,
                null_mut(),
            ))?;
        }
        Ok(Self(ptr))
    }
}
impl Drop for Descriptor {
    fn drop(&mut self) {
        unsafe {
            LocalFree(self.0);
        }
    }
}

// Apply the ACL before writing any session secrets, without launching shell utilities.
pub(super) fn protect_directory(directory: &Path) -> io::Result<()> {
    let sid = setup::user_sid()?;
    let acl = Descriptor::new(&format!("D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;{sid})"))?;
    unsafe {
        check(SetFileSecurityW(
            wide(directory).as_ptr(),
            DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
            acl.0,
        ))
    }
}

fn ensure(assets: &Path, install: bool) -> Result<u32> {
    let error = |e: io::Error| format!("Служба Lunaris недоступна. {e}");
    let manager = Sc::manager(SC_MANAGER_CONNECT).map_err(error)?;
    let open = || manager.service(SERVICE_QUERY_STATUS | SERVICE_START);
    let svc = match open() {
        Ok(svc) => svc,
        Err(e) if e.raw_os_error() == Some(ERROR_SERVICE_DOES_NOT_EXIST as i32) => {
            if !install {
                return Err("Для проверки сначала подключитесь через zapret 2 или TUN и разрешите установку службы Lunaris.".into());
            }
            setup::elevate(&assets.join(EXE))?;
            open().map_err(error)?
        }
        Err(e) => return Err(error(e)),
    };
    let mut started = false;
    for _ in 0..150 {
        let status = svc.status().map_err(error)?;
        match status.dwCurrentState {
            SERVICE_RUNNING if status.dwProcessId != 0 => return Ok(status.dwProcessId),
            SERVICE_STOPPED if !started => {
                if let Err(e) = check(unsafe { StartServiceW(svc.0, 0, null()) }) {
                    if e.raw_os_error() != Some(ERROR_SERVICE_ALREADY_RUNNING as i32) {
                        return Err(error(e));
                    }
                }
                started = true;
            }
            SERVICE_STOPPED => {
                return Err(format!(
                    "Служба Lunaris остановилась при запуске ({}).",
                    status.dwWin32ExitCode
                ))
            }
            _ => {}
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    Err("Служба Lunaris не ответила за 15 секунд.".into())
}

pub(super) async fn prepare(assets: &Path, install: bool) -> Result<u32> {
    let assets = assets.to_owned();
    tokio::task::spawn_blocking(move || ensure(&assets, install))
        .await
        .map_err(|_| "Ошибка запуска службы Lunaris.")?
}

pub(super) async fn zapret(assets: &Path, strategy: &str, install: bool) -> Result<Lease> {
    let pid = prepare(assets, install).await?;
    Lease::start(
        pid,
        Request::Zapret {
            strategy: strategy.into(),
        },
    )
    .await
}

pub(super) async fn tunnel(
    pid: u32,
    settings: &Settings,
    children: &[Child],
    concord: Option<&super::concord::Process>,
    qwdtt: bool,
) -> Result<Lease> {
    let mut processes = Vec::new();
    // The verified user process is only an image-path routing match. The worker
    // still only starts its installed service-owned adapter, never this image.
    for handle in children.iter().map(|c| c.raw_handle()).chain(concord.map(|p| Some(p.handle()))) {
        let mut buf = vec![0u16; 32768];
        let mut len = buf.len() as u32;
        let handle = handle.ok_or("Ядро завершилось.")?;
        check(unsafe { QueryFullProcessImageNameW(handle, 0, buf.as_mut_ptr(), &mut len) })
            .map_err(|_| "Не удалось определить путь к ядру.")?;
        processes.push(String::from_utf16_lossy(&buf[..len as usize]));
    }
    Lease::start(
        pid,
        Request::Tunnel {
            port: settings.mixed_port,
            ipv6: settings.ipv6,
            dns_kind: settings.dns_kind.clone(),
            dns_server: settings.dns_server.clone(),
            dns_tls_name: settings.dns_tls_name.clone(),
            cloudflare_dns: settings.cloudflare_dns && crate::dns::uses_cloudflare(settings),
            processes,
            excluded_apps: crate::models::windows_exclusions::normalize(&settings.desktop_excluded_app_paths)?,
            qwdtt,
        },
    )
    .await
    .map_err(|message| {
        if !settings.desktop_excluded_app_paths.is_empty() && message == LOST {
            format!("{message} Если служба установлена до обновления, удалите только «Lunaris Service» через «Установленные приложения» Windows, затем подключите TUN снова для установки новой службы. Соединение без запрошенных исключений не запущено.")
        } else {
            message
        }
    })
}

// The pipe is the lease. Closing it (including on a crash) terminates the worker.
pub(super) struct Lease(NamedPipeClient);
impl Lease {
    async fn start(pid: u32, request: Request) -> Result<Self> {
        let bytes = serde_json::to_vec(&request).map_err(|_| LOST)?;
        if bytes.len() > LIMIT {
            return Err("Слишком большой запрос к службе.".into());
        }
        let mut pipe = timeout(Duration::from_secs(3), async {
            loop {
                match open_pipe(PIPE, pid) {
                    Ok(pipe) => return Ok(pipe),
                    Err(e) if matches!(e.raw_os_error(), Some(2 | 231)) => {
                        sleep(Duration::from_millis(50)).await
                    }
                    Err(e) => return Err(format!("{LOST} {e}")),
                }
            }
        })
        .await
        .map_err(|_| "Служба Lunaris занята другим подключением.")??;
        let result = timeout(Duration::from_secs(20), async {
            pipe.write_u32(bytes.len() as u32).await?;
            pipe.write_all(&bytes).await?;
            let n = pipe.read_u16().await?;
            let mut message = vec![0; n as usize];
            pipe.read_exact(&mut message).await?;
            Ok::<_, io::Error>(message)
        })
        .await
        .map_err(|_| "Служба Lunaris не подтвердила запуск.")?
        .map_err(|_| LOST)?;
        if !result.is_empty() {
            return Err(String::from_utf8_lossy(&result).into_owned());
        }
        Ok(Self(pipe))
    }
    pub(super) fn alive(&mut self) -> bool {
        matches!(self.0.try_read(&mut [0]), Err(e) if e.kind() == io::ErrorKind::WouldBlock)
    }
    pub(super) async fn stop(mut self) {
        let _ = timeout(Duration::from_secs(3), async {
            self.0.write_u8(0).await?;
            self.0.read_u8().await
        })
        .await;
    }
}

fn open_pipe(name: &str, pid: u32) -> io::Result<NamedPipeClient> {
    unsafe {
        // GENERIC_WRITE includes FILE_CREATE_PIPE_INSTANCE. Request only data access.
        let handle = CreateFileW(
            wide(name).as_ptr(),
            FILE_GENERIC_READ | FILE_WRITE_DATA,
            0,
            null(),
            OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION,
            null_mut(),
        );
        if handle == INVALID_HANDLE_VALUE {
            return Err(io::Error::last_os_error());
        }
        let pipe = NamedPipeClient::from_raw_handle(handle)?;
        let mut server = 0;
        check(GetNamedPipeServerProcessId(
            pipe.as_raw_handle(),
            &mut server,
        ))?;
        if server != pid {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        Ok(pipe)
    }
}
