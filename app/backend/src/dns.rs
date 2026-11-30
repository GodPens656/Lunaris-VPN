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
}

// https://developers.cloudflare.com/1.1.1.1/ip-addresses/
// https://developers.google.com/speed/public-dns/docs/using
// https://dns.yandex.ru/ and https://docs.quad9.net/services/
pub const PRESETS: [Preset; 4] = [
    Preset {
        id: "cloudflare",
        label: "Cloudflare DNS",
        dns_server: "1.1.1.1",
        dns_tls_name: "cloudflare-dns.com",
    },
    Preset {
        id: "google",
        label: "Google DNS",
        dns_server: "8.8.8.8",
        dns_tls_name: "dns.google",
    },
    Preset {
        id: "yandex",
        label: "Яндекс DNS",
        dns_server: "77.88.8.8",
        dns_tls_name: "common.dot.dns.yandex.net",
    },
    Preset {
        id: "quad9",
        label: "Quad9 DNS",
        dns_server: "9.9.9.9",
        dns_tls_name: "dns.quad9.net",
    },
];

const TEST_NAME: &str = "example.com";
const DNS_MESSAGE: &str = "application/dns-message";
const MAX_MESSAGE: usize = u16::MAX as usize;

pub async fn fastest(settings: &Settings) -> Result<Preset> {
    let candidates: Vec<_> = PRESETS
        .into_iter()
        .filter(|p| !settings.dns_exclusions.iter().any(|id| p.id == id))
        .collect();
    if candidates.is_empty() {
        return Err("Все DNS-сервисы исключены из автоподбора.".into());
    }
    stream::iter(candidates)
        .map(|preset| async move { (preset, probe(preset, &settings.dns_kind).await) })
        .buffer_unordered(PRESETS.len())
        .filter_map(|(preset, elapsed)| async move { elapsed.map(|elapsed| (elapsed, preset)) })
        .collect::<Vec<_>>()
        .await
        .into_iter()
        .min_by_key(|(elapsed, _)| *elapsed)
        .map(|(_, preset)| preset)
        .ok_or_else(|| "Ни один DNS-сервис не ответил по выбранному протоколу.".into())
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
