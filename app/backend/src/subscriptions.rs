use crate::{
    models::{Profile, State},
    parser::{self, MAX_BODY},
    qwdtt,
    Result,
};
use base64::Engine;
use futures_util::StreamExt;
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

pub fn validate_url(value: &str) -> Result<url::Url> {
    let u = url::Url::parse(value)
        .map_err(|_| "Нужен корректный HTTP/HTTPS URL без userinfo и фрагмента.")?;
    if value.len() > 8192
        || value.chars().any(|c| c.is_whitespace() || c.is_control())
        || !matches!(u.scheme(), "http" | "https")
        || u.host_str().is_none()
        || !u.username().is_empty()
        || u.password().is_some()
        || u.fragment().is_some()
        || u.port() == Some(0)
    {
        return Err("Нужен корректный HTTP/HTTPS URL без userinfo и фрагмента.".into());
    }
    Ok(u)
}
pub fn subscription_url(link: &str) -> Result<String> {
    let error = "После lunaris://import:// укажите ссылку HTTP(S) или qwdtt://config?…";
    if link.len() > 25000 {
        return Err(error.into());
    }
    // Browsers parse `import:` as a host with an empty port and remove its colon.
    let prefix = ["lunaris://import://", "lunaris://import//"]
        .into_iter()
        .find(|prefix| {
            link.get(..prefix.len())
                .is_some_and(|value| value.eq_ignore_ascii_case(prefix))
        })
        .ok_or(error)?;
    let value = &link[prefix.len()..];
    // Keep escapes inside plain URLs intact, including qWDTT passwords.
    let scheme = value.split_once("://").map(|(scheme, _)| scheme);
    let value = if qwdtt::is_share(value)
        || scheme.is_some_and(|s| s.eq_ignore_ascii_case("http") || s.eq_ignore_ascii_case("https"))
    {
        value.into()
    } else {
        parser::decode(value)?
    };
    if qwdtt::is_share(&value) {
        qwdtt::share_url(&value)?;
    } else {
        validate_url(&value).map_err(|_| error)?;
    }
    Ok(value)
}
pub fn title(value: Option<&str>) -> Option<String> {
    let v = value?.trim();
    if v.len() > 2048 {
        return None;
    }
    let decoded = if v
        .get(..7)
        .is_some_and(|s| s.eq_ignore_ascii_case("base64:"))
    {
        String::from_utf8(parser::unbase64(v[7..].trim()).ok()?).ok()?
    } else {
        v.into()
    };
    let s = decoded
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect::<String>()
        .trim()
        .chars()
        .take(100)
        .collect::<String>();
    (!s.is_empty()).then_some(s)
}
pub fn userinfo(value: Option<&str>) -> Value {
    let mut result = json!({});
    if let Some(s) = value.filter(|s| s.len() <= 2048) {
        for item in s.split(';') {
            if let Some((k, v)) = item.split_once('=') {
                let k = k.trim();
                let v = v.trim();
                if ["upload", "download", "total", "expire"].contains(&k)
                    && v.len() <= 20
                    && v.bytes().all(|c| c.is_ascii_digit())
                {
                    if let Ok(n) = v.parse::<u64>() {
                        result[k] = json!(n);
                    }
                }
            }
        }
    }
    result
}
pub fn description(value: Option<&str>) -> Option<String> {
    let value = value?.trim();
    if value.len() > 16384 {
        return None;
    }
    let decoded = if value
        .get(..7)
        .is_some_and(|s| s.eq_ignore_ascii_case("base64:"))
    {
        String::from_utf8(parser::unbase64(value[7..].trim()).ok()?).ok()?
    } else {
        value.into()
    };
    let text = decoded
        .replace("\r\n", "\n")
        .chars()
        .filter(|c| !c.is_control() || matches!(c, '\n' | '\t'))
        .take(4000)
        .collect::<String>()
        .trim()
        .to_string();
    (!text.is_empty()).then_some(text)
}

fn body_description(body: &[u8]) -> Option<String> {
    let text = std::str::from_utf8(body)
        .ok()?
        .trim_start_matches('\u{feff}')
        .trim();
    let decoded;
    let text = if !text.contains("://") && !text.contains("\\://") {
        let compact = text
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect::<String>();
        decoded = String::from_utf8(parser::unbase64(&compact).ok()?).ok()?;
        decoded.as_str()
    } else {
        text
    };
    text.trim_start_matches('\u{feff}')
        .lines()
        .find_map(|line| {
            let (key, value) = line.trim().strip_prefix('#')?.split_once(':')?;
            key.trim()
                .eq_ignore_ascii_case("announce")
                .then(|| description(Some(value)))
                .flatten()
        })
}

pub struct FetchedSubscription {
    pub body: Vec<u8>,
    pub userinfo: Value,
    pub title: Option<String>,
    pub description: Option<String>,
}

/// Model metadata is restricted to public manufacturer/product fields (never host names,
/// serial numbers, MACs or user names), and normalized for an HTTP header.
const MODEL_BYTES: usize = 96;
fn clean_model(raw: &str) -> Option<String> {
    if raw.chars().any(|c| c.is_control()) {
        return None; // bad device metadata must neither inject a header nor abort a fetch
    }
    let raw = raw.trim();
    let placeholder = raw.to_ascii_lowercase();
    if matches!(placeholder.as_str(), "" | "unknown" | "none" | "n/a" | "not specified"
        | "default string" | "system product name" | "system manufacturer" | "to be filled by o.e.m."
        | "to be filled by oem" | "o.e.m." | "oem" | "not applicable" | "invalid") {
        return None;
    }
    let mut name = String::new();
    for ch in raw.chars() {
        let c = if ch.is_alphanumeric() || matches!(ch, '-' | '_' | '.' | '(' | ')' | '+' | '/' | ',') {
            ch
        } else {
            ' '
        };
        if c == ' ' && (name.is_empty() || name.ends_with(' ')) { continue; }
        if name.len() + c.len_utf8() > MODEL_BYTES { break; }
        name.push(c);
    }
    let trimmed = name.trim();
    trimmed.chars().any(char::is_alphanumeric).then(|| trimmed.to_owned())
}
pub(crate) fn device_model_name(manufacturer: &str, model: &str, fallback: &str) -> String {
    let Some(model) = clean_model(model) else { return fallback.to_owned(); };
    let name = match clean_model(manufacturer) {
        Some(brand) if !model.to_lowercase().starts_with(&brand.to_lowercase()) => {
            format!("{brand} {model}")
        }
        _ => model.clone(),
    };
    // A vendor name too long to leave room for the model isn't useful.
    if name.len() <= MODEL_BYTES { name } else { model }
}

pub async fn fetch(value: &str) -> Result<FetchedSubscription> {
    fetch_with_hwid(value, None, None).await
}

pub(crate) async fn fetch_with_hwid(value: &str, hwid: Option<&str>, model: Option<&str>) -> Result<FetchedSubscription> {
    let client = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(20))
        .user_agent(format!("LunarisVPN/{}", crate::VERSION))
        .build()
        .map_err(|_| "Не удалось создать HTTPS-клиент.")?;
    fetch_with_client(value, hwid, model, client).await
}

async fn fetch_with_client(value: &str, hwid: Option<&str>, model: Option<&str>, client: reqwest::Client) -> Result<FetchedSubscription> {
    let mut url = validate_url(value)?;
    let original_https = url.scheme() == "https";
    let origin = url.origin();
    let mut send_hwid = original_https;
    // The custom identifier must never appear in debug output or any unrelated global client.
    let hwid = hwid.map(|value| {
        let mut header = reqwest::header::HeaderValue::from_str(value)
            .map_err(|_| "Некорректный идентификатор подписки.")?;
        header.set_sensitive(true);
        Ok::<_, String>(header)
    }).transpose()?;
    // The model cannot be sent independently of the HWID. Validate again at the wire boundary.
    let model = hwid.as_ref().and(model).and_then(clean_model)
        .and_then(|value| reqwest::header::HeaderValue::from_bytes(value.as_bytes()).ok())
        .map(|mut header| { header.set_sensitive(true); header });
    let operation = async {
        for redirect in 0..=3 {
            let mut request = client
                .get(url.clone())
                .header("Accept", "text/plain")
                .header("Accept-Encoding", "identity");
            if send_hwid {
                if let Some(header) = &hwid {
                    request = request.header("X-HWID", header.clone());
                    if let Some(model) = &model {
                        request = request.header("X-Device-Model", model.clone());
                    }
                }
            }
            let response = request
                .send()
                .await
                .map_err(|_| {
                    "Не удалось загрузить подписку. Проверьте сеть, URL и TLS-сертификат."
                })?;
            if matches!(response.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
                if redirect == 3 {
                    return Err("Слишком много перенаправлений (максимум 3).".into());
                }
                let location = response
                    .headers()
                    .get("location")
                    .and_then(|v| v.to_str().ok())
                    .ok_or("Сервер вернул перенаправление без адреса.")?;
                url = url
                    .join(location)
                    .map_err(|_| "Некорректное перенаправление.")?;
                validate_url(url.as_str())?;
                // Strip both identifying headers for the rest of the chain on crossing any origin boundary,
                // even if a later redirect returns to the original host.
                if url.origin() != origin { send_hwid = false; }
                if original_https && url.scheme() != "https" {
                    return Err(
                        "Подписка перенаправляет HTTPS на HTTP. Обновление отменено.".into(),
                    );
                }
                continue;
            }
            // Some 3x-ui versions return a non-working placeholder node (HTTP 200)
            // on an HWID rejection. Do not replace good cached profiles or retry with a new ID.
            let rejected = |header: &str| response.headers().get(header)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|v| v.eq_ignore_ascii_case("true") || v == "1");
            if rejected("x-hwid-blocked") {
                return Err("Устройство заблокировано провайдером подписки. Предыдущие серверы сохранены.".into());
            }
            if rejected("x-hwid-max-devices-reached") {
                return Err("Достигнут лимит устройств подписки. Предыдущие серверы сохранены.".into());
            }
            if rejected("x-hwid-not-supported") {
                return Err("Подписка требует идентификатор устройства (HWID) по HTTPS. Предыдущие серверы сохранены.".into());
            }
            if !response.status().is_success() {
                return Err(format!(
                    "HTTP {}. Предыдущие серверы сохранены.",
                    response.status().as_u16()
                ));
            }
            if response
                .headers()
                .get("content-type")
                .and_then(|v| v.to_str().ok())
                .is_some_and(|s| s.to_lowercase().contains("html"))
            {
                return Err("Вместо подписки получена HTML-страница.".into());
            }
            if response
                .content_length()
                .is_some_and(|n| n > MAX_BODY as u64)
            {
                return Err("Подписка превышает лимит 2 МиБ.".into());
            }
            let info = userinfo(
                response
                    .headers()
                    .get("subscription-userinfo")
                    .and_then(|v| v.to_str().ok()),
            );
            let name = title(
                response
                    .headers()
                    .get("profile-title")
                    .and_then(|v| v.to_str().ok()),
            );
            let description = description(
                response
                    .headers()
                    .get("announce")
                    .and_then(|v| std::str::from_utf8(v.as_bytes()).ok()),
            );
            let mut stream = response.bytes_stream();
            let mut body = Vec::new();
            while let Some(chunk) = stream.next().await {
                let chunk = chunk.map_err(|_| "Не удалось прочитать подписку.")?;
                if body.len() + chunk.len() > MAX_BODY {
                    return Err("Подписка превышает лимит 2 МиБ.".into());
                }
                body.extend_from_slice(&chunk);
            }
            let description = description.or_else(|| body_description(&body));
            return Ok(FetchedSubscription {
                body,
                userinfo: info,
                title: name,
                description,
            });
        }
        Err("Не удалось получить подписку.".into())
    };
    tokio::time::timeout(Duration::from_secs(20), operation)
        .await
        .map_err(|_| "Истекло время запроса подписки (20 секунд).")?
}
fn signature(p: &Profile, level: u8) -> String {
    let endpoint = json!([
        p.protocol(),
        p.outbound["server"].as_str().unwrap_or("").to_lowercase(),
        p.outbound["server_port"]
    ]);
    let name = json!([p.protocol(), p.name.trim()]);
    match level {
        0 => json!([name, endpoint]).to_string(),
        1 => endpoint.to_string(),
        _ => name.to_string(),
    }
}

pub fn replacement(
    selected: &Profile,
    previous: &[Profile],
    updated: &[Profile],
) -> Option<String> {
    for level in 0..3 {
        let id = signature(selected, level);
        if previous
            .iter()
            .filter(|p| signature(p, level) == id)
            .count()
            != 1
        {
            continue;
        }
        let candidates: Vec<_> = updated
            .iter()
            .filter(|p| signature(p, level) == id)
            .collect();
        if candidates.len() == 1 {
            return Some(candidates[0].key());
        }
    }
    None
}
// Exact identities win. Fuzzy matches must be unique on BOTH sides, and no new server
// may inherit preferences from two different servers. Build indexes once, not once per setting.
fn changed_keys(old: &[Profile], new: &[Profile], new_keys: &HashSet<String>, allow_name_only: bool) -> HashMap<String, String> {
    let old_keys: Vec<_> = old.iter().map(Profile::key).collect();
    if old_keys.iter().all(|k| new_keys.contains(k)) || new.is_empty() { return HashMap::new(); }
    let next_keys: Vec<_> = new.iter().map(Profile::key).collect();
    let mut used: HashSet<_> = old_keys.iter().filter(|k| new_keys.contains(*k)).cloned().collect();
    let mut moved = HashMap::new();
    for level in 0..(if allow_name_only { 3 } else { 2 }) {
        let unique = |list: &[Profile]| {
            let mut signatures = HashMap::<String, Option<usize>>::new();
            for (index, p) in list.iter().enumerate() {
                signatures.entry(signature(p, level)).and_modify(|slot| *slot = None).or_insert(Some(index));
            }
            signatures
        };
        let next = unique(new);
        for (marker, idx) in unique(old) {
            let Some(i) = idx else { continue };
            let Some(Some(j)) = next.get(&marker) else { continue };
            let key = &old_keys[i];
            if new_keys.contains(key) || moved.contains_key(key) { continue; }
            let candidate = &next_keys[*j];
            if used.insert(candidate.clone()) { moved.insert(key.clone(), candidate.clone()); }
        }
    }
    moved
}

pub fn replace_profiles(state: &mut State, id: &str, profiles: Vec<Profile>) {
    replace_profile_set(state, id, profiles, true);
}

/// A replacement address can belong to a different provider. A shared display name such
/// as "Sweden" is not sufficient proof that two different endpoints represent one server.
pub(crate) fn retained_by_candidate(state: &State, id: &str, new: &[Profile]) -> usize {
    let old: Vec<_> = state.profiles.iter().filter(|p| p.source_id.as_deref() == Some(id)).cloned().collect();
    let next: HashSet<_> = new.iter().map(Profile::key).collect();
    let exact: HashSet<_> = old.iter().map(Profile::key).filter(|k| next.contains(k)).collect();
    exact.len() + changed_keys(&old, new, &next, false).len()
}

pub(crate) fn replace_verified_profiles(state: &mut State, id: &str, profiles: Vec<Profile>) {
    replace_profile_set(state, id, profiles, false);
}

fn replace_profile_set(state: &mut State, id: &str, profiles: Vec<Profile>, allow_name_only: bool) {
    let previous: Vec<_> = state
        .profiles
        .iter()
        .filter(|p| p.source_id.as_deref() == Some(id))
        .cloned()
        .collect();
    let previous_keys: HashSet<_> = previous.iter().map(Profile::key).collect();
    let updated_keys: HashSet<_> = profiles.iter().map(Profile::key).collect();
    let moved = changed_keys(&previous, &profiles, &updated_keys, allow_name_only);
    for key in state
        .selected
        .iter_mut()
        .chain(state.settings.server_exclusions.iter_mut())
        .chain(state.auto_allowed_profiles.iter_mut())
    {
        if updated_keys.contains(key) {
            continue;
        }
        if let Some(updated) = moved.get(key) { *key = updated.clone(); }
    }
    let prefix = format!("{id}:");
    let mut seen = HashSet::new();
    state.settings.server_exclusions.retain(|key|
        (allow_name_only || !key.starts_with(&prefix) || updated_keys.contains(key)) && seen.insert(key.clone())
    );
    // Keep an explicit priority across a unique profile replacement only. Never
    // transfer it to a different source or guess among ambiguous duplicates.
    let mut relocated = Vec::new();
    state.auto_reserve_overrides.retain(|key, reserve| {
        if !key.starts_with(&prefix) || updated_keys.contains(key) { return true; }
        if let Some(new) = moved.get(key) { relocated.push((new.clone(), *reserve)); }
        false
    });
    for (key, reserve) in relocated { state.auto_reserve_overrides.entry(key).or_insert(reserve); }
    // A provider can rotate a credential without changing the displayed server. Transfer a
    // manual transport setting only to its unique replacement within this subscription.
    let mut transports = Vec::new();
    state.settings.profile_transports.retain(|key, prefs| {
        if !key.starts_with(&prefix) || updated_keys.contains(key) { return true; }
        if let Some(new) = moved.get(key) {
            transports.push((new.clone(), prefs.clone()));
            false
        } else {
            // A routine refresh may omit a temporarily unavailable server; retain its
            // historical exact-key preference, as before. An explicit URL replacement
            // retires these unmatched keys after showing their count to the user.
            allow_name_only
        }
    });
    for (key, prefs) in transports { state.settings.profile_transports.entry(key).or_insert(prefs); }
    let mut allowed_seen = HashSet::new();
    state.auto_allowed_profiles.retain(|key| (!key.starts_with(&prefix) || updated_keys.contains(key)) && allowed_seen.insert(key.clone()));
    if state
        .auto_server_result
        .as_ref()
        .is_some_and(|key| previous_keys.contains(key) && !updated_keys.contains(key))
    {
        state.auto_server_result = None;
    }
    if !allow_name_only && state.selected.as_ref().is_some_and(|k|
        previous_keys.contains(k) && !updated_keys.contains(k)) {
        // If a server really disappeared, remain within the subscription the user
        // edited. Never silently select the first profile in an unrelated provider.
        state.selected = profiles.first().map(Profile::key);
    }
    state
        .profiles
        .retain(|p| p.source_id.as_deref() != Some(id));
    state.profiles.extend(profiles);
    if !state
        .profiles
        .iter()
        .any(|p| Some(p.key()) == state.selected)
    {
        state.selected = state.profiles.first().map(Profile::key);
    }
}
pub fn b64(data: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn announcements_decode_utf8_preserve_lines_and_bound_untrusted_text() {
        let text = "Описание подписки\nНовости от создателя 🌙";
        assert_eq!(description(Some(text)).as_deref(), Some(text));
        assert_eq!(
            description(Some(&format!("BASE64:{}", b64(text.as_bytes())))).as_deref(),
            Some(text)
        );
        assert_eq!(
            description(Some(" text\r\nsecond\0\u{7f} ")).as_deref(),
            Some("text\nsecond")
        );
        for value in [None, Some("  "), Some("base64:%%%"), Some("base64:/w==")] {
            assert_eq!(description(value), None);
        }
        assert_eq!(
            description(Some(&"я".repeat(5000)))
                .unwrap()
                .chars()
                .count(),
            4000
        );
        assert_eq!(description(Some(&"x".repeat(16385))), None);
    }

    #[test]
    fn announcements_support_plain_and_base64_subscription_comments() {
        let body = format!(
            "\u{feff}#other: ignored\n#Announce: base64:{}\ntrojan://secret@example.com",
            b64("Текст\nВторая строка".as_bytes())
        );
        assert_eq!(
            body_description(body.as_bytes()).as_deref(),
            Some("Текст\nВторая строка")
        );
        assert_eq!(
            body_description(b64(body.as_bytes()).as_bytes()).as_deref(),
            Some("Текст\nВторая строка")
        );
        assert_eq!(
            body_description(b"#announce: Plain announcement\ntrojan://secret@example.com")
                .as_deref(),
            Some("Plain announcement")
        );
        assert_eq!(
            body_description(b"trojan://secret@example.com#announce: ignored"),
            None
        );
    }
}

#[cfg(test)]
mod hwid_tests;
