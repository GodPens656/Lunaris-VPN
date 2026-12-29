//! Source-scoped two-tier automatic server selection. No persisted ping, winner
//! or recipe certifies that a higher-priority server is down in this attempt.
use super::*;

pub(super) const CHANGED: &str =
    "Список серверов или приоритет автоподбора изменился. Повторите проверку.";
pub(super) const INCOMPLETE: &str = "Не все серверы удалось проверить. Повторите автоподбор.";
pub(super) fn must_stop(error: &str) -> bool {
    let s = error.to_lowercase();
    matches!(
        automatic_core::classify(error),
        "permission_denied" | "traffic_blocked" | "service_incompatible"
    ) || [
        "разрешени",
        "отмен",
        "прерван",
        "изменил",
        "изменён",
        "трафик заблок",
        "трафик блок",
        "cancel",
        "permission",
        "access denied",
        "kill switch",
    ]
    .iter()
    .any(|m| s.contains(m))
}

/// Never turn arbitrary probe diagnostics (possibly containing a provider URL)
/// into a new user-facing message just to explain why an automatic retry stopped.
pub(super) fn stopped_probe(error: &str) -> String {
    match automatic_core::classify(error) {
        "permission_denied" => "Разрешение VPN не выдано. Подбор остановлен.",
        "traffic_blocked" => "Трафик заблокирован. Подбор остановлен.",
        "service_incompatible" => "Проверьте службу Lunaris. Подбор остановлен.",
        _ => "Проверка прервана. Повторите автоподбор.",
    }
    .into()
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct ScopeStamp {
    source: String,
    settings: Settings,
    pub(super) automatic: bool,
    tiers: BTreeMap<String, bool>,
}
type Entries = Vec<(String, Profile)>;
#[derive(Clone)]
pub(super) struct Group {
    pub profiles: Entries,
    pub method: String,
}
pub(super) struct AutoPlan {
    pub stamp: ScopeStamp,
    pub groups: Vec<Group>,
}
impl ScopeStamp {
    fn new(state: &State, candidates: &[(String, &Profile)]) -> Self {
        Self {
            source: state.server_source().into(),
            settings: Settings {
                auto_server: true,
                ..state.settings.clone()
            },
            automatic: state.automatic_core,
            tiers: candidates
                .iter()
                .map(|(k, p)| (k.clone(), state.auto_reserve(p, k)))
                .collect(),
        }
    }
    pub fn check(&self, state: &State) -> Result<()> {
        if state.settings.auto_server
            && server_candidates(state).is_ok_and(|v| Self::new(state, &v) == *self)
        {
            Ok(())
        } else {
            Err(CHANGED.into())
        }
    }
    pub fn reserve(&self, key: &str) -> bool {
        self.tiers.get(key) == Some(&true)
    }
}
impl AutoPlan {
    pub fn new(state: &State, periodic: bool) -> Result<Self> {
        let v = server_candidates(state)?;
        let stamp = ScopeStamp::new(state, &v);
        let mut groups = Vec::new();
        for reserve in [false, true] {
            let (mut native, mut get) = (Vec::new(), Vec::new());
            for (key, p) in &v {
                if stamp.reserve(key) != reserve || (periodic && p.protocol() == zapret::SOURCE) {
                    continue;
                }
                let list = if p.protocol() == "qwdtt" && state.settings.latency_method != "proxy" {
                    &mut get
                } else {
                    &mut native
                };
                list.push((key.clone(), (*p).clone()));
            }
            // Incomparable timings are never raced: for each priority tier finish the
            // selected method first; qWDTT's existing real GET is its compatibility check.
            if !native.is_empty() {
                groups.push(Group {
                    profiles: native,
                    method: state.settings.latency_method.clone(),
                });
            }
            if !get.is_empty() {
                groups.push(Group {
                    profiles: get,
                    method: "proxy".into(),
                });
            }
        }
        Ok(Self { stamp, groups })
    }
}
pub(super) struct Ranking {
    pub samples: BTreeMap<String, Latency>,
    pub recipes: BTreeMap<String, AutomaticCoreConfig>,
    pub fallback: Option<(String, AutomaticCoreConfig)>,
    pub complete: bool,
    // Remaining ordinary recipes after a stage produced one or more winners.
    pub resume: Option<usize>,
}
impl Default for Ranking {
    fn default() -> Self {
        Self {
            samples: BTreeMap::new(),
            recipes: BTreeMap::new(),
            fallback: None,
            complete: true,
            resume: None,
        }
    }
}
impl Ranking {
    fn merge(&mut self, mut other: Self) {
        self.samples.append(&mut other.samples);
        self.recipes.append(&mut other.recipes);
        if other.fallback.is_some() {
            self.fallback = other.fallback;
        }
        self.complete &= other.complete;
        self.resume = self.resume.or(other.resume);
    }
    pub fn ordered(&self, profiles: &[(String, Profile)]) -> Vec<String> {
        let mut good: Vec<_> = profiles
            .iter()
            .filter_map(|(k, _)| {
                let r = self.samples.get(k)?;
                (r.error.is_none()).then_some(())?;
                Some((
                    r.milliseconds.filter(|m| m.is_finite() && *m >= 0.)?,
                    k.clone(),
                ))
            })
            .collect();
        good.sort_by(|a, b| a.0.total_cmp(&b.0)); // stable: ties retain source order
        good.into_iter().map(|(_, k)| k).collect()
    }
}
fn special_settings(p: &Profile, s: &Settings) -> Settings {
    let mut trial = s.clone();
    if p.protocol() == "qwdtt" {
        // qWDTT has a fixed bundled adapter, not an ordinary core recipe.
        trial.core = "sing-box".into();
        trial.automatic_strict_hybrid = false;
    }
    trial
}
async fn sample(
    host: &dyn Host,
    profiles: Entries,
    s: &Settings,
    method: &str,
    active: Option<&str>,
) -> Result<Ranking> {
    let mut result = Ranking::default();
    let mut pending: HashSet<_> = profiles.iter().map(|(k, _)| k.clone()).collect();
    let mut replies = if profiles.iter().all(|(_, p)| p.protocol() == zapret::SOURCE) {
        host.probe_many(profiles, s)
    } else if profiles.iter().all(|(_, p)| p.protocol() == "qwdtt") {
        let (current, other): (Entries, Entries) = profiles
            .into_iter()
            .partition(|(k, _)| Some(k.as_str()) == active);
        // Never allow a direct GET to stand in for the selected special tunnel.
        let running = stream::iter(current)
            .then(move |(k, _)| async move { (k, host.probe_active(s, true).await) });
        if other.is_empty() {
            running.boxed()
        } else {
            stream::select(running, host.probe_many(other, s)).boxed()
        }
    } else {
        server_measurements(host, profiles, s, method, active)
    };
    let timed = active.is_none() && matches!(method, "tcp" | "icmp");
    let end = Instant::now() + s.server_timeout() * 3;
    loop {
        let reply = if timed {
            tokio::time::timeout_at(end, replies.next())
                .await
                .ok()
                .flatten()
        } else {
            replies.next().await
        };
        let Some((key, value)) = reply else {
            break;
        };
        if !pending.remove(&key) {
            continue;
        }
        if let Some(err) = value.error.as_deref().filter(|e| must_stop(e)) {
            return Err(stopped_probe(err));
        }
        result.samples.insert(key, value);
    }
    result.complete = pending.is_empty();
    Ok(result)
}
impl Engine {
    pub(super) async fn policy_ok(&self, plan: &AutoPlan, baseline: &Settings) -> Result<()> {
        let i = self.inner.lock().await;
        if &i.repo.state.settings != baseline {
            return Err(CHANGED.into());
        }
        plan.stamp.check(&i.repo.state)
    }
    pub(super) async fn rank_group(
        &self,
        group: &Group,
        settings: &Settings,
        stamp: &ScopeStamp,
        active: Option<&str>,
    ) -> Result<Ranking> {
        self.rank_group_from(group, settings, stamp, active, 0, None).await
    }
    async fn rank_group_from(
        &self, group: &Group, settings: &Settings, stamp: &ScopeStamp,
        active: Option<&str>, from: usize, rejected: Option<(&str, AutomaticCoreRecipe)>,
    ) -> Result<Ranking> {
        let mut out = Ranking::default();
        let mut generic = Vec::new();
        let mut custom = Vec::new();
        let mut ordinary = Vec::new();
        let timing = ProxyTiming::from_method(&group.method);
        for (k, p) in &group.profiles {
            if p.protocol() == "qwdtt" {
                custom.push((k.clone(), p.clone()));
            } else if stamp.automatic
                && timing.is_some()
                && automatic_core::ordinary(p)
                && Some(k.as_str()) != active
            {
                ordinary.push((k.clone(), p.clone()));
            } else {
                generic.push((k.clone(), p.clone()));
            }
        }
        if !generic.is_empty() {
            stamp.check(&self.inner.lock().await.repo.state)?;
            out.merge(sample(self.host.as_ref(), generic, settings, &group.method, active).await?);
        }
        if !ordinary.is_empty() {
            stamp.check(&self.inner.lock().await.repo.state)?;
            // If the active, confirmed recipe still responds, periodic
            // checks must not launch any lower-priority engines alongside it.
            let stop = match active.filter(|k| out.samples.get(*k).is_some_and(|v|
                v.error.is_none() && v.milliseconds.is_some_and(|n| n.is_finite() && n >= 0.))) {
                Some(k) => self.inner.lock().await.confirmed_core.as_ref()
                    .filter(|(key,_)| key == k)
                    .and_then(|(_, c)| automatic_core::SERVER_ORDER.iter().position(|&r| r == c.recipe))
                    .map(|index| index + 1).unwrap_or(automatic_core::SERVER_ORDER.len()),
                None => automatic_core::SERVER_ORDER.len(),
            };
            out.merge(
                automatic_core::rank(
                    self.host.as_ref(),
                    ordinary,
                    settings,
                    timing.unwrap(),
                    self.concord.eligible_for_auto(),
                    from..stop, rejected,
                    &self.log,
                )
                .await?,
            );
        }
        if !custom.is_empty() {
            if stamp.automatic {
                automatic_core::diagnostic(&self.log, format!("qWDTT: отдельный адаптер, проверка Proxy GET; кандидатов: {}", custom.len()));
            }
            let mut special = special_settings(&custom[0].1, settings);
            special.latency_method = "proxy".into();
            // The picker never asks for a third-party login. Account-based
            // profiles use an existing session; other auth modes are unchanged.
            if custom
                .iter()
                .any(|(_, p)| qwdtt::auth_mode(p, &special) == "account")
                && !self
                    .host
                    .qwdtt_vk_status()
                    .await
                    .is_ok_and(|v| v["logged_in"] == true)
            {
                custom.retain(|(k, p)| {
                    if qwdtt::auth_mode(p, &special) == "account" {
                        out.samples.insert(
                            k.clone(),
                            Latency::error(
                                "Для этого сервера qWDTT сначала войдите в аккаунт в настройках.",
                            ),
                        );
                        false
                    } else {
                        true
                    }
                });
            }
            for chunk in custom.chunks(settings.core_memory.launch_probe_width()) {
                stamp.check(&self.inner.lock().await.repo.state)?;
                out.merge(
                    sample(
                        self.host.as_ref(),
                        chunk.to_vec(),
                        &special,
                        "proxy",
                        active,
                    )
                    .await?,
                );
            }
        }
        Ok(out)
    }
    async fn prepare_auto_dns(
        &self,
        settings: &Settings,
        source: &str,
    ) -> Result<(Settings, Option<&'static str>)> {
        let mut actual = settings.clone();
        let mut active_dns = None;
        if source == zapret::SOURCE {
            self.host.prepare_zapret_selection().await?;
            actual.auto_dns = false;
        }
        if actual.auto_dns {
            let preset = dns::fastest_allowed(dns::ranked(&actual).await?, &actual)?;
            actual.dns_server = preset.dns_server.into();
            actual.dns_tls_name = preset.dns_tls_name.into();
            active_dns = Some(preset.id);
        }
        Ok((actual, active_dns))
    }
    pub(super) async fn auto_preview(&self, plan: &AutoPlan, settings: &Settings) -> Result<()> {
        for group in &plan.groups {
            self.policy_ok(plan, settings).await?;
            let result = self.rank_group(group, settings, &plan.stamp, None).await?;
            let keys = result.ordered(&group.profiles);
            if !keys.is_empty() {
                let _gate = self.gate.lock().await;
                let mut i = self.inner.lock().await;
                plan.stamp.check(&i.repo.state)?;
                if &i.repo.state.settings != settings {
                    return Err(CHANGED.into());
                }
                Self::save_auto_server(&mut i.repo, &keys).await?;
                if plan.stamp.automatic {
                    if let Some(recipe) = result.recipes.get(&keys[0]) {
                        automatic_core::diagnostic(&self.log, format!("Предварительно выбран сервер; подходящее ядро: {}. VPN ещё не запущен", recipe.recipe.description()));
                    } else {
                        automatic_core::diagnostic(&self.log, "Предварительно выбран сервер. Ядро будет проверено при подключении");
                    }
                }
                return Ok(());
            }
            if !result.complete {
                return Err(INCOMPLETE.into());
            }
        }
        Err(automatic_core::UNREACHABLE.into())
    }
    pub(super) async fn auto_start_one(
        &self,
        plan: &AutoPlan,
        key: &str,
        settings: &Settings,
        baseline: &Settings,
        active_dns: Option<&'static str>,
        tested: Option<&AutomaticCoreConfig>,
        skip: Option<AutomaticCoreRecipe>,
    ) -> Result<CoreState> {
        let profile = {
            let _gate = self.gate.lock().await;
            let mut i = self.inner.lock().await;
            plan.stamp.check(&i.repo.state)?;
            if &i.repo.state.settings != baseline {
                return Err(CHANGED.into());
            }
            let p = Self::save_auto_server(&mut i.repo, &[key.to_owned()]).await?;
            i.auto_scope = Some(plan.stamp.clone());
            i.active = Some(key.to_owned());
            i.active_dns = active_dns.filter(|_| p.protocol() != zapret::SOURCE);
            i.auto_selecting = false;
            i.core_selecting = false;
            p
        };
        if plan.stamp.automatic && automatic_core::ordinary(&profile) {
            // Direct TCP/ICMP timings cannot distinguish cores. Keep their server
            // order and compare tunneled GETs only on the selected endpoint.
            if tested.is_none() && matches!(settings.latency_method.as_str(), "tcp" | "icmp") {
                let mut proxy = settings.clone();
                proxy.latency_method = "proxy".into();
                let ranking = automatic_core::rank(
                    self.host.as_ref(), vec![(key.to_owned(), profile.clone())],
                    &proxy, ProxyTiming::Raw, self.concord.eligible_for_auto(),
                    0..automatic_core::SERVER_ORDER.len(), skip.map(|r| (key, r)), &self.log,
                ).await?;
                self.policy_ok(plan, baseline).await?;
                let Some(best) = ranking.recipes.get(key) else {
                    return Err(if ranking.complete { automatic_core::ALL_FAILED } else { INCOMPLETE }.into());
                };
                let choice = automatic_core::record(&profile, settings, self.host.android(), best.recipe);
                return self.start_automatic(&profile, settings, baseline, Some(&choice), skip).await;
            }
            return self.start_automatic(&profile, settings, baseline, tested, skip).await;
        }
        let mut effective = special_settings(&profile, settings);
        // A TCP/ICMP response alone does not establish that the VPN works.
        // Confirm this auto-start through the existing VPN verifier before
        // accepting it when reserves are configured. Never persist this flag.
        if plan.stamp.tiers.values().any(|reserve| *reserve) && profile.protocol() != zapret::SOURCE
        {
            effective.verify_connection = true;
        }
        if profile.protocol() == "qwdtt"
            && qwdtt::auth_mode(&profile, &effective) == "account"
            && !self
                .host
                .qwdtt_vk_status()
                .await
                .is_ok_and(|v| v["logged_in"] == true)
        {
            return Err("Для этого сервера qWDTT сначала войдите в аккаунт в настройках.".into());
        }
        // Do not change permission, native service, kill switch or user auth settings.
        self.start_checked(&profile, &effective).await
    }

    pub(super) async fn start_checked(&self, profile: &Profile, settings: &Settings) -> Result<CoreState> {
        let mut state = self.connect_prepared(profile, settings).await?;
        if state.status == "connecting" && self.host.android() {
            // The Android host returns before its attempt-bound service is ready.
            // A timeout or external disconnect is not proof of server failure.
            if self.inner.lock().await.pending_core.is_some() {
                automatic_core::diagnostic(&self.log, "Ожидаем подтверждения запуска VPN");
            }
            let started = Instant::now();
            loop {
                tokio::time::sleep(Duration::from_millis(150)).await;
                // Once the start is accepted the host owns a real session. Do not
                // tear it down or start another server just because a list changed.
                state = self
                    .host
                    .snapshot()
                    .await
                    .map_err(|_| INCOMPLETE.to_string())?;
                if state.status == "disconnected" && state.error.is_some() {
                    state.status = "error".into(); // same-attempt native failure, not a notification stop
                }
                if matches!(state.status.as_str(), "connected" | "error") {
                    break;
                }
                if state.status == "disconnected" && started.elapsed() > Duration::from_secs(3) {
                    return Err("Подключение было прервано. Повторите подключение.".into());
                }
                if started.elapsed() > Duration::from_secs(160) {
                    return Ok(state);
                }
            }
        }
        Ok(state)
    }
    pub(super) async fn auto_connect(
        &self,
        plan: AutoPlan,
        baseline: Settings,
        failed: &[String],
        rejected: Option<(&str, AutomaticCoreRecipe)>,
    ) -> Result<CoreState> {
        let (settings, dns) = self.prepare_auto_dns(&baseline, &plan.stamp.source).await?;
        let mut last = None;
        let mut reserve_logged = false;
        for group in &plan.groups {
            self.policy_ok(&plan, &baseline).await?;
            let mut todo = group.clone();
            todo.profiles.retain(|(k, _)| !failed.contains(k));
            if todo.profiles.is_empty() {
                continue;
            }
            if plan.stamp.automatic && !reserve_logged && todo.profiles.iter().all(|(k,_)| plan.stamp.reserve(k)) {
                automatic_core::diagnostic(&self.log, "Основных рабочих серверов нет; переходим к резервным");
                reserve_logged = true;
            }
            let mut from = 0;
            let mut complete = true;
            while !todo.profiles.is_empty() {
                self.policy_ok(&plan, &baseline).await?;
                self.inner.lock().await.auto_selecting = true;
                let r = self.rank_group_from(&todo, &settings, &plan.stamp, None, from, rejected).await?;
                complete &= r.complete;
                let resume = r.resume;
                let ranked = r.ordered(&todo.profiles);
                let mut attempts = Vec::with_capacity(ranked.len() + 1);
                for k in &ranked {
                    attempts.push((k, r.recipes.get(k)));
                    // If the faster core fails real startup, retain the original responder.
                    if let Some((_, c)) = r.fallback.as_ref().filter(|(key, _)| key == k) {
                        attempts.push((k, Some(c)));
                    }
                }
                for (k, tested) in attempts {
                    let result = self
                        .auto_start_one(
                            &plan,
                            k,
                            &settings,
                            &baseline,
                            dns,
                            tested,
                            rejected.filter(|(key,_)| key == k).map(|(_,r)| r),
                        )
                        .await;
                    let err = match result {
                        Ok(s) if s.status == "connected" || s.status == "connecting" => {
                            return Ok(s)
                        }
                        Ok(s) => s.error.unwrap_or_else(|| {
                            "Не удалось подключиться к выбранному серверу.".into()
                        }),
                        Err(e) => e,
                    };
                    if must_stop(&err) || err == CHANGED || err == INCOMPLETE {
                        return Err(err);
                    }
                    self.policy_ok(&plan, &baseline).await?;
                    if !self.host.auto_retry_allowed().await {
                        return Err(err);
                    }
                    let mut i = self.inner.lock().await;
                    if plan.stamp.automatic && i.pending_core.is_none() {
                        automatic_core::diagnostic(&self.log, format!("Кандидат не подключился: {}; проверяем следующий", automatic_core::failure_reason(&err)));
                    }
                    self.finish_pending_core(&mut i, "error", Some(&err)).await;
                    i.active = None;
                    i.active_security_bridge = false;
                    i.core_selecting = false;
                    last = Some(err);
                }
                if let Some(next) = resume {
                    // Earlier stages were tested for all ordinary profiles.
                    // After genuine start failures, try their remaining recipes,
                    // including those on the *same* profile. Special adapters
                    // were already fully tested and must not run twice.
                    from = next;
                    todo.profiles.retain(|(_, p)| automatic_core::ordinary(p));
                } else if complete {
                    break;
                } else {
                    return Err(INCOMPLETE.into());
                }
            }
        }
        Err(last.unwrap_or_else(|| automatic_core::UNREACHABLE.into()))
    }
}
