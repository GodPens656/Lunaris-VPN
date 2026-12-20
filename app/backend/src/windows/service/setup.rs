use super::*;
use sha2::{Digest, Sha256};
use std::{fs, io::Seek, os::windows::fs::OpenOptionsExt};
use winreg::{enums::*, RegKey};

const UNINSTALL: &str = r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\LunarisService";
const FILES: &str = include_str!("../service-files.sha256");

pub(super) fn root() -> io::Result<PathBuf> {
    // Do not trust environment variables inherited from a non-elevated caller.
    let key = RegKey::predef(HKEY_LOCAL_MACHINE).open_subkey_with_flags(
        r"SOFTWARE\Microsoft\Windows\CurrentVersion",
        KEY_READ | KEY_WOW64_64KEY,
    )?;
    let dir: String = key.get_value("ProgramFilesDir")?;
    Ok(PathBuf::from(dir).join("LunarisService"))
}

pub(super) fn validate_sid(sid: &str) -> io::Result<()> {
    if !sid.starts_with("S-1-")
        || sid.len() > 184
        || !sid[4..]
            .split('-')
            .all(|v| !v.is_empty() && v.bytes().all(|c| c.is_ascii_digit()))
    {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(())
}

pub(super) fn user_sid() -> io::Result<String> {
    unsafe {
        let mut token = null_mut();
        check(OpenProcessToken(
            GetCurrentProcess(),
            TOKEN_QUERY,
            &mut token,
        ))?;
        let _guard = NativeHandle(token as usize);
        let mut data = [0usize; 64];
        check(GetTokenInformation(
            token,
            TokenUser,
            data.as_mut_ptr() as _,
            size_of_val(&data) as u32,
            &mut 0,
        ))?;
        let user = &*(data.as_ptr() as *const TOKEN_USER);
        let mut ptr = null_mut();
        check(ConvertSidToStringSidW(user.User.Sid, &mut ptr))?;
        let mut n = 0;
        while *ptr.add(n) != 0 {
            n += 1;
        }
        let sid = String::from_utf16_lossy(std::slice::from_raw_parts(ptr, n));
        LocalFree(ptr as _);
        validate_sid(&sid)?;
        Ok(sid)
    }
}

fn verified_file(path: &Path, expected: &str) -> io::Result<fs::File> {
    let mut file = fs::OpenOptions::new()
        .read(true)
        .share_mode(FILE_SHARE_READ)
        .open(path)?;
    if !file.metadata()?.is_file() || file.metadata()?.len() > 100 * 1024 * 1024 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut digest = Sha256::new();
    io::copy(&mut file, &mut digest)?;
    if !format!("{:x}", digest.finalize()).eq_ignore_ascii_case(expected) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    file.rewind()?;
    Ok(file)
}

pub(super) fn elevate(path: &Path) -> Result<()> {
    let expected = option_env!("LUNARIS_SERVICE_SHA256")
        .ok_or("Соберите Lunaris со службой Windows через scripts/build.ps1.")?;
    let _locked = verified_file(path, expected)
        .map_err(|_| "Не удалось проверить файл службы. Переустановите Lunaris.")?;
    let sid = user_sid().map_err(|_| "Не удалось определить пользователя Windows.")?;
    match run_as(path, &format!("--install {sid}")) {
        Ok(0) => Ok(()),
        Ok(code) => Err(format!("Не удалось установить службу Lunaris (код {code}). Проверьте комплект ядер и наличие старой службы.")),
        Err(e) if e.raw_os_error() == Some(ERROR_CANCELLED as i32) =>
            Err("Установка службы отменена. Для TUN и zapret 2 разрешите её при следующем подключении.".into()),
        Err(e) => Err(format!("Не удалось запросить установку службы Lunaris. {e}")),
    }
}

fn run_as(path: &Path, args: &str) -> io::Result<u32> {
    let verb = wide("runas");
    let file = wide(path);
    let params = wide(args);
    unsafe {
        let mut info = SHELLEXECUTEINFOW {
            cbSize: size_of::<SHELLEXECUTEINFOW>() as _,
            fMask: SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC | SEE_MASK_FLAG_NO_UI,
            lpVerb: verb.as_ptr(),
            lpFile: file.as_ptr(),
            lpParameters: params.as_ptr(),
            ..zeroed()
        };
        check(ShellExecuteExW(&mut info))?;
        let _guard = NativeHandle(info.hProcess as usize);
        if WaitForSingleObject(info.hProcess, 120000) != WAIT_OBJECT_0 {
            return Err(io::ErrorKind::TimedOut.into());
        }
        let mut exit = 0;
        check(GetExitCodeProcess(info.hProcess, &mut exit))?;
        Ok(exit)
    }
}

fn copy_payload(source: &Path, target: &Path) -> io::Result<()> {
    for line in FILES.lines() {
        let (hash, name) = line.split_once("  ").ok_or(io::ErrorKind::InvalidData)?;
        let dest = target.join("core").join(name);
        fs::create_dir_all(dest.parent().unwrap())?;
        // Never inherit security descriptors, links or extra files from the user's directory.
        let mut input = verified_file(&source.join("core").join(name), hash)?;
        io::copy(&mut input, &mut fs::File::create_new(&dest)?)?;
        verified_file(&dest, hash)?;
    }
    Ok(())
}

fn install(sid: &str) -> io::Result<()> {
    validate_sid(sid)?;
    let manager = Sc::manager(SC_MANAGER_CREATE_SERVICE)?;
    let source = std::env::current_exe()?;
    let mut image = fs::OpenOptions::new()
        .read(true)
        .share_mode(FILE_SHARE_READ)
        .open(&source)?;
    let dir = root()?;
    let exe = dir.join(EXE);
    // A fresh directory under Program Files prevents reuse of an existing tree.
    fs::create_dir(&dir)?;
    let mut create = || -> io::Result<()> {
        copy_payload(source.parent().unwrap(), &dir)?;
        io::copy(&mut image, &mut fs::File::create_new(&exe)?)?;
        let cmd = wide(format!("\"{}\" --service {sid}", exe.display()));
        let acl = Descriptor::new(&format!(
            "D:P(A;;0xF01FF;;;SY)(A;;0xF01FF;;;BA)(A;;0x14;;;{sid})"
        ))?;
        let service = Sc::new(unsafe {
            CreateServiceW(
                manager.0,
                wide(NAME).as_ptr(),
                wide("Lunaris Service").as_ptr(),
                SERVICE_ALL_ACCESS,
                SERVICE_WIN32_OWN_PROCESS,
                SERVICE_DEMAND_START,
                SERVICE_ERROR_NORMAL,
                cmd.as_ptr(),
                null(),
                null_mut(),
                null(),
                null(),
                null(),
            )
        })?;
        let register = || -> io::Result<()> {
            // 0x14 = SERVICE_START | SERVICE_QUERY_STATUS. No configuration rights.
            check(unsafe {
                SetServiceObjectSecurity(service.0, DACL_SECURITY_INFORMATION, acl.0)
            })?;
            let (key, _) = RegKey::predef(HKEY_LOCAL_MACHINE).create_subkey(UNINSTALL)?;
            key.set_value("DisplayName", &"Lunaris Service (TUN / zapret 2)")?;
            key.set_value("DisplayVersion", &crate::VERSION)?;
            key.set_value("Publisher", &"Lunaris VPN")?;
            key.set_value(
                "UninstallString",
                &format!("\"{}\" --uninstall", exe.display()),
            )?;
            Ok(())
        };
        if let Err(e) = register() {
            unsafe {
                DeleteService(service.0);
            }
            let _ = RegKey::predef(HKEY_LOCAL_MACHINE).delete_subkey(UNINSTALL);
            return Err(e);
        }
        Ok(())
    };
    if let Err(e) = create() {
        let _ = fs::remove_dir_all(&dir);
        return Err(e);
    }
    Ok(())
}

fn uninstall() -> io::Result<()> {
    let dir = root()?;
    let exe = dir.join(EXE);
    if std::env::current_exe()? != exe {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    let service = Sc::manager(SC_MANAGER_CONNECT)?.service(SERVICE_ALL_ACCESS)?;
    if service.status()?.dwCurrentState != SERVICE_STOPPED {
        unsafe {
            check(ControlService(
                service.0,
                SERVICE_CONTROL_STOP,
                &mut zeroed(),
            ))?;
        }
        for _ in 0..100 {
            if service.status()?.dwCurrentState == SERVICE_STOPPED {
                break;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        if service.status()?.dwCurrentState != SERVICE_STOPPED {
            return Err(io::ErrorKind::TimedOut.into());
        }
    }
    check(unsafe { DeleteService(service.0) })?;
    RegKey::predef(HKEY_LOCAL_MACHINE).delete_subkey(UNINSTALL)?;
    // The uninstaller is itself still mapped. Free the original name immediately.
    let retired = dir.with_file_name(format!("LunarisService-{}", uuid::Uuid::new_v4()));
    fs::rename(&dir, &retired)?;
    fs::remove_dir_all(retired.join("core"))?;
    for path in [retired.join(EXE), retired] {
        check(unsafe { MoveFileExW(wide(path).as_ptr(), null(), MOVEFILE_DELAY_UNTIL_REBOOT) })?;
    }
    Ok(())
}

pub fn entry() -> std::result::Result<(), u32> {
    let args: Vec<_> = std::env::args().skip(1).collect();
    let result = match args.as_slice() {
        [cmd, sid] if cmd == "--install" => install(sid),
        [cmd, _] if cmd == "--service" => worker::dispatch(),
        [cmd] if cmd == "--uninstall" => std::env::current_exe()
            .and_then(|path| run_as(&path, "--remove"))
            .and_then(|code| {
                if code == 0 {
                    Ok(())
                } else {
                    Err(io::Error::from_raw_os_error(code as _))
                }
            }),
        [cmd] if cmd == "--remove" => uninstall(),
        _ => Err(io::ErrorKind::InvalidInput.into()),
    };
    result.map_err(|e| e.raw_os_error().unwrap_or(1) as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_is_not_a_command_line_or_acl_fragment() {
        validate_sid(&user_sid().unwrap()).unwrap();
        for value in [
            "",
            "BA",
            "S-1-0-0)(A;;GA;;;WD",
            "S-1-5-21 --install",
            "S-1-",
        ] {
            assert!(validate_sid(value).is_err());
        }
    }

    #[test]
    fn bundled_files_are_pinned_including_scripts_and_lists() {
        let assets = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../assets");
        if !assets.join("core/zapret2/strategies.json").exists() {
            return;
        }
        let tmp = tempfile::tempdir().unwrap();
        copy_payload(&assets, tmp.path()).unwrap();
        let bundle = zapret::Bundle::load(tmp.path()).unwrap();
        assert_eq!(bundle.profiles().len(), 20);
        for p in bundle.profiles() {
            bundle.args(&p).unwrap();
        }
        let file = tmp.path().join("core/zapret2/strategies.json");
        fs::write(&file, "[]").unwrap();
        assert!(verified_file(
            &file,
            FILES
                .lines()
                .last()
                .unwrap()
                .split_whitespace()
                .next()
                .unwrap()
        )
        .is_err());
    }
}
