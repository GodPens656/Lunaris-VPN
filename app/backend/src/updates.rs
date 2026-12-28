//! Public GitHub release discovery and signed Windows updates.
use crate::Result;
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use std::time::Duration;

pub const RELEASES_API: &str =
    "https://api.github.com/repos/GodPens656/Lunaris-VPN/releases/latest";
pub const DOWNLOAD_PREFIX: &str = "https://github.com/GodPens656/Lunaris-VPN/releases/download/";
const MAX_RELEASE_BYTES: usize = 1024 * 1024;
const MAX_INSTALLER_BYTES: u64 = 1024 * 1024 * 1024;
const SIGNATURE_BYTES: u64 = 64;
const SIGNATURE_DOMAIN: &[u8] = b"LunarisUpdater/1\0";
const PINNED_KEY_HEX: &str = include_str!("update_signing_public.hex");

#[derive(Clone, Debug, Serialize)]
pub struct Update {
    pub edition: Edition,
    pub version: String,
    pub current_version: String,
    pub asset_name: String,
    pub size: u64,
    pub automatic_install: bool,
    #[serde(skip_serializing)]
    signature_url: Option<String>,
    // Only the backend may choose the URL used to start a download.
    #[serde(skip_serializing)]
    pub download_url: String,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Edition {
    Standard,
    Lite,
}
impl Edition {
    pub fn from_arg(value: Option<&serde_json::Value>) -> Result<Self> {
        match value {
            None => Ok(Self::Standard), // compatibility with existing clients
            Some(value) => match value.as_str() {
                Some("standard") => Ok(Self::Standard),
                Some("lite") => Ok(Self::Lite),
                _ => Err("Неизвестный вариант сборки.".into()),
            },
        }
    }
}
impl Update {
    pub fn matches_request(&self, version: Option<&str>, edition: Edition) -> bool {
        version == Some(self.version.as_str()) && self.edition == edition
    }
}

#[derive(Clone, Copy, Debug)]
pub enum Platform {
    WindowsX64,
    AndroidArm64,
}
impl Platform {
    fn asset_names(self, version: &str, _new_packaging: bool, edition: Edition) -> Vec<String> {
        if edition == Edition::Lite {
            let suffix = match self {
                Self::WindowsX64 => "windows-x64.exe",
                Self::AndroidArm64 => "arm64.apk",
            };
            return vec![format!("LunarisClient-{version}-lite-{suffix}")];
        }
        match self {
            Self::WindowsX64 => vec![format!("LunarisClient-{version}-windows-x64.exe")],
            Self::AndroidArm64 => vec![format!("LunarisClient-{version}-arm64.apk")],
        }
    }
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    draft: bool,
    prerelease: bool,
    assets: Vec<Asset>,
}
#[derive(Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
    size: u64,
    state: String,
}

// Stable release tags follow vMAJOR.MINOR.PATCH (the v prefix is optional).
fn version(value: &str) -> Option<([u64; 3], &str)> {
    let value = value.strip_prefix('v').unwrap_or(value);
    let parts: Vec<_> = value.split('.').collect();
    if parts.len() != 3 {
        return None;
    }
    let mut numbers = [0; 3];
    for (index, part) in parts.iter().enumerate() {
        if part.is_empty()
            || (part.len() > 1 && part.starts_with('0'))
            || !part.bytes().all(|c| c.is_ascii_digit())
        {
            return None;
        }
        numbers[index] = part.parse().ok()?;
    }
    Some((numbers, value))
}

pub fn validate_download_url(value: &str) -> Result<()> {
    let url = url::Url::parse(value).map_err(|_| "Некорректная ссылка обновления.")?;
    if value.len() > 8192
        || !value.starts_with(DOWNLOAD_PREFIX)
        || url.scheme() != "https"
        || url.host_str() != Some("github.com")
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || value.chars().any(|c| c.is_whitespace() || c.is_control())
        || url.path().split('/').count() != 7
        || url.path().split('/').skip(1).any(str::is_empty)
        || !url
            .path()
            .starts_with("/GodPens656/Lunaris-VPN/releases/download/")
    {
        return Err("Скачивание разрешено только из релизов Lunaris-VPN на GitHub.".into());
    }
    Ok(())
}

fn select_release(
    data: &[u8],
    current: &str,
    platform: Platform,
    edition: Edition,
) -> Result<Option<Update>> {
    let release: Release =
        serde_json::from_slice(data).map_err(|_| "GitHub вернул некорректные данные релиза.")?;
    if release.draft || release.prerelease {
        return Ok(None);
    }
    let Some((latest, latest_text)) = version(&release.tag_name) else {
        return Ok(None);
    };
    let (installed, _) = version(current).ok_or("Не удалось определить версию приложения.")?;
    if latest <= installed {
        return Ok(None);
    }
    let Some(asset) = platform
        .asset_names(latest_text, latest[0] >= 1, edition)
        .iter()
        .find_map(|expected| {
            release.assets.iter().find(|asset| {
                &asset.name == expected && asset.state == "uploaded" && asset.size > 0
            })
        })
    else {
        // A release may be published before both platform files are uploaded.
        return Ok(None);
    };
    validate_download_url(&asset.browser_download_url)?;
    let automatic_install = matches!(platform, Platform::WindowsX64);
    let mut signature_url = None;
    if automatic_install {
        if asset.size > MAX_INSTALLER_BYTES { return Ok(None); }
        let name = format!("{}.sig", asset.name);
        let Some(signature) = release.assets.iter().find(|candidate|
            candidate.name == name && candidate.state == "uploaded" && candidate.size == SIGNATURE_BYTES
        ) else { return Ok(None); };
        validate_download_url(&signature.browser_download_url)?;
        let expected = format!("{}/{}", release.tag_name, name);
        if signature.browser_download_url != format!("{DOWNLOAD_PREFIX}{expected}") {
            return Err("Подпись не соответствует установщику обновления.".into());
        }
        signature_url = Some(signature.browser_download_url.clone());
    }
    let url = url::Url::parse(&asset.browser_download_url).unwrap();
    let expected_path = format!(
        "/GodPens656/Lunaris-VPN/releases/download/{}/{}",
        release.tag_name, asset.name
    );
    if url.path() != expected_path {
        return Err("Файл обновления не соответствует опубликованной версии.".into());
    }
    Ok(Some(Update {
        edition,
        version: latest_text.into(),
        current_version: current.into(),
        asset_name: asset.name.clone(),
        size: asset.size,
        automatic_install,
        signature_url,
        download_url: asset.browser_download_url.clone(),
    }))
}

// The signed name itself binds the canonical version, architecture and edition.
fn signature_message(name: &str, size: u64, digest: &[u8]) -> Vec<u8> {
    let mut message = SIGNATURE_DOMAIN.to_vec();
    message.extend_from_slice(name.as_bytes());
    message.push(0);
    message.extend_from_slice(&size.to_le_bytes());
    message.extend_from_slice(digest);
    message
}
fn pinned_public_key() -> Result<[u8;32]> {
    let hex = PINNED_KEY_HEX.trim().as_bytes();
    if hex.len() != 64 || !hex.is_ascii() { return Err("Ключ проверки обновлений недоступен.".into()); }
    let mut key = [0;32];
    for (i, pair) in hex.chunks_exact(2).enumerate() {
        key[i] = u8::from_str_radix(std::str::from_utf8(pair).unwrap(),16)
            .map_err(|_| "Ключ проверки обновлений недоступен.")?;
    }
    Ok(key)
}
fn verify_signature(key: &[u8], name: &str, size: u64, digest: &[u8], signature: &[u8]) -> Result<()> {
    ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, key)
        .verify(&signature_message(name, size, digest), signature)
        .map_err(|_| "Подпись обновления не прошла проверку. Установщик не запущен.".into())
}
pub fn accepted_update(update: &Update, version: Option<&str>, edition: Edition, accepted: bool) -> Result<()> {
    if !update.matches_request(version, edition) {
        return Err("Версия обновления изменилась. Проверьте обновление ещё раз.".into());
    }
    if update.automatic_install && (!accepted || update.signature_url.is_none()) {
        return Err("Для установки требуется ваше подтверждение и проверенная подпись.".into());
    }
    Ok(())
}

#[cfg(windows)]
fn release_redirect(url: &url::Url) -> bool {
    url.scheme() == "https" && url.port().is_none() && url.username().is_empty()
        && url.password().is_none() && url.fragment().is_none()
        && matches!(url.host_str(), Some("release-assets.githubusercontent.com" | "objects.githubusercontent.com"))
}

#[cfg(windows)]
const INSTALLER_ARGS: &[&str] = &["/VERYSILENT", "/NORESTART", "/LUNARISAUTOUPDATE=1"];

#[cfg(windows)]
pub async fn start_signed_installer(update: &Update, accepted: bool) -> Result<()> {
    use std::{fs::{self, File, OpenOptions}, io::{Read, Write}, os::windows::fs::OpenOptionsExt, process::Command};
    accepted_update(update, Some(&update.version), update.edition, accepted)?;
    let sig_url = update.signature_url.as_deref().ok_or("Подпись обновления отсутствует.")?;
    validate_download_url(&update.download_url)?;
    validate_download_url(sig_url)?;
    let key = pinned_public_key()?;
    // Only HTTPS GitHub-owned download hosts. No unbounded requests or URL details in errors.
    let client = reqwest::Client::builder().no_proxy()
        .user_agent(format!("LunarisClient/{}", crate::VERSION))
        .connect_timeout(Duration::from_secs(8)).read_timeout(Duration::from_secs(45))
        .timeout(Duration::from_secs(20*60))
        .redirect(reqwest::redirect::Policy::custom(|a| {
            if a.previous().len() >= 5 || !release_redirect(a.url()) { a.error("Unexpected release redirect") }
            else { a.follow() }
        })).build().map_err(|_| "Не удалось начать загрузку обновления.")?;

    async fn fetch(client: &reqwest::Client, url: &str) -> Result<reqwest::Response> {
        let response = client.get(url).send().await.map_err(|_| "Не удалось скачать обновление. Попробуйте ещё раз.")?;
        if !response.status().is_success() { return Err("Файлы обновления пока недоступны.".into()); }
        Ok(response)
    }

    let mut signature = Vec::new();
    let mut stream = fetch(&client, sig_url).await?.bytes_stream();
    while let Some(part) = stream.next().await {
        let part = part.map_err(|_| "Не удалось скачать подпись обновления.")?;
        if signature.len() + part.len() > SIGNATURE_BYTES as usize { return Err("Некорректная подпись обновления.".into()); }
        signature.extend_from_slice(&part);
    }
    if signature.len() != SIGNATURE_BYTES as usize { return Err("Некорректная подпись обновления.".into()); }

    // Exclusive unpredictable directory and create_new; never overwrite a user file.
    let directory = std::env::temp_dir().join(format!("lunaris-update-{}", uuid::Uuid::new_v4()));
    fs::create_dir(&directory).map_err(|_| "Не удалось создать временную папку обновления.")?;
    let path = directory.join(&update.asset_name);
    let result: Result<()> = async {
        let mut file = OpenOptions::new().write(true).create_new(true).share_mode(0)
            .open(&path).map_err(|_| "Не удалось сохранить обновление.")?;
        let mut stream = fetch(&client, &update.download_url).await?.bytes_stream();
        let mut size = 0u64;
        while let Some(part) = stream.next().await {
            let part = part.map_err(|_| "Загрузка обновления прервана. Попробуйте ещё раз.")?;
            size = size.checked_add(part.len() as u64).ok_or("Некорректный размер обновления.")?;
            if size > update.size || size > MAX_INSTALLER_BYTES { return Err("Некорректный размер обновления.".into()); }
            file.write_all(&part).map_err(|_| "Не удалось сохранить обновление.")?;
        }
        if size != update.size { return Err("Обновление загружено не полностью.".into()); }
        file.sync_all().map_err(|_| "Не удалось сохранить обновление.")?;
        drop(file);
        // Verify bytes read from disk, with replacement/write/delete denied until
        // CreateProcess opens the verified image. A download isn't trusted otherwise.
        let mut image: File = OpenOptions::new().read(true).share_mode(1).open(&path)
            .map_err(|_| "Не удалось открыть обновление для проверки.")?;
        if image.metadata().map_err(|_| "Не удалось проверить обновление.")?.len() != size {
            return Err("Размер обновления изменился.".into());
        }
        let mut hash = ring::digest::Context::new(&ring::digest::SHA256);
        let mut buf = vec![0u8; 1024*1024];
        loop {
            let count = image.read(&mut buf).map_err(|_| "Не удалось проверить обновление.")?;
            if count == 0 { break; }
            hash.update(&buf[..count]);
        }
        verify_signature(&key, &update.asset_name, size, hash.finish().as_ref(), &signature)?;
        let pid = format!("/LUNARISUPDATEPID={}", std::process::id());
        // Keep the normal user security token. Setup may request Windows UAC itself.
        Command::new(&path).args(INSTALLER_ARGS).arg(pid).current_dir(&directory)
            .spawn().map_err(|_| "Не удалось запустить проверенный установщик.")?;
        drop(image);
        Ok(())
    }.await;
    if result.is_err() {
        let _ = fs::remove_file(&path);
        let _ = fs::remove_dir(&directory);
    }
    result
}

async fn check_endpoint(
    endpoint: &str,
    current: &str,
    platform: Platform,
    edition: Edition,
) -> Result<Option<Update>> {
    let client = reqwest::Client::builder()
        .no_proxy()
        .user_agent(format!("LunarisClient/{current}"))
        .connect_timeout(Duration::from_secs(5))
        .timeout(Duration::from_secs(12))
        .redirect(reqwest::redirect::Policy::limited(3))
        .build()
        .map_err(|_| "Не удалось начать проверку обновления.")?;
    let response = client
        .get(endpoint)
        .header("Accept", "application/vnd.github+json")
        .send()
        .await
        .map_err(|_| "Не удалось связаться с GitHub для проверки обновления.")?;
    if response.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(None);
    }
    if !response.status().is_success() {
        return Err("Проверка обновления временно недоступна на GitHub.".into());
    }
    let mut body = Vec::new();
    let mut stream = response.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| "Не удалось получить сведения об обновлении.")?;
        if body.len() + chunk.len() > MAX_RELEASE_BYTES {
            return Err("Ответ сервера обновления слишком большой.".into());
        }
        body.extend_from_slice(&chunk);
    }
    select_release(&body, current, platform, edition)
}

pub async fn check(android: bool, edition: Edition) -> Result<Option<Update>> {
    let platform = match (android, std::env::consts::ARCH) {
        (true, "aarch64") => Platform::AndroidArm64,
        (false, "x86_64") => Platform::WindowsX64,
        _ => return Ok(None),
    };
    check_endpoint(RELEASES_API, crate::VERSION, platform, edition).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{json, Value};

    fn release(tag: &str) -> Value {
        let text = tag.strip_prefix('v').unwrap_or(tag);
        let mut assets: Vec<_> = [Platform::WindowsX64, Platform::AndroidArm64]
            .into_iter()
            .map(|platform| {
                let name = platform
                    .asset_names(
                        text,
                        version(text).is_some_and(|(v, _)| v[0] >= 1),
                        Edition::Standard,
                    )
                    .remove(0);
                json!({"name":name,"size":4096,"state":"uploaded",
                    "browser_download_url":format!("{DOWNLOAD_PREFIX}{tag}/{name}")})
            })
            .collect();
        let signed_name = format!("{}.sig", assets[0]["name"].as_str().unwrap());
        assets.push(json!({"name":signed_name,"size":64,"state":"uploaded",
            "browser_download_url":format!("{DOWNLOAD_PREFIX}{tag}/{signed_name}")}));
        json!({"tag_name":tag,"draft":false,"prerelease":false,"assets":assets})
    }

    fn select(release: &Value, current: &str, platform: Platform) -> Result<Option<Update>> {
        select_release(
            &serde_json::to_vec(release).unwrap(),
            current,
            platform,
            Edition::Standard,
        )
    }

    #[test]
    fn versions_are_compared_numerically_and_only_stable_newer_releases_are_offered() {
        for (tag, offered) in [
            ("v0.6.4", false),
            ("v0.6.5", false),
            ("0.6.6", true),
            ("v0.10.0", true),
            ("v1.0.0", true),
            ("v0.7.0-beta.1", false),
            ("v00.7.0", false),
            ("latest", false),
            ("v0.7", false),
        ] {
            assert_eq!(
                select(&release(tag), "0.6.5", Platform::WindowsX64)
                    .unwrap()
                    .is_some(),
                offered,
                "{tag}"
            );
        }
        for flag in ["draft", "prerelease"] {
            let mut data = release("v0.7.0");
            data[flag] = json!(true);
            assert!(select(&data, "0.6.5", Platform::WindowsX64)
                .unwrap()
                .is_none());
        }
    }

    #[test]
    fn platform_selection_never_uses_the_source_archive_or_the_other_platform() {
        let mut data = release("v0.7.0");
        for (platform, suffix) in [
            (Platform::WindowsX64, "windows-x64.exe"),
            (Platform::AndroidArm64, "arm64.apk"),
        ] {
            let update = select(&data, "0.6.5", platform).unwrap().unwrap();
            assert!(update.asset_name.ends_with(suffix));
            assert_eq!(update.version, "0.7.0");
            assert_eq!(update.current_version, "0.6.5");
            assert!(serde_json::to_value(&update)
                .unwrap()
                .get("download_url")
                .is_none());
        }
        data["assets"][0]["name"] = json!("LunarisClient-0.7.0-source.zip");
        assert!(select(&data, "0.6.5", Platform::WindowsX64)
            .unwrap()
            .is_none());
        assert!(select(&data, "0.6.5", Platform::AndroidArm64)
            .unwrap()
            .is_some());
        data["assets"][1]["state"] = json!("new");
        assert!(select(&data, "0.6.5", Platform::AndroidArm64)
            .unwrap()
            .is_none());
        data["assets"] = json!([]);
        assert!(select(&data, "0.6.5", Platform::WindowsX64)
            .unwrap()
            .is_none());
    }

    #[test]
    fn edition_stays_on_its_own_platform_installer_and_never_uses_an_atlas() {
        let v = "1.2.1";
        let tag = "v1.2.1";
        let data = release(tag);
        let assets = data["assets"].as_array().unwrap().clone();
        let asset = |name: &str| {
            json!({"name":name, "size":17, "state":"uploaded",
            "browser_download_url":format!("{DOWNLOAD_PREFIX}{tag}/{name}")})
        };
        let apk = "LunarisClient-1.2.1-lite-arm64.apk";
        let exe = "LunarisClient-1.2.1-lite-windows-x64.exe";
        let select = |tag: &str, files: Vec<Value>, platform: Platform, edition: Edition| {
            let data = json!({"tag_name":tag, "draft":false, "prerelease":false, "assets":files});
            select_release(
                &serde_json::to_vec(&data).unwrap(),
                "1.2.0",
                platform,
                edition,
            )
            .unwrap()
        };
        for (platform, correct, other) in [
            (Platform::WindowsX64, exe, apk),
            (Platform::AndroidArm64, apk, exe),
        ] {
            let lite = Edition::Lite;
            let std = Edition::Standard;
            assert!(select(tag, assets.clone(), platform, lite).is_none());
            assert!(select(tag, vec![asset(other)], platform, lite).is_none());
            assert!(select(tag, vec![asset(correct)], platform, std).is_none());
            let mut mixed = assets.clone();
            mixed.extend([asset(other), asset(correct)]);
            let sig_name = format!("{exe}.sig");
            let mut sig = asset(&sig_name);
            sig["size"] = json!(64);
            mixed.push(sig);
            let found = select(tag, mixed.clone(), platform, lite).unwrap();
            assert_eq!(found.asset_name, correct);
            assert_eq!(serde_json::to_value(&found).unwrap()["edition"], "lite");
            assert!(found.matches_request(Some(v), lite));
            assert!(!found.matches_request(Some(v), std));
            assert!(!found.matches_request(Some("1.2.0"), lite));
            let ordinary = select(tag, mixed, platform, std).unwrap();
            assert!(!ordinary.asset_name.contains("-lite-"));
            assert!(!ordinary.matches_request(Some(v), lite));
            for tag in [tag, "atlas-v1"] {
                assert!(
                    select(tag, vec![asset("atlas-realistic-v1.zip")], platform, lite).is_none()
                );
            }
            let mut incomplete = asset(correct);
            incomplete["state"] = json!("new");
            let mut empty = asset(correct);
            empty["size"] = json!(0);
            assert!(select(tag, vec![incomplete, empty], platform, lite).is_none());
        }
    }

    #[test]
    fn edition_args_default_only_when_omitted() {
        assert_eq!(Edition::from_arg(None).unwrap(), Edition::Standard);
        assert_eq!(
            Edition::from_arg(Some(&json!("standard"))).unwrap(),
            Edition::Standard
        );
        assert_eq!(
            Edition::from_arg(Some(&json!("lite"))).unwrap(),
            Edition::Lite
        );
        for unknown in [json!("full"), json!(""), json!(null), json!(false)] {
            assert!(Edition::from_arg(Some(&unknown)).is_err());
        }
    }

    #[test]
    fn windows_updates_require_exact_signature_and_consent() {
        use ring::signature::{Ed25519KeyPair, KeyPair};
        let mut data = release("v1.2.1");
        let name = "LunarisClient-1.2.1-windows-x64.exe";
        let update = select(&data,"1.2.0",Platform::WindowsX64).unwrap().unwrap();
        assert_eq!(update.asset_name,name);
        assert!(update.automatic_install);
        assert!(accepted_update(&update,Some("1.2.1"),Edition::Standard,false).is_err());
        assert!(accepted_update(&update,Some("1.2.1"),Edition::Lite,true).is_err());
        assert!(accepted_update(&update,Some("1.2.1"),Edition::Standard,true).is_ok());
        data["assets"][2]["size"] = json!(63);
        assert!(select(&data,"1.2.0",Platform::WindowsX64).unwrap().is_none());
        assert!(select(&data,"1.2.0",Platform::AndroidArm64).unwrap().is_some());
        data["assets"][2]["size"] = json!(64);
        data["assets"][2]["browser_download_url"] = json!(format!("{DOWNLOAD_PREFIX}v1.1.0/{name}.sig"));
        assert!(select(&data,"1.2.0",Platform::WindowsX64).is_err());
        data["assets"][0]["name"] = json!("LunarisClient-1.2.1-windows-x64.msi");
        assert!(select(&data,"1.2.0",Platform::WindowsX64).unwrap().is_none());

        // Test-only key: no private release signing material or real process execution.
        let key = Ed25519KeyPair::from_seed_unchecked(&[7;32]).unwrap();
        let digest = ring::digest::digest(&ring::digest::SHA256,b"mock installer");
        let sig = key.sign(&signature_message(name,14,digest.as_ref()));
        let public = key.public_key().as_ref();
        assert!(verify_signature(public,name,14,digest.as_ref(),sig.as_ref()).is_ok());
        for wrong in ["LunarisClient-1.2.2-windows-x64.exe","LunarisClient-1.2.1-lite-windows-x64.exe"] {
            assert!(verify_signature(public,wrong,14,digest.as_ref(),sig.as_ref()).is_err());
        }
        assert!(verify_signature(public,name,15,digest.as_ref(),sig.as_ref()).is_err());
        let changed = ring::digest::digest(&ring::digest::SHA256,b"tampered");
        assert!(verify_signature(public,name,14,changed.as_ref(),sig.as_ref()).is_err());
        assert!(verify_signature(public,name,14,digest.as_ref(),&[0;64]).is_err());
        assert!(verify_signature(public,name,14,digest.as_ref(),&[]).is_err());
        assert!(verify_signature(&[0;32],name,14,digest.as_ref(),sig.as_ref()).is_err());
        assert_eq!(pinned_public_key().unwrap().len(),32);
        #[cfg(windows)]
        {
            assert_eq!(INSTALLER_ARGS, &["/VERYSILENT","/NORESTART","/LUNARISAUTOUPDATE=1"]);
            assert!(release_redirect(&url::Url::parse("https://release-assets.githubusercontent.com/a?token=x").unwrap()));
            assert!(!release_redirect(&url::Url::parse("https://github.com.evil.example/a").unwrap()));
            assert!(!release_redirect(&url::Url::parse("http://release-assets.githubusercontent.com/a").unwrap()));
        }
    }

    #[test]
    fn only_the_expected_release_asset_on_the_fixed_https_repository_is_accepted() {
        for url in [
            "https://example.com/update.zip",
            "http://github.com/GodPens656/Lunaris-VPN/releases/download/v0.7.0/file.zip",
            "https://github.com/other/repo/releases/download/v0.7.0/file.zip",
            "https://github.com.evil.test/GodPens656/Lunaris-VPN/releases/download/v0.7.0/file.zip",
            "https://github.com/GodPens656/Lunaris-VPN/releases/download//file.zip",
            "https://github.com/GodPens656/Lunaris-VPN/releases/download/v0.7.0/",
            "https://github.com/GodPens656/Lunaris-VPN/releases/download/v0.7.0/file.zip?redirect=1",
            "file:///C:/update.exe",
        ] {
            assert!(validate_download_url(url).is_err(), "{url}");
        }
        for path in [
            "v0.6.4/LunarisClient-0.7.0-windows-x64.zip",
            "v0.7.0/LunarisClient-0.7.0-source.zip",
        ] {
            let mut data = release("v0.7.0");
            data["assets"][0]["browser_download_url"] = json!(format!("{DOWNLOAD_PREFIX}{path}"));
            assert!(select(&data, "0.6.5", Platform::WindowsX64).is_err());
        }
    }

    #[tokio::test]
    async fn missing_releases_errors_and_bounded_responses_are_handled() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        for (status, body, success) in [
            (404, String::new(), true),
            (403, String::new(), false),
            (429, String::new(), false),
            (500, String::new(), false),
            (200, "invalid json".into(), false),
            (200, "x".repeat(MAX_RELEASE_BYTES + 1), false),
            (200, release("v0.7.0").to_string(), true),
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let endpoint = format!("http://{}/release", listener.local_addr().unwrap());
            let server = tokio::spawn(async move {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut request = [0; 4096];
                let n = socket.read(&mut request).await.unwrap();
                let request = String::from_utf8_lossy(&request[..n]).to_ascii_lowercase();
                assert!(request.contains("user-agent: lunarisclient/0.6.5"));
                assert!(request.contains("accept: application/vnd.github+json"));
                let response = format!(
                    "HTTP/1.1 {status} Test\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = socket.write_all(response.as_bytes()).await;
            });
            let result =
                check_endpoint(&endpoint, "0.6.5", Platform::WindowsX64, Edition::Standard).await;
            assert_eq!(result.is_ok(), success, "HTTP {status}");
            if status == 404 {
                assert!(result.unwrap().is_none());
            }
            server.await.unwrap();
        }
        assert!(check_endpoint(
            "http://127.0.0.1:0/",
            "0.6.5",
            Platform::WindowsX64,
            Edition::Standard
        )
        .await
        .is_err());
    }
}
