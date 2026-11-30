use crate::{models::Profile, Result};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use url::Url;

pub(crate) const WINDOWS_CORE: &str = "qwdtt.exe";

#[derive(Serialize, Deserialize)]
struct Options {
    password: String,
    hashes: Vec<String>,
    workers: u16,
    mode: String,
    raw_port: u16,
    turn_transport: String,
    device_id: String,
}

fn port(value: &str) -> Result<u16> {
    value
        .parse::<u16>()
        .ok()
        .filter(|n| *n != 0)
        .ok_or_else(|| "В ссылке qWDTT указан неверный порт.".into())
}

fn call_hash(value: &str) -> Option<String> {
    let value = value.trim();
    let hash = if let Ok(url) = Url::parse(value) {
        if !matches!(url.scheme(), "http" | "https")
            || !matches!(
                url.host_str(),
                Some("vk.com" | "m.vk.com" | "vk.ru" | "m.vk.ru")
            )
        {
            return None;
        }
        url.path()
            .strip_prefix("/call/join/")?
            .trim_end_matches('/')
            .to_owned()
    } else {
        value.to_owned()
    };
    (!hash.is_empty()
        && hash.len() <= 256
        && hash
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.=".contains(&b)))
    .then_some(hash)
}

pub(crate) fn profile(link: &str, source_id: String, device_id: String) -> Result<Profile> {
    let invalid = "Нужна ссылка вида qwdtt://config?…";
    if link.len() > 25000 || link.chars().any(char::is_control) {
        return Err(invalid.into());
    }
    let url = Url::parse(link).map_err(|_| invalid)?;
    if url.scheme() != "qwdtt"
        || !url
            .host_str()
            .is_some_and(|h| h.eq_ignore_ascii_case("config"))
        || !matches!(url.path(), "" | "/")
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port().is_some()
    {
        return Err(invalid.into());
    }
    let mut values = HashMap::new();
    for (key, value) in url.query_pairs() {
        if values.insert(key, value).is_some() {
            return Err("В ссылке qWDTT повторяется параметр.".into());
        }
    }
    let get = |key: &str| values.get(key).map(|v| v.as_ref());
    let address = get("peer").unwrap_or_default();
    let peer =
        Url::parse(&format!("udp://{address}")).map_err(|_| "Некорректный адрес сервера qWDTT.")?;
    if !peer.username().is_empty()
        || peer.password().is_some()
        || !peer.path().is_empty()
        || peer.query().is_some()
        || peer.fragment().is_some()
        || peer.port() == Some(0)
    {
        return Err("Некорректный адрес сервера qWDTT.".into());
    }
    let host = url::Host::parse(
        peer.host_str()
            .filter(|h| !h.is_empty())
            .ok_or("Укажите адрес сервера qWDTT.")?,
    )
    .map_err(|_| "Некорректный адрес сервера qWDTT.")?
    .to_string();
    let host = host.trim_matches(['[', ']']);
    let server_port = get("dtls_port")
        .or_else(|| get("server_port"))
        .map(port)
        .transpose()?
        .or_else(|| peer.port())
        .unwrap_or(56000);
    let password = get("pass").or_else(|| get("password")).unwrap_or_default();
    if password.is_empty()
        || password.len() > 1024
        || password.contains('|')
        || password.chars().any(char::is_control)
    {
        return Err("Укажите корректный пароль подключения qWDTT.".into());
    }
    let mut hashes = Vec::new();
    for part in get("hashes")
        .unwrap_or_default()
        .split([',', ' ', '\t', '\n'])
        .filter(|s| !s.is_empty())
    {
        let hash = call_hash(part).ok_or("Некорректный VK-хеш в ссылке qWDTT.")?;
        if !hashes.contains(&hash) {
            hashes.push(hash);
        }
    }
    if !(1..=6).contains(&hashes.len()) {
        return Err("В ссылке qWDTT нужны от одного до шести хешей VK-звонков.".into());
    }
    let workers = get("workers")
        .unwrap_or("9")
        .parse::<u16>()
        .ok()
        .filter(|n| (1..=162).contains(n))
        .ok_or("Число потоков qWDTT должно быть от 1 до 162.")?;
    if let Some(local) = get("port") {
        port(local)?;
    }
    let mode = match get("mode").unwrap_or("wg") {
        "wg" | "vpn" | "socks" => "wg",
        "raw" | "rawtun" => "raw",
        _ => return Err("Неизвестный режим qWDTT.".into()),
    };
    let transport = get("turn_transport").unwrap_or_else(|| match get("turn_tcp") {
        Some("false" | "0") => "udp",
        _ => "tcp",
    });
    if !matches!(transport, "tcp" | "udp") {
        return Err("Для qWDTT выберите транспорт TURN TCP или UDP.".into());
    }
    let raw_port = get("raw_port")
        .or_else(|| get("raw"))
        .map(port)
        .transpose()?
        .unwrap_or(56003);
    let name = get("name").unwrap_or_default().trim();
    let name = if name.is_empty() { "qWDTT" } else { name };
    let options = Options {
        password: password.into(),
        hashes,
        workers,
        mode: mode.into(),
        raw_port,
        turn_transport: transport.into(),
        device_id,
    };
    Ok(Profile {
        name: name.chars().filter(|c| !c.is_control()).take(120).collect(),
        outbound: json!({"type":"qwdtt","server":host,"server_port":server_port}),
        source_id: Some(source_id),
        options: serde_json::to_value(options)
            .map_err(|_| "Не удалось сохранить профиль qWDTT.")?,
    })
}

pub(crate) fn bridge(profile: &Profile, bootstrap_dns: &str, password: &str) -> Result<Value> {
    let options: Options =
        serde_json::from_value(profile.options.clone()).map_err(|_| "Профиль qWDTT повреждён.")?;
    let host = profile.outbound["server"]
        .as_str()
        .ok_or("В профиле qWDTT нет адреса.")?;
    let port = if options.mode == "raw" {
        options.raw_port.into()
    } else {
        profile.outbound["server_port"]
            .as_u64()
            .ok_or("В профиле qWDTT нет порта.")?
    };
    let peer = if host.contains(':') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    Ok(
        json!({"peer":peer,"password":options.password,"hashes":options.hashes,"mode":options.mode,
        "workers":options.workers,"turn_transport":options.turn_transport,"device_id":options.device_id,
        "go_dns":format!("custom:{bootstrap_dns}"),"socks_user":"sever","socks_pass":password}),
    )
}
