//! Public release metadata only. URLs and headers are controlled by this module; no
//! installer, redirect, remote body text, auth, HWID, or subscription configuration.
use super::Platform;
use futures_util::StreamExt;
use serde::Deserialize;
use std::{cmp::Ordering, collections::HashMap, time::Duration};
pub(super) type Answers = HashMap<Repo, Result<String, &'static str>>;
const LIMIT: usize = 2 * 1024 * 1024;
const INVALID: &str = "GitHub вернул неподходящие метаданные релиза.";
const NETWORK: &str = "Не удалось получить сведения с GitHub. Проверьте подключение и повторите.";
const COMPAT: &str = "В последнем стабильном релизе нет ожидаемого файла для этой платформы.";
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
pub(super) enum Repo {
    Sing,
    Libbox,
    Xray,
    Mihomo,
    Concord,
    FlClash,
}
impl Repo {
    fn path(self) -> &'static str {
        match self {
            Self::Sing => "SagerNet/sing-box",
            Self::Libbox => "singbox-android/libbox",
            Self::Xray => "XTLS/Xray-core",
            Self::Mihomo => "MetaCubeX/mihomo",
            Self::Concord => "concord-net/concord",
            Self::FlClash => "concord-net/FlClash",
        }
    }
    fn expected(self, p: Platform, v: &str) -> String {
        let win = p == Platform::Windows;
        let x64 = p == Platform::AndroidX64;
        match self {
            Self::Sing => {
                if win {
                    format!("sing-box-{v}-windows-amd64.zip")
                } else {
                    format!(
                        "sing-box-{v}-android-{}.tar.gz",
                        if x64 { "amd64" } else { "arm64" }
                    )
                }
            }
            Self::Libbox => "libbox.aar".into(),
            Self::Xray => if win {
                "Xray-windows-64.zip"
            } else if x64 {
                "Xray-android-amd64.zip"
            } else {
                "Xray-android-arm64-v8a.zip"
            }
            .into(),
            Self::Mihomo => {
                if win {
                    format!("mihomo-windows-amd64-compatible-v{v}.zip")
                } else {
                    format!(
                        "mihomo-android-{}-v{v}.gz",
                        if x64 { "amd64" } else { "arm64-v8" }
                    )
                }
            }
            Self::Concord => format!(
                "concord-v{}-x86_64-pc-windows-msvc.exe",
                v.replace('+', ".")
            ),
            Self::FlClash => format!(
                "FlClash-{v}-android-{}.apk",
                if x64 { "amd64" } else { "arm64" }
            ),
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
    state: String,
    size: u64,
}
// All projects tracked here publish numeric stable tags; Concord also uses +<build>.
fn numbers(s: &str, build: bool) -> Option<([u32; 3], Option<u32>)> {
    if s.is_empty() || s.len() > 48 || !s.is_ascii() {
        return None;
    }
    let digit = |v: &str| {
        if v.is_empty()
            || (v.len() > 1 && v.starts_with('0'))
            || !v.bytes().all(|c| c.is_ascii_digit())
        {
            None
        } else {
            v.parse::<u32>().ok()
        }
    };
    let (main, b) = if let Some((a, b)) = s.split_once('+') {
        if !build {
            return None;
        }
        (a, Some(digit(b)?))
    } else {
        (s, None)
    };
    let mut parts = main.split('.');
    let vals = [
        digit(parts.next()?)?,
        digit(parts.next()?)?,
        digit(parts.next()?)?,
    ];
    if parts.next().is_some() {
        None
    } else {
        Some((vals, b))
    }
}
pub(super) fn compare(local: &str, latest: &str, repo: Repo) -> Option<Ordering> {
    let build = repo == Repo::Concord;
    let a = numbers(local, build)?;
    let b = numbers(latest, build)?;
    Some(a.cmp(&b))
}
fn parse(b: &[u8], repo: Repo, p: Platform) -> Result<String, &'static str> {
    if b.len() > LIMIT {
        return Err(INVALID);
    }
    let r: Release = serde_json::from_slice(b).map_err(|_| INVALID)?;
    if r.draft || r.prerelease || r.assets.len() > 1200 {
        return Err(INVALID);
    }
    let tag = r.tag_name.strip_prefix('v').unwrap_or(&r.tag_name);
    numbers(tag, repo == Repo::Concord).ok_or(INVALID)?;
    let name = repo.expected(p, tag);
    if !r
        .assets
        .iter()
        .any(|a| a.name == name && a.state == "uploaded" && a.size > 0)
    {
        return Err(COMPAT);
    }
    Ok(tag.to_owned())
}
async fn one(c: &reqwest::Client, repo: Repo, p: Platform) -> Result<String, &'static str> {
    let url = format!(
        "https://api.github.com/repos/{}/releases/latest",
        repo.path()
    );
    let r = c
        .get(url)
        .header(reqwest::header::ACCEPT, "application/vnd.github+json")
        .send()
        .await
        .map_err(|_| NETWORK)?;
    match r.status().as_u16() {
        200 => (),
        403 | 429 => return Err("GitHub ограничил запросы. Повторите проверку позже."),
        404 => return Err("В этом репозитории не найден стабильный релиз."),
        _ => return Err(NETWORK),
    }
    if r.content_length().is_some_and(|s| s > LIMIT as u64) {
        return Err(INVALID);
    }
    let mut buf = Vec::new();
    let mut body = r.bytes_stream();
    while let Some(part) = body.next().await {
        let part = part.map_err(|_| NETWORK)?;
        if part.len() > LIMIT - buf.len() {
            return Err(INVALID);
        }
        buf.extend_from_slice(&part);
    }
    parse(&buf, repo, p)
}
pub(super) async fn check(p: Platform, route: Result<Option<u16>, ()>) -> Answers {
    let win = p == Platform::Windows;
    let mut repos = vec![
        Repo::Sing,
        Repo::Xray,
        Repo::Mihomo,
        if win { Repo::Concord } else { Repo::FlClash },
    ];
    if !win {
        repos.push(Repo::Libbox)
    }
    let unavailable = || {
        repos.iter().map(|&r|(r,Err("Не удалось подтвердить активный локальный прокси. Запрос напрямую не отправлен."))).collect::<Answers>()
    };
    let mut builder = reqwest::Client::builder().no_proxy();
    match route {
        Ok(None) => (),
        Ok(Some(port)) if port != 0 => {
            let Ok(proxy) = reqwest::Proxy::https(format!("http://127.0.0.1:{port}")) else {
                return unavailable();
            };
            builder = builder.proxy(proxy);
        }
        _ => return unavailable(),
    }
    let c = builder
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(5))
        .timeout(Duration::from_secs(10))
        .user_agent("Lunaris-Core-Version-Check")
        .build()
        .ok();
    futures_util::stream::iter(repos)
        .map(|repo| {
            let c = c.as_ref();
            async move {
                (
                    repo,
                    match c {
                        Some(c) => one(c, repo, p).await,
                        None => Err(NETWORK),
                    },
                )
            }
        })
        .buffer_unordered(3)
        .collect()
        .await
}

#[cfg(test)]
mod tests {
    use super::*;
    fn body(tag: &str, draft: bool, pre: bool, asset: &str) -> Vec<u8> {
        serde_json::to_vec(&serde_json::json!({"tag_name":tag,"draft":draft,"prerelease":pre,"name":"not-a-version","assets":[{"name":asset,"state":"uploaded","size":9,"browser_download_url":"https://unexpected.invalid"}]})).unwrap()
    }
    #[test]
    fn exact_stable_platform_asset_only() {
        let w = Platform::Windows;
        let ar = "Xray-windows-64.zip";
        assert_eq!(
            parse(&body("v26.12.22", false, false, ar), Repo::Xray, w),
            Ok("26.12.22".into())
        );
        for (tag, d, pre) in [
            ("v1.2.3-beta", false, false),
            ("v1.2.3", true, false),
            ("v1.2.3", false, true),
            ("v1.2.3\n", false, false),
            ("v123456789012345.2.3", false, false),
            ("foo", false, false),
        ] {
            assert!(parse(&body(tag, d, pre, ar), Repo::Xray, w).is_err());
        }
        assert!(parse(
            &body("v1.2.3", false, false, "Xray-android-amd64.zip"),
            Repo::Xray,
            w
        )
        .is_err());
        assert!(parse(&vec![0; LIMIT + 1], Repo::Xray, w).is_err());
    }
    #[tokio::test]
    async fn unconfirmed_windows_proxy_prevents_all_network_requests() {
        for route in [Err(()), Ok(Some(0))] {
            let a = check(Platform::Windows, route).await;
            assert_eq!(a.len(), 4);
            assert!(a.values().all(|v| v
                .as_ref()
                .is_err_and(|e| e.contains("напрямую не отправлен"))));
        }
    }
    #[test]
    fn comparison_numeric_including_concord_build() {
        assert_eq!(compare("1.9.9", "1.12.1", Repo::Sing), Some(Ordering::Less));
        assert_eq!(
            compare("0.1.1+10", "0.1.1+3", Repo::Concord),
            Some(Ordering::Greater)
        );
        assert_eq!(
            compare("0.1.1+3", "0.1.1+3", Repo::Concord),
            Some(Ordering::Equal)
        );
        assert_eq!(compare("0.1.1+8", "0.1.1", Repo::Mihomo), None);
    }
}
