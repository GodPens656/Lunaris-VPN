use crate::{bootstrap, models::Settings, Result};
use futures_util::{stream, StreamExt};
use reqwest::header::{ACCEPT, CONTENT_TYPE};
use serde::Serialize;
use std::{
    net::{IpAddr, SocketAddr},
    sync::{Arc, OnceLock},
    time::{Duration, Instant},
};
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;

#[derive(Clone, Copy, Serialize)]
pub struct Preset {
    pub id: &'static str,
    pub label: &'static str,
    pub dns_server: &'static str,
    pub dns_tls_name: &'static str,
    pub bootstrap_dns: &'static str,
    pub manual_only: bool,
}

// https://developers.cloudflare.com/1.1.1.1/ip-addresses/
// https://developers.google.com/speed/public-dns/docs/using
// https://dns.yandex.ru/ and https://docs.quad9.net/services/
const fn provider(
    id: &'static str,
    label: &'static str,
    dns_server: &'static str,
    dns_tls_name: &'static str,
) -> Preset {
    Preset {
        id,
        label,
        dns_server,
        dns_tls_name,
        bootstrap_dns: dns_server,
        manual_only: false,
    }
}

const YANDEX: Preset = provider(
    "yandex",
    "Яндекс DNS",
    "77.88.8.8",
    "common.dot.dns.yandex.net",
);
const QUAD9: Preset = provider("quad9", "Quad9 DNS", "9.9.9.9", "dns.quad9.net");
pub(crate) const GOOGLE: Preset = provider("google", "Google DNS", "8.8.8.8", "dns.google");

pub const PRESETS: [Preset; 5] = [
    provider(
        "cloudflare",
        "Cloudflare DNS",
        "1.1.1.1",
        "cloudflare-dns.com",
    ),
    GOOGLE,
    YANDEX,
    QUAD9,
    Preset {
        id: "yandex_quad9",
        label: "Яндекс + Quad9",
        bootstrap_dns: YANDEX.dns_server,
        manual_only: true,
        ..QUAD9
    },
];

// Automatic selection keeps the configured bootstrap and probes each resolver once.
pub fn auto_presets() -> impl Iterator<Item = Preset> {
    PRESETS.into_iter().filter(|p| !p.manual_only)
}

fn cloudflare_ip(value: &str) -> bool {
    // Include secondary and Families resolvers, including IPv4-mapped IPv6.
    match value.parse::<IpAddr>().map(|ip| ip.to_canonical()) {
        Ok(IpAddr::V4(ip)) => matches!(ip.octets(), [1, 1, 1, 1..=3] | [1, 0, 0, 1..=3]),
        Ok(IpAddr::V6(ip)) => matches!(
            ip.segments(),
            [0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111..=0x1113 | 0x1001..=0x1003]
        ),
        Err(_) => false,
    }
}

fn cloudflare_name(value: &str) -> bool {
    let name = value.trim_end_matches('.').to_ascii_lowercase();
    name == "cloudflare-dns.com"
        || name.ends_with(".cloudflare-dns.com")
        || name == "one.one.one.one"
        || cloudflare_ip(&name)
}

/// Old sparse vaults predate the allow-Cloudflare switch. Keep explicit
/// resolver choices readable; never reinterpret an explicit false as true.
pub(crate) fn migrate_saved_cloudflare(state: &mut serde_json::Value) {
    let Some(s) = state.get_mut("settings").and_then(serde_json::Value::as_object_mut) else {
        return;
    };
    let had_cloudflare = ["dns_server", "bootstrap_dns"].iter().any(|key| {
        s.get(*key).and_then(|v| v.as_str()).is_some_and(cloudflare_ip)
    }) || s.get("dns_tls_name").and_then(|v| v.as_str()).is_some_and(cloudflare_name);
    if !s.contains_key("cloudflare_dns") && had_cloudflare {
        s.insert("cloudflare_dns".into(), true.into());
    }
    if s.get("cloudflare_dns").and_then(|v| v.as_bool()) == Some(true) {
        // These omitted fields used the old Cloudflare defaults on this vault.
        for (key, value) in [("dns_server", PRESETS[0].dns_server),
                             ("dns_tls_name", PRESETS[0].dns_tls_name),
                             ("bootstrap_dns", PRESETS[0].bootstrap_dns)] {
            s.entry(key).or_insert_with(|| value.into());
        }
    }
}

pub fn uses_cloudflare(settings: &Settings) -> bool {
    cloudflare_ip(&settings.dns_server)
        || cloudflare_ip(&settings.bootstrap_dns)
        || cloudflare_name(&settings.dns_tls_name)
}

fn allowed(preset: &Preset, settings: &Settings) -> bool {
    (settings.cloudflare_dns || preset.id != "cloudflare")
        && !settings.dns_exclusions.iter().any(|id| preset.id == id)
}

// Only migrate existing values on the enabled -> disabled transition.
// Subsequent attempts to enter Cloudflare addresses are validation errors.
pub fn replace_cloudflare(settings: &mut Settings) {
    let fallback = auto_presets()
        .find(|p| allowed(p, settings))
        .unwrap_or(GOOGLE);
    if cloudflare_ip(&settings.dns_server) {
        settings.dns_server = fallback.dns_server.into();
        settings.dns_tls_name = fallback.dns_tls_name.into();
    } else if cloudflare_name(&settings.dns_tls_name) {
        if let Some(preset) = auto_presets().find(|p| p.dns_server == settings.dns_server) {
            settings.dns_tls_name = preset.dns_tls_name.into();
        } else if settings.dns_kind == "udp" {
            settings.dns_tls_name.clear();
        } else {
            settings.dns_server = fallback.dns_server.into();
            settings.dns_tls_name = fallback.dns_tls_name.into();
        }
    }
    if cloudflare_ip(&settings.bootstrap_dns) {
        settings.bootstrap_dns = settings.dns_server.clone();
    }
}

const TEST_NAME: &str = "example.com";
const DNS_MESSAGE: &str = "application/dns-message";
const MAX_MESSAGE: usize = u16::MAX as usize;

const ALL_EXCLUDED: &str = "Все DNS-сервисы исключены из автоподбора.";
const NO_REPLY: &str = "Ни один DNS-сервис не ответил по выбранному протоколу.";

pub async fn ranked(settings: &Settings) -> Result<Vec<Preset>> {
    let candidates: Vec<_> = auto_presets().filter(|p| allowed(p, settings)).collect();
    if candidates.is_empty() {
        return Err(ALL_EXCLUDED.into());
    }
    let mut replies = stream::iter(candidates)
        .map(|preset| async move { (preset, probe(preset, &settings.dns_kind).await) })
        .buffer_unordered(PRESETS.len())
        .filter_map(|(preset, elapsed)| async move { elapsed.map(|elapsed| (elapsed, preset)) })
        .collect::<Vec<_>>()
        .await;
    if replies.is_empty() {
        return Err(NO_REPLY.into());
    }
    replies.sort_by_key(|(elapsed, _)| *elapsed);
    Ok(replies.into_iter().map(|(_, p)| p).collect())
}

pub fn fastest_allowed(ranked: Vec<Preset>, settings: &Settings) -> Result<Preset> {
    if !auto_presets().any(|p| allowed(&p, settings)) {
        return Err(ALL_EXCLUDED.into());
    }
    ranked
        .into_iter()
        .find(|p| allowed(p, settings))
        .ok_or_else(|| NO_REPLY.into())
}

async fn probe(preset: Preset, protocol: &str) -> Option<Duration> {
    let ip = preset.dns_server.parse().ok()?;
    let start = Instant::now();
    let query = async {
        if protocol == "udp" {
            return Some(!bootstrap::query(TEST_NAME, ip, 1).await.ok()?.is_empty());
        }
        let id = if protocol == "https" {
            0
        } else {
            rand::random()
        };
        let packet = bootstrap::question(TEST_NAME, id, 1).ok()?;
        let reply = match protocol {
            "https" => https_query(preset.dns_tls_name, ip, packet).await?,
            "tls" => tls_query(preset.dns_tls_name, ip, &packet).await?,
            _ => return None,
        };
        Some(!bootstrap::parse_response(&reply, id, TEST_NAME, 1)?.is_empty())
    };
    let answered = tokio::time::timeout(Duration::from_secs(4), query)
        .await
        .ok()?
        .unwrap_or(false);
    answered.then(|| start.elapsed())
}

async fn https_query(name: &str, ip: IpAddr, packet: Vec<u8>) -> Option<Vec<u8>> {
    let client = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .resolve(name, SocketAddr::new(ip, 443))
        .build()
        .ok()?;
    let mut response = client
        .post(format!("https://{name}/dns-query"))
        .header(ACCEPT, DNS_MESSAGE)
        .header(CONTENT_TYPE, DNS_MESSAGE)
        .body(packet)
        .send()
        .await
        .ok()?;
    if !response.status().is_success()
        || !response
            .headers()
            .get(CONTENT_TYPE)?
            .to_str()
            .ok()?
            .split(';')
            .next()?
            .trim()
            .eq_ignore_ascii_case(DNS_MESSAGE)
    {
        return None;
    }
    let mut reply = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if reply.len() + chunk.len() > MAX_MESSAGE {
            return None;
        }
        reply.extend_from_slice(&chunk);
    }
    Some(reply)
}

async fn tls_query(name: &'static str, ip: IpAddr, packet: &[u8]) -> Option<Vec<u8>> {
    static TLS: OnceLock<TlsConnector> = OnceLock::new();
    let tls = TLS.get_or_init(|| {
        let roots = rustls::RootCertStore {
            roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
        };
        let config = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .expect("ring supports the default TLS versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
        TlsConnector::from(Arc::new(config))
    });
    let tcp = TcpStream::connect((ip, 853)).await.ok()?;
    let mut stream = tls.connect(name.try_into().ok()?, tcp).await.ok()?;
    bootstrap::stream_query(&mut stream, packet).await.ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dns_rechecks_exclusions_after_probes() {
        let mut settings = Settings::default();
        let replies = vec![PRESETS[0], GOOGLE, QUAD9];
        settings.dns_exclusions = vec!["cloudflare".into()];
        assert_eq!(
            fastest_allowed(replies.clone(), &settings).unwrap().id,
            "google"
        );
        settings.cloudflare_dns = false;
        settings.dns_exclusions = vec!["google".into()];
        assert_eq!(
            fastest_allowed(replies.clone(), &settings).unwrap().id,
            "quad9"
        );
        settings.dns_exclusions.push("quad9".into());
        assert!(fastest_allowed(replies.clone(), &settings).is_err());
        settings.dns_exclusions.push("yandex".into());
        assert_eq!(
            fastest_allowed(replies, &settings).err().unwrap(),
            ALL_EXCLUDED
        );
    }

    #[test]
    fn dns_replaces_only_cloudflare_fields() {
        let mut settings = Settings {
            cloudflare_dns: false,
            dns_server: "9.9.9.9".into(),
            dns_tls_name: "dns.quad9.net".into(),
            bootstrap_dns: "2606:4700:4700::1001".into(),
            ..Default::default()
        };
        replace_cloudflare(&mut settings);
        assert_eq!(settings.dns_server, "9.9.9.9");
        assert_eq!(settings.dns_tls_name, "dns.quad9.net");
        assert_eq!(settings.bootstrap_dns, "9.9.9.9");
        settings.dns_server = "1.0.0.1".into();
        settings.dns_tls_name = "cloudflare-dns.com".into();
        replace_cloudflare(&mut settings);
        assert_eq!(settings.dns_server, "8.8.8.8");
        assert_eq!(settings.bootstrap_dns, "9.9.9.9");
    }
}
