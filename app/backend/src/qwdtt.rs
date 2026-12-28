use crate::{
    models::{Profile, Settings, State, SubscriptionKind},
    Result,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use url::Url;

pub(crate) const WINDOWS_CORE: &str = "qwdtt.exe";
#[cfg(windows)]
pub(crate) const STARTUP_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(120);

#[cfg(windows)]
pub(crate) fn startup_stage(line: &str) -> Option<&'static str> {
    if let Some(stage) = line.strip_prefix("LUNARIS_QWDTT_STAGE ") {
        return match stage.trim() {
            "vk_saved_session" => Some("qWDTT: вход в звонок через сохранённую сессию VK."),
            "vk_browser" => Some("qWDTT: открываем окно браузера для входа в звонок VK."),
            "vk_login" => Some("qWDTT: ожидаем входа в аккаунт VK в открытом браузере."),
            "vk_next_page" => Some("qWDTT: пробуем другой адрес страницы звонка VK."),
            "relay_allocated" => Some("qWDTT: соединение с ретранслятором TURN установлено."),
            "config_requested" => Some("qWDTT: запрашиваем конфигурацию туннеля у сервера."),
            "config_retry" => Some("qWDTT: сервер ещё не вернул конфигурацию. Повторяем запрос через новое соединение."),
            "direct_retry" => Some("qWDTT: пробуем подключиться через порт Direct из профиля."),
            "route_check" => Some("qWDTT: проверяем, какие режимы подключения доступны на сервере."),
            "route_profile" => Some("qWDTT: подключаемся по параметрам профиля VK Teams."),
            "route_direct" => Some("qWDTT: сервер подтвердил режим Direct."),
            "route_raw" => Some("qWDTT: сервер подтвердил режим RAW."),
            "route_dtls" => Some("qWDTT: найден доступный маршрут к порту DTLS."),
            _ => None,
        };
    }
    if line.contains("] Запрос кредов (хеш: vkteams...)") {
        Some("qWDTT: запрашиваем параметры TURN через VK Teams.")
    } else if line.contains("] Запрос кредов (хеш:") {
        Some("qWDTT: запрашиваем параметры звонка VK.")
    } else if line.contains("] Креды OK, TURN:") {
        Some("qWDTT: параметры TURN получены. Подключаемся к ретранслятору.")
    } else if line.contains("[DTLS] Рукопожатие (Handshake)") {
        Some("qWDTT: начинаем рукопожатие DTLS с сервером.")
    } else if line.contains("WRAP_AUTH_TIMEOUT: DTLS timeout") {
        Some("qWDTT: сервер не ответил на рукопожатие DTLS.")
    } else if line.contains("[TURN] Квота relay исчерпана") {
        Some("qWDTT: ретранслятор TURN временно исчерпал квоту соединений.")
    } else {
        None
    }
}

#[cfg(windows)]
pub(crate) fn startup_error(line: &str) -> Option<&'static str> {
    // The carrier can print secrets. Only return fixed messages for terminal failures.
    if let Some(reason) = line.strip_prefix("LUNARIS_QWDTT_VK_ERROR ") {
        return match reason.trim() {
            "teams_unavailable" => Some("Не удалось получить параметры TURN через VK Teams."),
            "invalid_room_code" => Some("VK отклонил код комнаты звонка."),
            "room_unavailable" => Some("VK не нашёл комнату звонка или она закрыта."),
            "room_rejected" => Some("VK отказал во входе в комнату звонка."),
            "verification_required" => Some("Для входа в комнату VK требуется подтверждение."),
            "vk_account_cancelled" => Some("Вход в аккаунт VK для qWDTT был отменён."),
            "vk_account_timeout" => Some("Истекло время ожидания входа в аккаунт VK."),
            "vk_account_login_required" => Some("Сначала войдите в аккаунт VK."),
            "vk_account_browser_unavailable" => {
                Some("Не удалось запустить браузер для входа в VK.")
            }
            "network" => Some("qWDTT не удалось связаться с VK для получения параметров звонка."),
            "credentials_unavailable" => Some("VK не вернул данные TURN для комнаты звонка."),
            _ => None,
        };
    }
    if let Some((_, reason)) = line.split_once("FATAL_AUTH: ") {
        // Rawline appends a generic worker hint after the server's reason.
        return Some(match reason.split(" | ").next()?.trim() {
            "неверный пароль подключения" => {
                "Сервер qWDTT отклонил пароль подключения."
            }
            "срок действия пароля истёк" => {
                "Срок действия пароля qWDTT истёк."
            }
            "пароль привязан к другому устройству" | "достигнут лимит устройств"
            | "доступ запрещён (device_limit)" => {
                "Достигнут лимит устройств qWDTT. Освободите место в профиле или обратитесь к администратору сервера."
            }
            "пароль отключён" | "доступ запрещён (deactivated)" => {
                "Пароль qWDTT отключён на сервере."
            }
            _ => "Сервер qWDTT отказал в доступе.",
        });
    }
    if line.contains("[КЛИЕНТ] Ошибка разбора пира:") {
        Some("Не удалось разрешить адрес сервера qWDTT.")
    } else if line.contains("[qWDTT] Config:") {
        Some("Ядро qWDTT не смогло загрузить конфигурацию.")
    } else {
        None
    }
}

#[derive(Serialize, Deserialize)]
struct Options {
    password: String,
    hashes: Vec<String>,
    workers: u16,
    mode: String,
    #[serde(default)]
    auto_route: bool,
    raw_port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    direct_port: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    diag_key: Option<String>,
    turn_transport: String,
    device_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    obfs: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    vk_anon_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    captcha_mode: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    go_dns: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    custom_turn_ips: Option<String>,
}

pub(crate) fn is_share(link: &str) -> bool {
    link.get(..6)
        .is_some_and(|scheme| scheme.eq_ignore_ascii_case("qwdtt:"))
}

fn dial_address(value: &str) -> bool {
    value
        .trim_matches(['[', ']'])
        .parse::<std::net::IpAddr>()
        .is_ok()
        || value
            .parse::<std::net::SocketAddr>()
            .is_ok_and(|address| address.port() != 0)
}

fn carrier_dns(value: &str) -> Result<String> {
    let invalid = "В ссылке qWDTT указан неверный DNS.";
    let value = value.trim();
    if value.chars().any(char::is_control) {
        return Err(invalid.into());
    }
    if let Some(addresses) = value.strip_prefix("custom:") {
        let normalized: Vec<_> = addresses
            .split(',')
            .map(str::trim)
            .map(|address| {
                address
                    .trim_matches(['[', ']'])
                    .parse::<std::net::IpAddr>()
                    .map(|ip| std::net::SocketAddr::new(ip, 53).to_string())
                    .or_else(|_| {
                        address
                            .parse::<std::net::SocketAddr>()
                            .ok()
                            .filter(|socket| socket.port() != 0)
                            .map(|socket| socket.to_string())
                            .ok_or(invalid)
                    })
            })
            .collect::<std::result::Result<_, _>>()?;
        if normalized.len() > 32 {
            return Err(invalid.into());
        }
        return Ok(format!("custom:{}", normalized.join(",")));
    }
    let valid = match value.split_once(':') {
        Some(("doh", address)) => Url::parse(address).is_ok_and(|url| {
            url.scheme() == "https"
                && url.host_str().is_some()
                && url.username().is_empty()
                && url.password().is_none()
        }),
        _ => matches!(
            value,
            "operator"
                | "yandex"
                | "cloudflare"
                | "google"
                | "doh-yandex"
                | "doh-cloudflare"
                | "doh-google"
        ),
    };
    if valid {
        Ok(value.into())
    } else {
        Err(invalid.into())
    }
}

fn choice(value: Option<&str>, supported: &[&str], label: &str) -> Result<Option<String>> {
    value
        .map(|value| {
            if supported.contains(&value) {
                Ok(value.to_owned())
            } else {
                Err(format!("Неизвестное значение {label} в ссылке qWDTT."))
            }
        })
        .transpose()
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

pub(crate) fn share_url(link: &str) -> Result<Url> {
    let invalid = "Нужна ссылка вида qwdtt://config?…";
    if link.len() > 25000 || link.chars().any(char::is_control) {
        return Err(invalid.into());
    }
    let normalized;
    let link = if link
        .get(..12)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("qwdtt:config"))
    {
        normalized = format!("qwdtt://config{}", &link[12..]);
        normalized.as_str()
    } else {
        link
    };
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
    Ok(url)
}

pub(crate) fn profile(link: &str, source_id: String, device_id: String) -> Result<Profile> {
    let url = share_url(link)?;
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
    if hashes.len() > 6 {
        return Err("В ссылке qWDTT допускается до шести хешей VK-звонков.".into());
    }
    // qWDTT exports Teams profiles with an empty hashes field. Its native
    // client also uses "vkteams" internally in place of a call code.
    if hashes == ["vkteams"] || get("vk_auth_mode") == Some("teams") {
        hashes.clear();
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
        "direct" => "direct",
        _ => return Err("Неизвестный режим qWDTT.".into()),
    };
    let mode = match get("no_dtls") {
        Some("true" | "1") if mode == "wg" => "direct",
        Some("true" | "1" | "false" | "0") | None => mode,
        _ => return Err("В ссылке qWDTT указан неверный параметр no_dtls.".into()),
    };
    let transport = match get("turn_transport") {
        Some("udp") => "udp",
        Some("tcp" | "tls") => "tcp",
        None if matches!(get("turn_tcp"), Some("false" | "0")) => "udp",
        None => "tcp",
        _ => return Err("Для qWDTT выберите транспорт TURN TCP или UDP.".into()),
    };
    let raw_port = get("raw_port")
        .or_else(|| get("raw"))
        .map(port)
        .transpose()?
        .unwrap_or(56003);
    let direct_port = get("direct_port")
        .or_else(|| get("direct"))
        .map(port)
        .transpose()?;
    let diag_key = get("dk")
        .map(|value| value.trim().trim_end_matches('='))
        .filter(|value| value.len() == 43 && URL_SAFE_NO_PAD.decode(value).is_ok())
        .map(str::to_owned);
    // A shared profile can already be bound to the device ID that deployed its server.
    let device_id = match get("device_id").filter(|id| !id.is_empty()) {
        Some(id) if id.len() <= 256 && !id.contains('|') && !id.chars().any(char::is_control) => {
            id.into()
        }
        Some(_) => return Err("Некорректный идентификатор устройства qWDTT.".into()),
        None => device_id,
    };
    let fragment = url.fragment().map(|fragment| {
        let encoded = format!("name={}", fragment.replace('&', "%26").replace('+', "%2B"));
        url::form_urlencoded::parse(encoded.as_bytes())
            .next()
            .unwrap()
            .1
            .into_owned()
    });
    let name = get("name")
        .or(fragment.as_deref())
        .unwrap_or_default()
        .trim();
    let name = if name.is_empty() { "qWDTT" } else { name };
    let custom_turn_ips =
        if let Some(value) = get("custom_turn_ips").filter(|value| !value.trim().is_empty()) {
            let addresses: Vec<_> = value
                .split([',', ';', ' ', '\t', '\r', '\n'])
                .filter(|address| !address.is_empty())
                .collect();
            if addresses.is_empty()
                || addresses.len() > 32
                || !addresses.iter().copied().all(dial_address)
            {
                return Err("В ссылке qWDTT указан неверный адрес TURN.".into());
            }
            Some(addresses.join(","))
        } else {
            None
        };
    let options = Options {
        password: password.into(),
        hashes,
        workers,
        mode: mode.into(),
        auto_route: mode == "wg" && get("mode").is_none(),
        raw_port,
        direct_port,
        diag_key,
        turn_transport: transport.into(),
        device_id,
        obfs: match get("obfs") {
            Some("mix") => Some("unified".into()),
            value => choice(value, &["audio", "video", "unified"], "obfs")?,
        },
        vk_anon_path: choice(get("vk_anon_path"), &["vkcalls", "legacy"], "vk_anon_path")?,
        captcha_mode: choice(get("captcha_mode"), &["auto", "wv", "rjs"], "captcha_mode")?,
        go_dns: get("go_dns")
            .filter(|value| !value.is_empty())
            .map(carrier_dns)
            .transpose()?,
        custom_turn_ips,
    };
    Ok(Profile {
        name: name.chars().filter(|c| !c.is_control()).take(120).collect(),
        outbound: json!({"type":"qwdtt","server":host,"server_port":server_port}),
        source_id: Some(source_id),
        options: serde_json::to_value(options)
            .map_err(|_| "Не удалось сохранить профиль qWDTT.")?,
    })
}

pub(crate) fn teams_only(profile: &Profile) -> bool {
    profile.protocol() == "qwdtt"
        && profile.options["hashes"]
            .as_array()
            .is_some_and(Vec::is_empty)
}

pub(crate) fn auth_mode(profile: &Profile, settings: &Settings) -> &'static str {
    if settings.qwdtt_vk_teams || teams_only(profile) {
        "teams"
    } else if settings.qwdtt_vk_auth {
        "account"
    } else {
        "anonymous"
    }
}

pub(crate) fn bridge(profile: &Profile, settings: &Settings, password: &str) -> Result<Value> {
    let options: Options =
        serde_json::from_value(profile.options.clone()).map_err(|_| "Профиль qWDTT повреждён.")?;
    let host = profile.outbound["server"]
        .as_str()
        .ok_or("В профиле qWDTT нет адреса.")?;
    let automatic = settings.qwdtt_mode == "auto";
    let mode = if automatic {
        options.mode.as_str()
    } else {
        settings.qwdtt_mode.as_str()
    };
    let port = match mode {
        "raw" => options.raw_port.into(),
        "direct" => options.direct_port.unwrap_or(56002).into(),
        _ => profile.outbound["server_port"]
            .as_u64()
            .ok_or("В профиле qWDTT нет порта.")?,
    };
    let peer = if host.contains(':') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    let bridge_mode = if mode == "raw" { "raw" } else { "wg" };
    let auth = auth_mode(profile, settings);
    let (hashes, workers) = if auth == "teams" {
        (Vec::new(), options.workers.clamp(9, 54) / 9 * 9)
    } else {
        (options.hashes, options.workers)
    };
    let mut config = json!({"peer":peer,"password":options.password,"hashes":hashes,"mode":bridge_mode,
        "workers":workers,"turn_transport":options.turn_transport,"device_id":options.device_id,
        "go_dns":options.go_dns.as_deref().unwrap_or("yandex"),"network_dns":[settings.bootstrap_dns],
        "vk_auth_mode":auth,
        "socks_user":"sever","socks_pass":password});
    if mode == "direct" {
        config["no_dtls"] = json!(true);
    } else if automatic && mode == "wg" {
        if let Some(direct_port) = options.direct_port {
            config["direct_fallback_port"] = json!(direct_port);
        }
    }
    if automatic && options.auto_route {
        config["discover_route"] = json!(true);
        config["diag_ports"] = json!(format!(
            "dtls=56000,direct={},raw={}",
            options.direct_port.unwrap_or(56002),
            options.raw_port,
        ));
        if let Some(diag_key) = options.diag_key {
            config["diag_key"] = json!(diag_key);
        }
    }
    let obfs = if auth == "teams" && settings.qwdtt_teams_obfs != "profile" {
        Some(settings.qwdtt_teams_obfs.clone())
    } else {
        options.obfs
    };
    for (key, value) in [
        ("obfs", obfs),
        ("vk_anon_path", options.vk_anon_path),
        ("captcha_mode", options.captcha_mode),
        ("custom_turn_ips", options.custom_turn_ips),
    ] {
        if let Some(value) = value {
            config[key] = json!(value);
        }
    }
    Ok(config)
}

pub(crate) fn restore_share_options(state: &mut State) {
    let mut renamed = HashMap::new();
    for saved in &mut state.profiles {
        if saved.protocol() != "qwdtt" {
            continue;
        }
        let Some(source) = state.subscriptions.iter().find(|subscription| {
            subscription.kind == SubscriptionKind::Qwdtt
                && saved.source_id.as_ref() == Some(&subscription.id)
        }) else {
            continue;
        };
        let Some(device) = saved.options["device_id"]
            .as_str()
            .or(state.qwdtt_device_id.as_deref())
        else {
            continue;
        };
        if let Ok(imported) = profile(&source.url, source.id.clone(), device.to_owned()) {
            if imported.options != saved.options || imported.outbound != saved.outbound {
                let previous = saved.key();
                saved.options = imported.options;
                saved.outbound = imported.outbound;
                renamed.insert(previous, saved.key());
            }
        }
    }
    for (old, new) in &renamed {
        if let Some(reserve) = state.auto_reserve_overrides.remove(old) {
            state.auto_reserve_overrides.entry(new.clone()).or_insert(reserve);
        }
    }
    for key in state
        .selected
        .iter_mut()
        .chain(state.auto_server_result.iter_mut())
        .chain(state.settings.server_exclusions.iter_mut())
    {
        if let Some(updated) = renamed.get(key) {
            key.clone_from(updated);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{bridge, profile, Settings, URL_SAFE_NO_PAD};
    use base64::Engine as _;

    #[test]
    fn teams_accepts_exports_without_calls_and_overrides_account_login() {
        let settings = Settings {
            qwdtt_vk_auth: true,
            ..Default::default()
        };
        for suffix in [
            "",
            "&hashes=",
            "&hashes=vkteams",
            "&vk_auth_mode=teams&hashes=test",
        ] {
            let link = format!("qwdtt://config?peer=qwdtt.example:56000&pass=fixture{suffix}");
            let imported = profile(&link, "source".into(), "device".into()).unwrap();
            assert!(super::teams_only(&imported));
            let config = bridge(&imported, &settings, "local-password").unwrap();
            assert_eq!(config["vk_auth_mode"], "teams");
            assert_eq!(config["hashes"], serde_json::json!([]));
            assert_eq!(config["workers"], 9);
        }
    }

    #[test]
    fn teams_obfs_overrides_only_teams_and_preserves_imported_mode() {
        let link = "qwdtt://config?peer=qwdtt.example&pass=fixture&hashes=room&obfs=video";
        let imported = profile(link, "source".into(), "device".into()).unwrap();
        for (setting, expected) in [
            ("profile", "video"),
            ("audio", "audio"),
            ("video", "video"),
            ("unified", "unified"),
        ] {
            let mut settings = Settings {
                qwdtt_teams_obfs: setting.into(),
                qwdtt_vk_teams: true,
                ..Default::default()
            };
            assert_eq!(
                bridge(&imported, &settings, "local").unwrap()["obfs"],
                expected
            );
            settings.qwdtt_vk_teams = false;
            assert_eq!(
                bridge(&imported, &settings, "local").unwrap()["obfs"],
                "video"
            );
        }
        for mode in ["mix", "unified"] {
            let link = format!("qwdtt://config?peer=qwdtt.example&pass=fixture&obfs={mode}");
            let teams = profile(&link, "source".into(), "device".into()).unwrap();
            let config = bridge(&teams, &Settings::default(), "local").unwrap();
            assert_eq!(config["obfs"], "unified");
        }
    }

    #[test]
    fn teams_switch_preserves_call_profile_and_limits_groups() {
        let mut settings = Settings::default();
        for (workers, expected) in [(1, 9), (26, 18), (54, 54), (162, 54)] {
            let link = format!("qwdtt://config?peer=qwdtt.example:56000&pass=fixture&hashes=room&workers={workers}");
            let imported = profile(&link, "source".into(), "device".into()).unwrap();
            settings.qwdtt_vk_teams = true;
            let config = bridge(&imported, &settings, "local-password").unwrap();
            assert_eq!(config["vk_auth_mode"], "teams");
            assert_eq!(config["hashes"], serde_json::json!([]));
            assert_eq!(config["workers"], expected);
            settings.qwdtt_vk_teams = false;
            let original = bridge(&imported, &settings, "local-password").unwrap();
            assert_eq!(original["vk_auth_mode"], "anonymous");
            assert_eq!(original["hashes"], serde_json::json!(["room"]));
            assert_eq!(original["workers"], workers);
        }
    }

    #[test]
    fn bare_vk_room_code_matches_an_invite_url_and_reaches_the_carrier_unchanged() {
        let code = "oa_Room-name_with_ID";
        let invite = "https%3A%2F%2Fvk.com%2Fcall%2Fjoin%2Foa_Room-name_with_ID";
        let link = |hashes| {
            format!("qwdtt://config?peer=qwdtt.example%3A56002&hashes={hashes}&workers=18&port=9000&pass=fixture")
        };
        for value in [code, invite] {
            let imported = profile(&link(value), "source".into(), "local-device".into()).unwrap();
            let config = bridge(&imported, &Settings::default(), "local-password").unwrap();
            assert_eq!(config["mode"], "raw");
            assert_eq!(config["peer"], "qwdtt.example:56003");
            assert_eq!(config["hashes"], serde_json::json!([code]));
            assert_eq!(config["vk_auth_mode"], serde_json::json!("anonymous"));
            let settings = Settings {
                qwdtt_vk_auth: true,
                ..Default::default()
            };
            let account = bridge(&imported, &settings, "local-password").unwrap();
            assert_eq!(account["vk_auth_mode"], serde_json::json!("account"));
        }
    }

    #[test]
    fn raw_is_the_default_and_automatic_mode_honors_the_imported_profile() {
        let link = "qwdtt://config?peer=%5B2001%3Adb8%3A%3A5%5D%3A443&hashes=fixture&pass=fixture&raw=8443&direct=9443";
        let settings = Settings {
            qwdtt_mode: "auto".into(),
            ..Default::default()
        };
        for (parameters, expected_peer, mode, no_dtls, fallback) in [
            ("", "[2001:db8::5]:443", "wg", None, Some(9443)),
            ("&mode=direct", "[2001:db8::5]:9443", "wg", Some(true), None),
            ("&no_dtls=1", "[2001:db8::5]:9443", "wg", Some(true), None),
            ("&mode=raw", "[2001:db8::5]:8443", "raw", None, None),
            (
                "&direct_port=443",
                "[2001:db8::5]:443",
                "wg",
                None,
                Some(443),
            ),
        ] {
            let imported = profile(
                &format!("{link}{parameters}"),
                "source".into(),
                "device".into(),
            )
            .unwrap();
            let raw = bridge(&imported, &Settings::default(), "local-password").unwrap();
            assert_eq!(raw["mode"], "raw");
            assert_eq!(raw["peer"], "[2001:db8::5]:8443");
            assert!(raw.get("no_dtls").is_none());
            assert!(raw.get("direct_fallback_port").is_none());
            assert!(raw.get("discover_route").is_none());
            let config = bridge(&imported, &settings, "local-password").unwrap();
            assert_eq!(config["peer"], expected_peer);
            assert_eq!(config["mode"], mode);
            assert_eq!(config["no_dtls"].as_bool(), no_dtls);
            assert_eq!(config["direct_fallback_port"].as_u64(), fallback);
        }
    }

    #[test]
    fn exported_profile_keeps_the_diagnostic_key_and_enables_route_discovery() {
        let token = URL_SAFE_NO_PAD.encode([7; 32]);
        let link = format!(
            "qwdtt://config?peer=qwdtt.example%3A56000&hashes=fixture&pass=fixture&dk={token}"
        );
        let imported = profile(&link, "source".into(), "device".into()).unwrap();
        let settings = Settings {
            qwdtt_mode: "auto".into(),
            ..Default::default()
        };
        let config = bridge(&imported, &settings, "local-password").unwrap();
        assert_eq!(config["discover_route"], true);
        assert_eq!(config["diag_ports"], "dtls=56000,direct=56002,raw=56003");
        assert_eq!(config["diag_key"], token);

        let explicit =
            profile(&format!("{link}&mode=wg"), "source".into(), "device".into()).unwrap();
        let config = bridge(&explicit, &settings, "local-password").unwrap();
        assert!(config.get("discover_route").is_none());
    }

    #[cfg(windows)]
    #[test]
    fn carrier_diagnostics_return_fixed_messages_without_provider_secrets() {
        use super::startup_error;
        assert_eq!(
            startup_error("LUNARIS_QWDTT_VK_ERROR invalid_room_code"),
            Some("VK отклонил код комнаты звонка.")
        );
        assert_eq!(
            startup_error("LUNARIS_QWDTT_VK_ERROR private provider output"),
            None
        );
        assert_eq!(
            startup_error("[ВОРКЕР #1] Фатальная ошибка: FATAL_AUTH: неверный пароль подключения"),
            Some("Сервер qWDTT отклонил пароль подключения.")
        );
        assert_eq!(
            startup_error("[КЛИЕНТ] Ошибка разбора пира: lookup private.example: host not found"),
            Some("Не удалось разрешить адрес сервера qWDTT.")
        );
        assert_eq!(
            startup_error("FATAL_AUTH: пароль привязан к другому устройству | неверный пароль подключения или истёк срок действия"),
            startup_error("FATAL_AUTH: достигнут лимит устройств")
        );
        assert!(startup_error("FATAL_AUTH: достигнут лимит устройств")
            .unwrap()
            .contains("лимит устройств"));
        assert_eq!(
            startup_error("FATAL_AUTH: доступ запрещён (deactivated) | private details"),
            Some("Пароль qWDTT отключён на сервере.")
        );
        assert_eq!(
            startup_error("FATAL_AUTH: доступ запрещён (private provider reason)"),
            Some("Сервер qWDTT отказал в доступе.")
        );
        assert_eq!(
            startup_error("[TURN] Retry with private provider credentials"),
            None
        );
    }
}
