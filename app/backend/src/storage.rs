use crate::{engine::Host, models::State, Result};
use fs2::FileExt;
use std::{
    fs::{self, File, OpenOptions},
    io::Write,
    path::{Path, PathBuf},
    sync::Arc,
};
pub const MAGIC: &[u8] = b"SEVER2\0";
pub struct Repository {
    pub directory: PathBuf,
    pub state: State,
    host: Arc<dyn Host>,
    _lock: File,
}
impl Repository {
    pub async fn open(directory: PathBuf, host: Arc<dyn Host>) -> Result<Self> {
        fs::create_dir_all(&directory)
            .map_err(|_| "Не удалось открыть приватный каталог приложения.")?;
        let lock = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(directory.join("state.lock"))
            .map_err(|_| "Не удалось открыть блокировку хранилища.")?;
        lock.try_lock_exclusive()
            .map_err(|_| "Lunaris client уже запущен. Закройте другой экземпляр приложения.")?;
        let path = directory.join("state.enc");
        let mut state = if path.exists() {
            let data =
                fs::read(path).map_err(|_| "Хранилище недоступно. Исходный файл сохранён.")?;
            let encrypted = data
                .strip_prefix(MAGIC)
                .ok_or("Хранилище повреждено. Исходный файл сохранён.")?;
            let plain = host
                .decrypt(encrypted)
                .await
                .map_err(|_| "Хранилище повреждено или недоступно. Исходный файл сохранён.")?;
            let mut value: serde_json::Value = serde_json::from_slice(&plain)
                .map_err(|_| "Хранилище повреждено. Исходный файл сохранён.")?;
            if !host.android() {
                if let Some(settings) = value
                    .get_mut("settings")
                    .and_then(serde_json::Value::as_object_mut)
                {
                    settings
                        .entry("core")
                        .or_insert(serde_json::json!("mihomo"));
                }
            }
            // The timeout field is always serialized starting with this release.
            let legacy = value.pointer("/settings/server_timeout_secs").is_none();
            let implicit_dns = value.pointer("/settings/cloudflare_dns").is_none();
            crate::dns::migrate_saved_cloudflare(&mut value);
            crate::proxy_ping::normalize_saved_method(&mut value);
            let mut state: State = serde_json::from_value(value)
                .map_err(|_| "Хранилище повреждено. Исходный файл сохранён.")?;
            if legacy {
                state.settings.verify_connection = false;
            }
            if implicit_dns && crate::dns::uses_cloudflare(&state.settings) {
                crate::dns::replace_cloudflare(&mut state.settings);
            }
            // The former Windows Xray choice maps to the hybrid mode, which
            // still uses Xray for compatible VLESS and Trojan profiles.
            if state.settings.core == "xray" {
                state.settings.core = "sing-box".into();
                state.automatic_core_result = None;
            }
            crate::qwdtt::restore_share_options(&mut state);
            state.settings.validate()?;
            state
        } else {
            State::default()
        };
        state.profiles.retain(|p| {
            p.protocol() != crate::zapret::SOURCE
                && p.source_id.as_deref() != Some(crate::zapret::SOURCE)
        });
        state.profiles.extend(host.builtin_profiles());
        if state.selected.as_deref().is_some_and(|key| {
            key.split_once(':').is_some_and(|(source, _)| source == crate::zapret::SOURCE)
        }) && !state.profiles.iter().any(|p| Some(p.key()) == state.selected)
        {
            state.selected = state.profiles.first().map(crate::models::Profile::key);
        }
        Ok(Self {
            directory,
            state,
            host,
            _lock: lock,
        })
    }
    /// Called only by the actual engine initializer with the build's immutable edition.
    /// Successful creation of a fresh vault records the defaults before any connection.
    pub async fn open_with_edition(
        directory: PathBuf,
        host: Arc<dyn Host>,
        lite: bool,
    ) -> Result<Self> {
        let android = host.android();
        let mut repo = Self::open(directory, host).await?;
        repo.state.lite_server_defaults = lite;
        repo.state.forget_excluded_winner();
        // The repository owns the exclusive state lock until it is dropped.
        if !repo.directory.join("state.enc").exists() {
            let mut initial = repo.state.clone();
            initial.apply_fresh_edition_defaults(android, lite);
            repo.commit(initial).await?;
        }
        Ok(repo)
    }

    /// Persist before any identifying request is issued, even when the subsequent fetch fails.
    /// No identifier is generated for opted-out or cleartext subscription requests.
    pub(crate) async fn subscription_hwid(&mut self, value: &str) -> Result<Option<String>> {
        let url = crate::subscriptions::validate_url(value)?;
        if !self.state.settings.send_hwid || url.scheme() != "https" {
            return Ok(None);
        }
        if self.state.subscription_hwid.is_none() {
            let mut state = self.state.clone();
            state.subscription_hwid = Some(crate::models::SubscriptionHwid::new());
            self.commit(state).await?;
        }
        Ok(self.state.subscription_hwid.as_ref().map(|seed| seed.for_origin(&url)))
    }

    pub async fn commit(&mut self, mut state: State) -> Result<()> {
        state.lite_server_defaults = self.state.lite_server_defaults;
        state.forget_excluded_winner();
        state.settings.validate()?;
        let plain =
            serde_json::to_vec(&state).map_err(|_| "Не удалось сериализовать настройки.")?;
        let encrypted = self.host.encrypt(&plain).await?;
        let mut data = MAGIC.to_vec();
        data.extend(encrypted);
        atomic_write(&self.directory.join("state.enc"), &data)?;
        self.state = state;
        Ok(())
    }
}
pub fn atomic_write(path: &Path, data: &[u8]) -> Result<()> {
    let tmp = path.with_file_name(format!(
        "{}.tmp-{}",
        path.file_name().unwrap_or_default().to_string_lossy(),
        uuid::Uuid::new_v4()
    ));
    let result = (|| -> std::io::Result<()> {
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&tmp)?;
        file.write_all(data)?;
        file.sync_all()?;
        drop(file);
        #[cfg(windows)]
        {
            use std::os::windows::ffi::OsStrExt;
            use windows_sys::Win32::Storage::FileSystem::{
                MoveFileExW, MOVEFILE_REPLACE_EXISTING, MOVEFILE_WRITE_THROUGH,
            };
            let a: Vec<u16> = tmp.as_os_str().encode_wide().chain(Some(0)).collect();
            let b: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
            if unsafe {
                MoveFileExW(
                    a.as_ptr(),
                    b.as_ptr(),
                    MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH,
                )
            } == 0
            {
                return Err(std::io::Error::last_os_error());
            }
        }
        #[cfg(not(windows))]
        fs::rename(&tmp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
        return Err("Не удалось сохранить данные. Изменения не применены.".into());
    }
    Ok(())
}
