//! Automatic ordinary outbound selection. A recipe tests a concrete core and one
//! transport variant, never changes imported profiles or manual settings.
use crate::{
    config,
    engine::{Host, Log},
    latency::Latency,
    models::{AutomaticCoreConfig, AutomaticCoreRecipe as Recipe, Profile, Settings},
    proxy_ping::{self, ProxyTiming},
    transport_preferences::{TransportPreferences, Wire},
    Result,
};
use futures_util::StreamExt;
use sha2::{Digest, Sha256};
use std::{collections::BTreeMap, time::Duration};
use tokio::time::{timeout, timeout_at, Instant};

pub(super) fn ordinary(profile: &Profile) -> bool {
    matches!(profile.protocol(), "vless" | "trojan" | "hysteria2")
}

pub(super) const ORDER: [Recipe; 9] = [
    Recipe::Sing,
    Recipe::SingFragment,
    Recipe::SingMux,
    Recipe::Concord,
    Recipe::Mihomo,
    Recipe::MihomoMux,
    Recipe::Hybrid,
    Recipe::HybridFragment,
    Recipe::HybridMux,
];

// Server discovery is independent of the order for a manually selected profile.
pub(super) const SERVER_ORDER: [Recipe; 9] = [
    Recipe::Hybrid,
    Recipe::Sing,
    Recipe::SingFragment,
    Recipe::SingMux,
    Recipe::Concord,
    Recipe::Mihomo,
    Recipe::MihomoMux,
    Recipe::HybridFragment,
    Recipe::HybridMux,
];

pub(super) fn server_order(settings: &Settings) -> [Recipe; SERVER_ORDER.len()] {
    let mut order = SERVER_ORDER;
    if settings.fast_auto_server {
        // Promote plain Mihomo while retaining the normal fallback order.
        let index = order.iter().position(|&r| r == Recipe::Mihomo).unwrap();
        order[..=index].rotate_right(1);
    }
    order
}

impl Recipe {
    pub(super) fn next_stage(self) -> usize {
        ORDER.iter().position(|&r| r == self).expect("recipe appears in ORDER") + 1
    }

    pub(super) fn core(self) -> &'static str {
        match self {
            Self::Concord => "concord",
            Self::Mihomo | Self::MihomoMux => "mihomo",
            Self::Sing | Self::SingFragment | Self::SingMux => "sing-box-only",
            Self::Hybrid | Self::HybridFragment | Self::HybridMux => "sing-box",
        }
    }
    pub(super) fn fragment(self) -> bool {
        matches!(self, Self::SingFragment | Self::HybridFragment)
    }
    pub(super) fn mux(self) -> &'static str {
        match self {
            Self::MihomoMux | Self::SingMux => "smux",
            Self::HybridMux => "xray",
            _ => "off",
        }
    }
    pub(super) fn description(self) -> &'static str {
        match self {
            Self::Concord => "Concord (обычный режим)",
            Self::Mihomo => "Mihomo (обычный режим)",
            Self::MihomoMux => "Mihomo (MUX)",
            Self::Sing => "sing-box (обычный режим)",
            Self::SingFragment => "sing-box (фрагментация)",
            Self::SingMux => "sing-box (MUX)",
            Self::Hybrid => "sing-box / Xray (обычный режим)",
            Self::HybridFragment => "sing-box / Xray (фрагментация)",
            Self::HybridMux => "sing-box / Xray (MUX)",
        }
    }
    fn expected_wire(self) -> Wire {
        match self.core() {
            "concord" | "mihomo" => Wire::Mihomo,
            "sing-box-only" => Wire::Sing,
            _ => Wire::Xray,
        }
    }
    fn label(self) -> &'static str {
        match self {
            Self::Concord => "Проверяем Concord…",
            Self::Mihomo => "Проверяем Mihomo…",
            Self::MihomoMux => "Проверяем Mihomo с MUX…",
            Self::Sing => "Проверяем sing-box…",
            Self::SingFragment => "Проверяем sing-box с фрагментацией…",
            Self::SingMux => "Проверяем sing-box с MUX…",
            Self::Hybrid => "Проверяем sing-box / Xray…",
            Self::HybridFragment => "Проверяем sing-box / Xray с фрагментацией…",
            Self::HybridMux => "Проверяем sing-box / Xray с MUX…",
        }
    }
    /// Keep a user's configured ranges/stream counts when relevant, but test just
    /// this variant. Never modify their saved transport preferences.
    pub(super) fn apply(self, target: &mut Settings, p: &Profile) {
        target.core = self.core().into();
        target.automatic_strict_hybrid =
            matches!(self, Self::Hybrid | Self::HybridFragment | Self::HybridMux);
        let key = p.key();
        let mut transport = target
            .profile_transports
            .remove(&key)
            .unwrap_or_else(TransportPreferences::default);
        transport.fragment = self.fragment();
        transport.mux = self.mux().into();
        if transport.fragment || transport.mux != "off" {
            target.profile_transports.insert(key, transport);
        }
    }
}

#[cfg(test)]
pub(super) fn candidate(
    profile: &Profile,
    settings: &Settings,
    recipe: Recipe,
    android: bool,
    concord_installed: bool,
) -> Option<Settings> {
    candidate_result(profile, settings, recipe, android, concord_installed).ok()
}

fn candidate_result(
    profile: &Profile, settings: &Settings, recipe: Recipe,
    android: bool, concord_installed: bool,
) -> std::result::Result<Settings, &'static str> {
    if !ordinary(profile) {
        return Err("тип сервера не поддерживает перебор обычных ядер");
    }
    if recipe == Recipe::Concord && !concord_installed {
        return Err("Concord не установлен или недоступен");
    }
    if recipe.core() == "mihomo" && profile.xray_grpc() {
        return Err("транспорт gRPC требует Xray");
    }
    let mut trial = settings.clone();
    recipe.apply(&mut trial, profile);
    // Verify that the exact implementation is actually selected. Hybrid adapters
    // may use native sing-box for some profiles, which is not an Xray trial.
    let wire = if android {
        let doc = config::android(profile, &trial, "plan", "plan").map_err(|e| config_reason(&e))?;
        if doc.get("sever_concord").is_some() {
            if recipe != Recipe::Concord {
                return Err("конфигурация использует другое ядро");
            }
            Wire::Mihomo
        } else if doc.get("sever_mihomo").is_some() {
            if recipe.core() != "mihomo" {
                return Err("конфигурация использует другое ядро");
            }
            Wire::Mihomo
        } else if doc.get("sever_xray").is_some() {
            Wire::Xray
        } else {
            Wire::Sing
        }
    } else {
        let mut proxy = trial.clone();
        proxy.mode = "proxy".into();
        if recipe == Recipe::Concord {
            config::concord(profile, &proxy, "plan", None).map_err(|e| config_reason(&e))?;
            Wire::Mihomo
        } else if recipe.core() == "mihomo" {
            config::mihomo(profile, &proxy, "plan", None).map_err(|e| config_reason(&e))?;
            Wire::Mihomo
        } else {
            let sidecar = config::xray_for_sing_box(profile, "plan", &proxy, None).map_err(|e| config_reason(&e))?;
            config::sing_box(
                profile,
                &proxy,
                "plan",
                false,
                sidecar.as_ref().map(|_| config::sidecar(0, "plan")),
                None,
            )
            .map_err(|e| config_reason(&e))?;
            if sidecar.is_some() {
                Wire::Xray
            } else {
                Wire::Sing
            }
        }
    };
    if wire == recipe.expected_wire() { Ok(trial) } else { Err("конфигурация использует другое ядро") }
}

pub(super) fn diagnostic(log: &Log, text: impl AsRef<str>) {
    log.lock().unwrap_or_else(|e| e.into_inner())
        .add(&format!("[Автоподбор ядра] {}", text.as_ref()));
}

fn config_reason(error: &str) -> &'static str {
    match classify(error) {
        "requires_hybrid" => "профиль требует Xray",
        "concord_reality_unsupported" => "параметры REALITY не поддерживаются",
        _ => "несовместимые параметры протокола или транспорта",
    }
}

/// Native diagnostics can contain passwords, hosts, user labels, config and
/// URLs. Only fixed categories may reach this console path.
pub(super) fn failure_reason(error: &str) -> &'static str {
    match classify(error) {
        "permission_denied" => return "не выдано разрешение VPN",
        "service_incompatible" => return "проблема со службой Lunaris",
        "traffic_blocked" => return "трафик заблокирован защитой",
        "https_failed" => return "сервер не прошёл проверку HTTPS",
        "device_settings" => return "проверьте настройки VPN на устройстве",
        "system_proxy" => return "проверьте настройки системного прокси",
        "port_busy" => return "локальный порт занят",
        "timeout" => return "истекло время ожидания ответа",
        "no_compatible_core" => return "совместимых ядер нет",
        "all_cores_failed" => return "ни один способ не прошёл проверку",
        "servers_unreachable" => return "ни один сервер не прошёл проверку",
        "no_target" | "no_eligible_servers" | "no_servers" => return "нет доступного сервера",
        "concord_reality_unsupported" => return "параметры REALITY не поддерживаются",
        "requires_hybrid" => return "профиль требует Xray",
        _ => {}
    }
    let lower = error.to_lowercase();
    if error == super::server_priority::INCOMPLETE {
        return "проверка не завершена для всех серверов";
    }
    if super::server_priority::must_stop(error) {
        return "проверка отменена, настройки изменились или дальнейшие попытки запрещены";
    }
    if lower.contains("dns") || lower.contains("lookup") || lower.contains("resolve") {
        return "ошибка DNS";
    }
    if lower.contains("tls") || lower.contains("handshake") || lower.contains("certificate") {
        return "ошибка защищённого соединения";
    }
    if lower.contains("refused") || lower.contains("reset") || lower.contains("unreachable")
        || lower.contains("network") || lower.contains("соединен") {
        return "сетевое соединение не установлено";
    }
    "проверка подключения завершилась ошибкой"
}

fn sample_reason(result: &Latency) -> &'static str {
    result.error.as_deref().map(failure_reason).unwrap_or("нет корректного ответа")
}

/// Emit a terminal cancellation only if the asynchronous operation is dropped
/// before returning (e.g. a user disconnects or starts another selection).
struct Trace<'a> {
    log: Option<&'a Log>,
    title: &'static str,
    finished: bool,
}
impl<'a> Trace<'a> {
    fn new(log: Option<&'a Log>, title: &'static str) -> Self {
        Self { log, title, finished: false }
    }
    fn line(&self, detail: impl AsRef<str>) {
        if let Some(log) = self.log {
            diagnostic(log, format!("{}: {}", self.title, detail.as_ref()));
        }
    }
    fn finish(&mut self, detail: impl AsRef<str>) {
        self.line(detail);
        self.finished = true;
    }
}
impl Drop for Trace<'_> {
    fn drop(&mut self) {
        if !self.finished {
            self.line("подбор отменён до завершения");
        }
    }
}

fn responds(result: &Latency) -> bool {
    result.error.is_none()
        && result
            .milliseconds
            .is_some_and(|ms| ms.is_finite() && ms >= 0.0)
}
pub(super) const NO_COMPATIBLE: &str = "Нет совместимых ядер для выбранного сервера.";
pub(super) const ALL_FAILED: &str = "Не удалось подключиться ни одним из подходящих способов. Проверьте интернет или выберите другой сервер.";
pub(super) const UNREACHABLE: &str = "Ни один VPN-сервер не ответил при автоподборе.";

pub(super) fn fingerprint(profile: &Profile, settings: &Settings, android: bool) -> String {
    // Includes actual settings used for the connection (including resolved DNS),
    // profile content, local platform and core versions, in the encrypted vault.
    // Other profiles' transport preferences cannot affect this configuration.
    let mut scoped = settings.clone();
    scoped
        .profile_transports
        .retain(|key, _| key == &profile.key());
    let bytes = serde_json::to_vec(&(
        "ordinary-recipe-v4",
        android,
        crate::SING_BOX,
        crate::LIBBOX,
        crate::MIHOMO,
        crate::XRAY,
        crate::concord_package::package_version(android),
        profile.key(),
        &profile.outbound,
        &profile.options,
        scoped,
    ))
    .unwrap_or_default();
    format!("{:x}", Sha256::digest(bytes))
}
pub(super) fn record(
    profile: &Profile,
    settings: &Settings,
    android: bool,
    recipe: Recipe,
) -> AutomaticCoreConfig {
    AutomaticCoreConfig {
        recipe,
        fingerprint: fingerprint(profile, settings, android),
    }
}
pub(super) fn applies(
    entry: &AutomaticCoreConfig,
    profile: &Profile,
    settings: &Settings,
    android: bool,
) -> bool {
    entry.fingerprint == fingerprint(profile, settings, android)
}
#[cfg(test)]
fn recipes(
    profile: &Profile,
    settings: &Settings,
    android: bool,
    cached: Option<&AutomaticCoreConfig>,
    concord_installed: bool,
) -> Vec<(Recipe, Settings, bool)> {
    let saved = cached.filter(|entry| applies(entry, profile, settings, android)).map(|e| e.recipe);
    ORDER.into_iter().map(|r| (r, Some(r) == saved))
        .filter_map(|(r, saved)| {
            candidate(profile, settings, r, android, concord_installed).map(|s| (r, s, saved))
        })
        .collect()
}

pub(super) async fn choose(
    host: &dyn Host,
    profile: &Profile,
    settings: &Settings,
    tested: Option<&AutomaticCoreConfig>,
    from: usize,
    skip: Option<Recipe>,
    cached: Option<&AutomaticCoreConfig>,
    concord_check: impl std::future::Future<Output = bool>,
    stage: impl Fn(&'static str),
    log: Option<&Log>,
) -> Result<(AutomaticCoreConfig, Settings)> {
    let mut trace = Trace::new(log, "Выбранный сервер");
    let protocol = match profile.protocol() {
        "vless" => "VLESS",
        "trojan" => "Trojan",
        "hysteria2" => "Hysteria2",
        _ => "другой протокол",
    };
    trace.line(format!("начинаем проверку ({protocol})"));
    // A prior successful rank still needs isolated certification. A saved
    // recipe is recognized only at its regular stage and with a matching fingerprint.
    let tested_valid = tested.filter(|entry| applies(entry, profile, settings, host.android()));
    let cached_valid = cached.filter(|entry| applies(entry, profile, settings, host.android()));
    if tested.is_some() && tested_valid.is_none() {
        trace.line("результат проверки списка устарел, проверяем заново");
    }
    if cached.is_some() && cached_valid.is_none() {
        trace.line("сохранённая конфигурация устарела, проверяем заново");
    }
    // A same-attempt rank is certified in isolation and never spills into
    // lower stages before the caller tries the other winners of this stage.
    // Saved results are hints, not permission to jump ahead of native sing-box.
    let ordered = ORDER.into_iter().skip(from).filter(|r| Some(*r) != skip)
        .filter(|r| tested_valid.is_none_or(|v| v.recipe == *r))
        .map(|r| (r, if tested_valid.is_some() { "повторная проверка" }
            else if cached_valid.is_some_and(|v| v.recipe == r) { "сохранённая конфигурация" }
            else { "этап" }));
    let mut tried = false;
    tokio::pin!(concord_check);
    for (recipe, origin) in ordered {
        // Verifying an installed optional binary may hash tens of megabytes.
        // Do not even poll this future unless its unique stage is reached.
        let concord_installed = recipe == Recipe::Concord && concord_check.as_mut().await;
        let trial = match candidate_result(profile, settings, recipe, host.android(), concord_installed) {
            Ok(trial) => trial,
            Err(reason) => {
                trace.line(format!("{origin} {} — пропущен: {reason}", recipe.description()));
                continue;
            }
        };
        tried = true;
        stage(if origin == "сохранённая конфигурация" {
            "Проверяем сохранённую конфигурацию…"
        } else {
            recipe.label()
        });
        trace.line(format!("{origin} {} — проверяем", recipe.description()));
        let reply = timeout(Duration::from_secs(48), host.probe(profile, &trial)).await;
        match reply {
            Ok(result) if responds(&result) => {
                trace.finish(format!("{} — проверка успешна, кандидат для подключения", recipe.description()));
                return Ok((record(profile, settings, host.android(), recipe), trial));
            }
            Ok(result) => {
                let reason = sample_reason(&result);
                trace.line(format!("{} — ошибка: {reason}", recipe.description()));
                if let Some(error) = result.error.as_deref().filter(|e| super::server_priority::must_stop(e)) {
                    trace.finish("дальнейшие попытки остановлены");
                    return Err(super::server_priority::stopped_probe(error));
                }
            }
            Err(_) => trace.line(format!("{} — тайм-аут проверки (48 с)", recipe.description())),
        }
    }
    if !tried {
        trace.finish("совместимых ядер нет");
        Err(NO_COMPATIBLE.into())
    } else {
        trace.finish("ни один способ не прошёл проверку");
        Err(ALL_FAILED.into())
    }
}

/// Rank servers on the first working recipe. Then compare remaining cores
/// only for the fastest responder, keeping the original stage for retries.
pub(super) async fn rank(
    host: &dyn Host,
    profiles: Vec<(String, Profile)>,
    settings: &Settings,
    timing: ProxyTiming,
    proxy_timeout_secs: Option<u64>,
    concord_check: impl std::future::Future<Output = bool>,
    stages: std::ops::Range<usize>,
    rejected: Option<(&str, Recipe)>,
    log: &Log,
) -> Result<super::server_priority::Ranking> {
    let mut trace = Trace::new(Some(log), "Проверка списка серверов");
    trace.line(format!("кандидатов: {}", profiles.len()));
    let mut failures: BTreeMap<String, Latency> = BTreeMap::new();
    let all_stages = stages.end == SERVER_ORDER.len();
    let order = server_order(settings);
    let compare = stages.start == 0 && all_stages;
    let mut winner = None;
    let mut fallback = None;
    let mut measured: BTreeMap<String, (f64, AutomaticCoreConfig)> = BTreeMap::new();
    let mut complete = true;
    let mut resume = None;
    let deadline = Instant::now() + Duration::from_secs(100);
    tokio::pin!(concord_check);
    'round: for next in stages {
        let recipe = order[next];
        if let Some((_, core)) = &winner {
            if recipe.core() == *core { continue; }
        }
        let concord_installed = recipe == Recipe::Concord && concord_check.as_mut().await;
        let mut skipped = BTreeMap::new();
        let group: Vec<_> = profiles.iter().filter_map(|(key,p)| {
            if winner.as_ref().is_some_and(|(selected, _)| selected != key) { return None; }
            if rejected == Some((key.as_str(), recipe)) { return None; }
            match candidate_result(p, settings, recipe, host.android(), concord_installed) {
                Ok(_) => Some((key.clone(), p.clone())),
                Err(reason) => { *skipped.entry(reason).or_insert(0usize) += 1; None }
            }
        }).collect();
        for (reason, count) in skipped {
            trace.line(format!("{} — пропущено вариантов: {count}; {reason}", recipe.description()));
        }
        if group.is_empty() { continue; }
        trace.line(format!("этап {} — {}, проверяем кандидатов: {}", next + 1, recipe.description(), group.len()));
        let mut good = 0usize;
        let mut problems: BTreeMap<&'static str, usize> = BTreeMap::new();
        let mut probe_settings = settings.clone();
        probe_settings.fast_rank_probe = settings.fast_auto_server;
        // Only the probe copy uses the estimate. Fingerprints, final VPN
        // verification and saved preferences always use the original settings.
        if let Some(seconds) = proxy_timeout_secs {
            probe_settings.server_timeout_secs = seconds;
        }
        let width = probe_settings.probe_width();
        let mut remaining = group.into_iter();
        let mut timed_out = Vec::new();
        loop {
            let batch: Vec<_> = remaining.by_ref().take(width).collect();
            if batch.is_empty() {
                if good > 0 || timed_out.is_empty() { break; }
                // Retry only short timeouts, once, within the original deadline.
                probe_settings.server_timeout_secs = settings.server_timeout_secs;
                trace.line(format!("Повторная проверка после тайм-аута: {}, лимит {} с",
                    timed_out.len(), settings.server_timeout_secs));
                remaining = std::mem::take(&mut timed_out).into_iter();
                continue;
            }
            let mut trial = probe_settings.clone();
            for (_, p) in &batch {
                recipe.apply(&mut trial, p);
            }
            let mut stream =
                proxy_ping::measurements(timing, host, batch.clone(), &trial, None);
            let mut pending: std::collections::BTreeSet<_> =
                batch.iter().map(|(key, _)| key.as_str()).collect();
            loop {
                match timeout_at(deadline, stream.next()).await {
                    Ok(Some((key, result))) => {
                        if !pending.remove(key.as_str()) {
                            continue;
                        }
                        if let Some(error) = result
                            .error
                            .as_deref()
                            .filter(|e| super::server_priority::must_stop(e))
                        {
                            trace.finish(format!("{} — проверка остановлена: {}", recipe.description(), failure_reason(error)));
                            return Err(super::server_priority::stopped_probe(error));
                        }
                        if !responds(&result) {
                            if trial.server_timeout_secs < settings.server_timeout_secs
                                && result.error.as_deref() == Some(crate::latency::HTTP_TIMEOUT)
                            {
                                if let Some(entry) = batch.iter().find(|(k, _)| k == &key) {
                                    timed_out.push(entry.clone());
                                }
                            }
                            *problems.entry(sample_reason(&result)).or_default() += 1;
                            failures.insert(key, result);
                        } else {
                            good += 1;
                            if let Some((_, p)) = batch.iter().find(|(k, _)| k == &key) {
                                let ms = result.milliseconds.unwrap();
                                if measured.get(&key).is_none_or(|(best, _)| ms < *best) {
                                    if fallback.is_none() {
                                        fallback = measured.get(&key).map(|(_, c)| (key.clone(), c.clone()));
                                    }
                                    measured.insert(key, (ms, record(p, settings, host.android(), recipe)));
                                }
                            }
                        }
                    }
                    Ok(None) => {
                        if !pending.is_empty() {
                            complete = false;
                            *problems.entry("нет результата проверки").or_default() += pending.len();
                        }
                        break;
                    }
                    Err(_) => {
                        complete = false;
                        trace.line(format!("{} — достигнут общий тайм-аут подбора (100 с); успешных проверок на этапе: {good}", recipe.description()));
                        break 'round;
                    }
                }
            }
        }
        let failed = problems.values().sum::<usize>();
        let details = problems.into_iter().map(|(reason, count)| format!("{reason}: {count}")).collect::<Vec<_>>().join("; ");
        trace.line(format!("{} — успешных: {good}, проблем: {failed}{}", recipe.description(),
            if details.is_empty() { String::new() } else { format!(" ({details})") }));
        if winner.is_none() && !measured.is_empty() {
            resume = (next + 1 < SERVER_ORDER.len()).then_some(next + 1);
            if settings.fast_auto_server && recipe == Recipe::Mihomo {
                trace.line("Mihomo доступен, пропускаем сравнение ядер");
                break;
            }
            if !compare { break; }
            winner = profiles.iter()
                .filter_map(|(key, _)| measured.get(key).map(|(ms, _)| (key, ms)))
                .min_by(|a, b| a.1.total_cmp(b.1))
                .map(|(key, _)| (key.clone(), recipe.core()));
            trace.line("сервер выбран, сравниваем задержку через остальные ядра");
        }
    }
    let mut ranked = super::server_priority::Ranking { complete, resume, fallback, ..Default::default() };
    // Untried lower stages (including an active native winner elsewhere)
    // cannot certify failures for the ping cache or authorize reserve fallback.
    if measured.is_empty() && complete && all_stages {
        for (key, _) in &profiles {
            ranked.samples.insert(key.clone(), failures.remove(key).unwrap_or_else(|| Latency::error(NO_COMPATIBLE)));
        }
    }
    for (key, (ms, recipe)) in measured {
        ranked.samples.insert(key.clone(), Latency::ok(ms));
        ranked.recipes.insert(key, recipe);
    }
    trace.finish(format!("рабочих конфигураций: {}; {}", ranked.recipes.len(),
        if complete { "проверка списка закончена" } else { "проверка списка не завершена полностью" }));
    Ok(ranked)
}

/// Stable, non-sensitive UI identifier. Raw diagnostics may contain addresses
/// or paths, so the Lite UI only receives this classification for display.
pub(super) fn classify(error: &str) -> &'static str {
    let text = error.to_lowercase();
    if text.contains("concord")
        && text.contains("reality")
        && (text.contains("не поддерживает") || text.contains("не может"))
    {
        return "concord_reality_unsupported";
    }
    if error.contains("«sing-box / Xray»") {
        return "requires_hybrid";
    }
    if error == NO_COMPATIBLE {
        return "no_compatible_core";
    }
    if error == ALL_FAILED {
        return "all_cores_failed";
    }
    if error == UNREACHABLE {
        return "servers_unreachable";
    }
    if text.contains("трафик заблокирован") || text.contains("трафик блокируется")
    {
        return "traffic_blocked";
    }
    if text.contains("добавьте подписку") {
        return "no_servers";
    }
    if text.contains("сервер уже удалён") || text.contains("список серверов изменился")
    {
        return "no_target";
    }
    if text.contains("в выбранном источнике нет серверов")
        || text.contains("исключены из автоподбора")
    {
        return "no_eligible_servers";
    }
    if text.contains("сервер не прошёл проверку https")
        || text.contains("https через vpn недоступен")
        || text.contains("https-проверка vpn не завершилась")
    {
        return "https_failed";
    }
    if text.contains("локальный порт занят") || text.contains("локальный порт управления занят") {
        return "port_busy";
    }
    if text.contains("не удалось создать android vpn-туннель")
        || text.contains("не удалось создать vpn-туннель flclashcore")
    {
        return "device_settings";
    }
    if text.contains("настройки системного прокси")
        || text.contains("изменить системный прокси")
        || text.contains("прочитать системный прокси")
    {
        return "system_proxy";
    }
    if text.contains("разрешение vpn")
        || text.contains("permission denied")
        || text.contains("permission_denied")
    {
        return "permission_denied";
    }
    if text.contains("службу lunaris")
        || text.contains("lunaris service")
        || text.contains("версия службы")
        || text.contains("служба не поддерживает")
        || text.contains("переустановите службу")
    {
        return "service_incompatible";
    }
    if text.contains("истекло время")
        || text.contains("не ответила вовремя")
        || text.contains("timed out")
        || text.contains("timeout")
    {
        return "timeout";
    }
    "unknown"
}

#[test]
fn distinguishes_https_and_local_configuration_failures() {
    assert_eq!(classify("Сервер не прошёл проверку HTTPS через ядро."), "https_failed");
    assert_eq!(classify("HTTPS через VPN недоступен."), "https_failed");
    assert_eq!(classify("Не удалось создать Android VPN-туннель sing-box. Проверьте разрешение VPN."), "device_settings");
    assert_eq!(classify("Не удалось изменить системный прокси."), "system_proxy");
    assert_eq!(classify("Локальный порт управления занят."), "port_busy");
    assert_eq!(classify("Разрешение VPN не выдано."), "permission_denied");
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parser::parse_uri;
    #[test]
    fn fast_probe_width_respects_memory_budgets_and_is_transient() {
        use crate::models::CoreMemory;
        let mut settings = Settings::default();
        assert_eq!(settings.probe_width(), 4);
        settings.fast_rank_probe = true;
        assert_eq!(settings.probe_width(), 8);
        assert!(serde_json::to_value(&settings).unwrap().get("fast_rank_probe").is_none());
        settings.core_memory = CoreMemory::Balanced;
        assert_eq!(settings.probe_width(), 2);
        settings.core_memory = CoreMemory::Low;
        assert_eq!(settings.probe_width(), 1);
    }

    #[test]
    fn exact_order_and_effective_preferences_on_both_platforms() {
        let p = parse_uri(
            "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=tls",
            None,
        )
        .unwrap();
        let mut s = Settings::default();
        s.profile_transports.insert(
            p.key(),
            TransportPreferences {
                fragment: true,
                mux: "yamux".into(),
                ..Default::default()
            },
        );
        for android in [false, true] {
            let actual = recipes(&p, &s, android, None, true);
            assert_eq!(actual.iter().map(|(r, _, _)| *r).collect::<Vec<_>>(), ORDER);
            for (r, trial, _) in actual {
                let pref = trial
                    .profile_transports
                    .get(&p.key())
                    .cloned()
                    .unwrap_or_default();
                assert_eq!(trial.core, r.core());
                assert_eq!(pref.fragment, r.fragment());
                assert_eq!(pref.mux, r.mux());
                assert!(!(pref.fragment && pref.mux != "off"));
            }
            assert_eq!(recipes(&p, &s, android, None, false)[0].0, Recipe::Sing);
            let record = record(&p, &s, android, Recipe::HybridFragment);
            let saved = recipes(&p, &s, android, Some(&record), true);
            assert_eq!(saved[0].0, Recipe::Sing);
            assert_eq!(saved.iter().find(|r| r.2).map(|r| r.0), Some(Recipe::HybridFragment));
            let mut changed = s.clone();
            changed.ipv6 = !changed.ipv6;
            assert!(!recipes(&p, &changed, android, Some(&record), true).iter().any(|r| r.2));
        }
        assert_eq!(s.profile_transports[&p.key()].mux, "yamux");
    }
    #[test]
    fn unavailable_or_incompatible_implementations_are_never_aliased() {
        let hy2 = parse_uri("hy2://synthetic@127.0.0.1:443", None).unwrap();
        let s = Settings::default();
        for android in [false, true] {
            let actual = recipes(&hy2, &s, android, None, true)
                .into_iter()
                .map(|(r, _, _)| r)
                .collect::<Vec<_>>();
            assert_eq!(actual, vec![Recipe::Sing, Recipe::Concord, Recipe::Mihomo]);
        }
    }

    struct Scripted {
        seen: std::sync::Mutex<Vec<Recipe>>,
        passes: std::sync::Mutex<Vec<usize>>,
    }
    #[async_trait::async_trait]
    impl Host for Scripted {
        async fn encrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
            Ok(v.to_vec())
        }
        async fn decrypt(&self, v: &[u8]) -> Result<Vec<u8>> {
            Ok(v.to_vec())
        }
        async fn connect(&self, _: &Profile, _: &Settings) -> Result<crate::models::CoreState> {
            panic!("probe only")
        }
        async fn disconnect(&self) -> Result<crate::models::CoreState> {
            panic!("probe only")
        }
        async fn snapshot(&self) -> Result<crate::models::CoreState> {
            Ok(Default::default())
        }
        async fn probe(&self, p: &Profile, s: &Settings) -> Latency {
            let pref = s
                .profile_transports
                .get(&p.key())
                .cloned()
                .unwrap_or_default();
            let recipe = ORDER
                .into_iter()
                .find(|r| {
                    r.core() == s.core && r.fragment() == pref.fragment && r.mux() == pref.mux
                })
                .unwrap();
            let mut seen = self.seen.lock().unwrap();
            seen.push(recipe);
            if self.passes.lock().unwrap().contains(&seen.len()) {
                Latency::ok(10.)
            } else {
                Latency::error("synthetic")
            }
        }
    }
    #[tokio::test]
    async fn sequential_first_success_and_saved_check_then_full_cycle() {
        let p = parse_uri(
            "vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?security=tls",
            None,
        )
        .unwrap();
        let s = Settings::default();
        for success in 1..=ORDER.len() {
            let host = Scripted {
                seen: Default::default(),
                passes: std::sync::Mutex::new(vec![success]),
            };
            let (entry, effective) = choose(&host, &p, &s, None, 0, None, None, std::future::ready(true), |_| {}, None)
                .await
                .unwrap();
            assert_eq!(entry.recipe, ORDER[success - 1]);
            assert_eq!(&*host.seen.lock().unwrap(), &ORDER[..success]);
            assert_eq!(effective.core, entry.recipe.core());
            assert!(applies(&entry, &p, &s, false));
        }
        let cached = record(&p, &s, false, Recipe::HybridMux);
        let hit = Scripted {
            seen: Default::default(),
            passes: std::sync::Mutex::new(vec![1]),
        };
        let forbidden = async { panic!("native winner must not even verify the optional Concord installation") };
        let (entry, _) = choose(&hit, &p, &s, None, 0, None, Some(&cached), forbidden, |_| {}, None)
            .await
            .unwrap();
        assert_eq!(entry.recipe, Recipe::Sing);
        assert_eq!(&*hit.seen.lock().unwrap(), &[Recipe::Sing]);
        let fail = Scripted {
            seen: Default::default(),
            passes: Default::default(),
        };
        assert_eq!(
            choose(&fail, &p, &s, None, 0, None, Some(&cached), std::future::ready(true), |_| {}, None)
                .await
                .unwrap_err(),
            ALL_FAILED
        );
        assert_eq!(&*fail.seen.lock().unwrap(), &ORDER);
        let disabled = Scripted {
            seen: Default::default(),
            passes: std::sync::Mutex::new(vec![1]),
        };
        assert_eq!(
            choose(&disabled, &p, &s, None, 0, None, None, std::future::ready(false), |_| {}, None)
                .await
                .unwrap()
                .0
                .recipe,
            Recipe::Sing
        );
        assert_eq!(&*disabled.seen.lock().unwrap(), &[Recipe::Sing]);
    }

    #[test]
    fn encrypted_vless_never_passes_as_native_sing_recipe() {
        let p=parse_uri("vless://11111111-1111-4111-8111-111111111111@127.0.0.1:443?encryption=mlkem768x25519plus.native.0rtt.jdlzvUSjcpWObhguqvFPnfW-Lrwz9dpMuKgYKwaloFM",None).unwrap();
        for android in [false, true] {
            for native in [Recipe::Sing, Recipe::SingFragment, Recipe::SingMux] {
                assert!(candidate(&p, &Settings::default(), native, android, false).is_none());
            }
            assert!(candidate(&p, &Settings::default(), Recipe::Hybrid, android, false).is_some());
        }
    }
}
