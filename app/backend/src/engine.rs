use crate::{
    config, dns,
    latency::{self, Latency},
    models::*,
    proxy_ping::{self, ProxyTiming},
    parser, qwdtt,
    redaction::SafeLog,
    storage::Repository,
    subscriptions, updates, zapret, Result,
};
use async_trait::async_trait;
use futures_util::{stream, stream::BoxStream, StreamExt};
use rand::RngCore;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashSet},
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex as StdMutex,
    },
    time::Duration,
};
use tokio::{sync::Mutex, task::JoinHandle, time::Instant};
mod subscription_replace;
mod startup_ping;
mod ping_cache;
mod automatic_core;
mod server_priority;
use server_priority::{AutoPlan, ScopeStamp};
#[cfg(all(test, windows))]
pub(crate) fn windows_test_candidate(profile:&Profile,settings:&Settings,recipe:AutomaticCoreRecipe)->Option<Settings>{
    automatic_core::candidate(profile,settings,recipe,false,true)
}
mod concord_install;
#[cfg(test)]
mod prepared_choice_test;
pub type Log = Arc<StdMutex<SafeLog>>;

#[async_trait]
pub trait Host: Send + Sync {
    /// Immutable native binary directory; version checks never run the files or expose paths.
    async fn bundled_core_directory(&self) -> Option<PathBuf> { None }
    /// A known, active app-owned loopback proxy. An error forbids direct fallback.
    async fn core_version_proxy(&self) -> std::result::Result<Option<u16>, ()> { Ok(None) }
    async fn prepare_zapret_selection(&self) -> Result<()> {
        Ok(())
    }
    /// An app-owned no-backup directory, reported only on a supported Android ABI/API.
    async fn concord_mobile_directory(&self) -> Option<PathBuf> { None }
    fn android(&self) -> bool {
        false
    }
    /// Read local system network state only. Automatic pings must not use a connectivity URL.
    async fn startup_network_available(&self) -> bool { true }
    /// Opaque, local identity of the physical uplink. None while offline or unknown.
    async fn physical_network(&self) -> Option<u64> { None }
    /// Only requested for an enabled, authorized HTTPS subscription refresh.
    async fn subscription_device_model(&self) -> String {
        if self.android() { "Android".into() } else { "Windows PC".into() }
    }
    fn builtin_profiles(&self) -> Vec<Profile> {
        Vec::new()
    }
    async fn encrypt(&self, data: &[u8]) -> Result<Vec<u8>>;
    async fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>>;
    async fn connect(&self, profile: &Profile, settings: &Settings) -> Result<CoreState>;
    async fn disconnect(&self) -> Result<CoreState>;
    async fn snapshot(&self) -> Result<CoreState>;
    /// A retry must not interrupt a still-running tunnel or protected traffic.
    async fn auto_retry_allowed(&self) -> bool {
        self.snapshot().await.is_ok_and(|s| matches!(s.status.as_str(), "error"|"disconnected")
            && !s.error.as_deref().is_some_and(server_priority::must_stop))
    }
    /// Read local state only. Platforms whose polling snapshot also repairs
    /// failures must implement this without touching a live session.
    async fn idle_for_settings_reset(&self) -> Result<bool> {
        Ok(self.snapshot().await?.status == "disconnected")
    }
    async fn take_import_link(&self) -> Result<Value> {
        Ok(Value::Null)
    }
    async fn open_update_url(&self, _url: &str) -> Result<()> {
        Err("Не удалось открыть загрузку обновления.".into())
    }
    async fn probe(&self, _profile: &Profile, _settings: &Settings) -> Latency {
        Latency::error("Проверка через прокси недоступна")
    }
    fn probe_many<'a>(
        &'a self,
        profiles: Vec<(String, Profile)>,
        settings: &'a Settings,
    ) -> BoxStream<'a, (String, Latency)> {
        let concurrency = profiles.len().max(1);
        stream::iter(profiles)
            .map(move |(key, profile)| async move { (key, self.probe(&profile, settings).await) })
            .buffer_unordered(concurrency)
            .boxed()
    }
    async fn probe_active(&self, settings: &Settings, _proxy_only: bool) -> Latency {
        latency::proxy(settings).await
    }
    async fn check_http_sites(&self, site: Option<&str>) -> Result<Value> {
        self.diagnostic(latency::Diagnostic::Sites(site)).await
    }
    async fn diagnostic(&self, _check: latency::Diagnostic<'_>) -> Result<Value> {
        Err("Проверка сайтов недоступна.".into())
    }
    async fn qwdtt_vk_status(&self) -> Result<Value> {
        Ok(json!({"logged_in": false}))
    }
    async fn qwdtt_vk_login(&self) -> Result<Value> {
        Err("Вход через VK недоступен на этой платформе.".into())
    }
    async fn qwdtt_vk_logout(&self) -> Result<Value> {
        Ok(json!({"logged_in": false}))
    }
    async fn take_qwdtt_logs(&self) -> Vec<String> {
        Vec::new()
    }
}
pub fn secret() -> String {
    let mut bytes = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut bytes);
    use base64::Engine;
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
}
fn server_candidates(state: &State) -> Result<Vec<(String, &Profile)>> {
    let excluded = state.exclusion_policy();
    let source = state.server_source();
    let mut supported = state
        .profiles
        .iter()
        .filter(move |p| source == "all" || p.source_id.as_deref().unwrap_or("manual") == source)
        // qWDTT has its own existing isolated Proxy GET and connection path. It
        // never enters the ordinary core-recipe planner, including in Lite.
        .filter(move |p| p.protocol() == "qwdtt" || (
            (!state.automatic_core || source == zapret::SOURCE || automatic_core::ordinary(p))
            && ProxyTiming::from_method(&state.settings.latency_method).map_or(true, |timing| timing.allows(p.protocol()))
            && (source == zapret::SOURCE || state.settings.latency_method == "proxy" || p.protocol() != zapret::SOURCE)
        ))
        .peekable();
    if supported.peek().is_none() {
        return Err("В выбранном источнике нет серверов для этого метода автоподбора.".into());
    }
    let mut candidates: Vec<_> = supported
        .filter_map(move |p| {
            let key = p.key();
            (!excluded.contains(p, &key)).then_some((key, p))
        })
        .collect();
    if candidates.is_empty() {
        return Err(
            "Все подходящие серверы в выбранном источнике исключены из автоподбора.".into(),
        );
    }
    if !state.automatic_core && state.settings.core == "sing-box-only" {
        // TCP and ICMP measurements alone cannot tell whether the transport works.
        candidates.retain(|(_, p)| {
            if !automatic_core::ordinary(p) {
                return true;
            }
            match crate::transport_preferences::choose_wire(p, &state.settings) {
                Ok(Some(crate::transport_preferences::Wire::Xray)) =>
                    config::xray(p,0,"plan",&state.settings,None).is_ok(), // Mux.Cool or required encryption
                Ok(_) => p.sing_box_incompatibility().is_none(),
                Err(_) => false,
            }
        });
        if candidates.is_empty() {
            return Err("Проверьте настройки транспорта серверов или выберите «sing-box / Xray».".into());
        }
    }
    if !state.automatic_core && state.settings.core == "concord" {
        candidates.retain(|(_, p)| !automatic_core::ordinary(p)
            || config::concord(p, &state.settings, "plan", None).is_ok());
        if candidates.is_empty() {
            return Err("В выбранном источнике нет совместимых с Concord серверов.".into());
        }
    }
    Ok(candidates)
}

fn server_measurements<'a>(
    host: &'a dyn Host,
    profiles: Vec<(String, Profile)>,
    settings: &'a Settings,
    method: &'a str,
    active: Option<&str>,
) -> BoxStream<'a, (String, Latency)> {
    if let Some(timing) = ProxyTiming::from_method(method) {
        proxy_ping::measurements(timing, host, profiles, settings, active)
    } else {
        stream::iter(profiles)
            .map(move |(key, profile)| async move {
                (
                    key,
                    latency::measure(&profile, settings, method, false).await,
                )
            })
            .buffer_unordered(8)
            .boxed()
    }
}

struct PendingAutomaticCore {
    profile_key: String,
    baseline: Settings,
    chosen: AutomaticCoreConfig,
    started: Instant,
}
#[derive(Default)]
struct NetworkWatch {
    baseline: Option<u64>,
    pending: Option<(u64, Instant)>,
}

impl NetworkWatch {
    // Keep the previous network across a loss. A brief intermediate route is common
    // when moving between two Wi-Fi networks with cellular data enabled.
    fn observe(&mut self, network: Option<u64>) -> bool {
        let Some(id) = network else {
            self.pending = None;
            return false;
        };
        if *self.baseline.get_or_insert(id) == id {
            self.pending = None;
            return false;
        }
        match self.pending {
            Some((next, since)) if next == id => since.elapsed() >= Duration::from_secs(3),
            _ => {
                self.pending = Some((id, Instant::now()));
                false
            }
        }
    }
}

#[derive(Clone, Copy)]
struct ServerCheck {
    network: Option<u64>,
    changed: bool,
}

struct Inner {
    repo: Repository,
    core: CoreState,
    active: Option<String>,
    active_dns: Option<&'static str>,
    auto_selecting: bool,
    core_selecting: bool,
    connection_error_code: Option<&'static str>,
    pending_core: Option<PendingAutomaticCore>,
    confirmed_core: Option<(String, AutomaticCoreConfig)>,
    active_security_bridge: bool,
    auto_server_error: Option<String>,
    auto_scope: Option<ScopeStamp>,
    keep_connection_error: bool,
    ping_cache: ping_cache::Cache,
    measure_pending: HashSet<String>,
    measure_completed: usize,
    measure_total: usize,
    result_method: Option<String>,
    single_measure_key: Option<String>,
    last_server_check: Instant,
    network_watch: NetworkWatch,
}
impl Inner {
    fn auto_special_qwdtt(&self) -> bool {
        self.repo.state.automatic_core && self.active.as_ref().is_some_and(|key|
            self.repo.state.profiles.iter().any(|p| p.protocol() == "qwdtt" && p.key() == *key))
    }

    fn idle_for_settings_reset(&self) -> bool {
        matches!(self.core.status.as_str(), "disconnected" | "error")
            && self.active.is_none() && !self.auto_selecting && !self.core_selecting
            && self.pending_core.is_none()
    }

    fn begin_ping(&mut self, profiles: &[(String, Profile)], method: &str) {
        self.measure_pending = profiles.iter().map(|(key, _)| key.clone()).collect();
        self.measure_completed = 0;
        self.measure_total = profiles.len();
        self.single_measure_key = (profiles.len() == 1).then(|| profiles[0].0.clone());
        self.result_method = Some(method.to_owned());
    }
    fn accept_ping(&mut self, key: &str, value: Latency, method: &str, settings: &Settings, scope: &ping_cache::Scope) {
        // A subscription refresh can remove a candidate while its probe is pending.
        if self.measure_pending.remove(key) {
            self.measure_completed += 1;
            self.ping_cache.record(method, scope, settings, key, value);
        }
    }
    fn prune_ping_profiles(&mut self) {
        let keys = self.repo.state.profiles.iter().map(Profile::key).collect();
        self.ping_cache.retain_profiles(&keys);
        self.measure_pending.retain(|key| keys.contains(key));
        self.measure_total = self.measure_completed + self.measure_pending.len();
    }
    fn server_check_due(&self) -> bool {
        let settings = &self.repo.state.settings;
        settings.auto_server
            && self.core.status == "connected"
            && self.active.is_some()
            && self.last_server_check.elapsed()
                >= Duration::from_secs(u64::from(settings.auto_server_minutes) * 60)
    }

    fn watch_network(&self) -> bool {
        let settings = &self.repo.state.settings;
        settings.auto_server && settings.auto_server_on_network_change && self.active.is_some()
            && (self.core.status == "connected"
                || (self.core.status == "connecting" && self.network_watch.baseline.is_some()))
    }
}
pub struct Engine {
    inner: Mutex<Inner>,
    lite_edition: bool,
    host: Arc<dyn Host>,
    pub log: Log,
    gate: Mutex<()>,
    subscription_gate: Mutex<()>,
    replacement_preview: Mutex<Option<subscription_replace::Preview>>,
    connector: Mutex<Option<JoinHandle<()>>>,
    launch_ping: startup_ping::LaunchPing,
    measurement: Mutex<Option<JoinHandle<()>>>,
    scheduler: Mutex<Option<JoinHandle<()>>>,
    monitor: Mutex<Option<JoinHandle<()>>>,
    closed: AtomicBool,
    available_update: Mutex<Option<updates::Update>>,
    update_check_gate: Mutex<()>,
    concord: concord_install::OptionalCore,
    core_versions: crate::core_versions::CoreVersions,
    core_stage: StdMutex<Option<&'static str>>,
}
impl Engine {
    pub async fn new(directory: PathBuf, host: Arc<dyn Host>, log: Log) -> Result<Arc<Self>> {
        Self::new_with_edition(directory, host, log, false).await
    }

    pub async fn new_with_edition(
        directory: PathBuf, host: Arc<dyn Host>, log: Log, lite: bool,
    ) -> Result<Arc<Self>> {
        let concord_root = concord_install::root(host.as_ref(), &directory).await;
        let repo = Repository::open_with_edition(directory, host.clone(), lite).await?;
        let concord = concord_install::OptionalCore::open(concord_root, host.android()).await;
        let core = if host.android() {
            host.snapshot().await?
        } else {
            CoreState::default()
        };
        let active = (core.status == "connected")
            .then(|| repo.state.selected.clone())
            .flatten();
        let launch_ping = startup_ping::LaunchPing::new(repo.state.settings.ping_on_start);
        let mut ping_cache = ping_cache::Cache::open(&repo.directory, host.as_ref()).await;
        ping_cache.retain_profiles(&repo.state.profiles.iter().map(Profile::key).collect());
        let e = Arc::new(Self {
            launch_ping,
            lite_edition: lite,
            inner: Mutex::new(Inner {
                repo,
                core,
                active,
                active_dns: None,
                auto_selecting: false,
                core_selecting: false,
                connection_error_code: None,
                pending_core: None,
                confirmed_core: None,
                active_security_bridge: false,
                auto_server_error: None,
                auto_scope: None,
                keep_connection_error: false,
                ping_cache,
                measure_pending: HashSet::new(),
                measure_completed: 0,
                measure_total: 0,
                result_method: None,
                single_measure_key: None,
                last_server_check: Instant::now(),
                network_watch: NetworkWatch::default(),
            }),
            host,
            log,
            gate: Mutex::new(()),
            subscription_gate: Mutex::new(()),
            replacement_preview: Mutex::new(None),
            connector: Mutex::new(None),
            measurement: Mutex::new(None),
            scheduler: Mutex::new(None),
            monitor: Mutex::new(None),
            closed: AtomicBool::new(false),
            available_update: Mutex::new(None),
            update_check_gate: Mutex::new(()),
            core_versions: crate::core_versions::CoreVersions::default(),
            concord,
            core_stage: StdMutex::new(None),
        });
        let weak = Arc::downgrade(&e);
        let startup = {
            let i = e.inner.lock().await;
            if i.repo.state.settings.update_on_start {
                i.repo
                    .state
                    .subscriptions
                    .iter()
                    .filter(|s| s.kind == SubscriptionKind::Http)
                    .map(|s| s.id.clone())
                    .collect::<Vec<_>>()
            } else {
                Vec::new()
            }
        };
        *e.scheduler.lock().await = Some(tokio::spawn(async move {
            let mut first = true;
            let mut last = timestamp();
            loop {
                let Some(e) = weak.upgrade() else {
                    return;
                };
                if e.closed.load(Ordering::SeqCst) {
                    return;
                }
                let due = {
                    let i = e.inner.lock().await;
                    let s = &i.repo.state.settings;
                    i.repo
                        .state
                        .subscriptions
                        .iter()
                        .filter(|sub| sub.kind == SubscriptionKind::Http)
                        .filter(|sub| {
                            if first {
                                startup.contains(&sub.id)
                            } else {
                                s.update_minutes > 0
                                    && timestamp() - last >= s.update_minutes as f64 * 60.
                            }
                        })
                        .map(|s| s.id.clone())
                        .collect::<Vec<_>>()
                };
                let startup_pass = first;
                first = false;
                if !due.is_empty() {
                    last = timestamp();
                }
                for id in due {
                    if e.closed.load(Ordering::SeqCst) {
                        return;
                    }
                    let _ = e.update_subscription(&id).await;
                }
                if startup_pass { e.launch_ping.ready(); }
                drop(e);
                tokio::time::sleep(Duration::from_secs(30)).await;
            }
        }));
        {
            let weak = Arc::downgrade(&e);
            *e.monitor.lock().await = Some(tokio::spawn(async move {
                loop {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    let Some(e) = weak.upgrade() else {
                        return;
                    };
                    if e.closed.load(Ordering::SeqCst) {
                        return;
                    }
                    // Android normally receives status through the UI. Also follow
                    // asynchronous connection starts when the UI is in the background.
                    if !e.host.android() || {
                        let i = e.inner.lock().await;
                        (i.repo.state.settings.auto_server
                            && (i.core.status == "connecting" || i.server_check_due()))
                            || i.pending_core.is_some()
                    } {
                        e.refresh().await;
                    }
                    e.try_launch_ping().await;
                    e.check_auto_server().await;
                    e.flush_ping_cache().await;
                }
            }));
        }
        Ok(e)
    }
    pub async fn snapshot(&self) -> Value {
        let measuring = self
            .measurement
            .lock()
            .await
            .as_ref()
            .is_some_and(|t| !t.is_finished());
        let i = self.inner.lock().await;
        let state = &i.repo.state;
        let builtin_sources = if state.valid_server_source(zapret::SOURCE) {
            vec![json!({"id":zapret::SOURCE,"name":zapret::NAME})]
        } else {
            Vec::new()
        };
        let method = i.result_method.as_deref().unwrap_or(&state.settings.latency_method);
        let scope = ping_cache::Scope::new(method, &state.settings);
        let now = ping_cache::Now::get();
        let mut visible = BTreeMap::new();
        let policy = state.exclusion_policy();
        let mut exclusions = state.settings.server_exclusions.clone();
        let profiles = state.profiles.iter().map(|p| {
                let key = p.key();
                if policy.implicit_only(p, &key) { exclusions.push(key.clone()); }
                if let Some(value) = i.ping_cache.get(method, &scope, &state.settings, &key, now) {
                    visible.insert(key.clone(), value);
                }
                let mut summary = json!({"key":key,"name":p.name,"protocol":p.protocol(),"source_id":p.source_id,
                    "auto_reserve":state.auto_reserve(p, &key), "auto_reserve_override":state.auto_reserve_overrides.get(&key),
                    "vless_encryption":p.has_vless_encryption(),
                    "concord_spiderx_hint":p.concord_spiderx_hint(),
                    "reality_pqv":p.options["pqv"].as_str().is_some_and(|v|!v.is_empty())});
                if summary["key"].as_str() == state.selected.as_deref() {
                    summary["transport_support"] = crate::transport_preferences::describe(p, &state.settings);
                }
                if qwdtt::teams_only(p) {
                    summary["qwdtt_teams_only"] = json!(true);
                }
                summary
            }).collect::<Vec<_>>();
        let mut settings = json!(state.settings);
        settings["server_exclusions"] = json!(exclusions);
        let auto_config = if state.automatic_core {
            state.selected.as_deref().and_then(|key| {
                let active = i.confirmed_core.as_ref().filter(|(k,_)| k == key);
                let entry = active.map(|(_,entry)|entry).or_else(||{
                    let p=state.profiles.iter().find(|p|p.key()==key)?;
                    state.automatic_core_configs.get(key)
                        .filter(|entry|automatic_core::applies(entry,p,&state.settings,self.host.android()))
                })?;
                Some(json!({"profile_key":key,"core":entry.recipe.core(),"fragment":entry.recipe.fragment(),
                    "mux":entry.recipe.mux(),"validated":active.is_some() && i.core.status=="connected"}))
            })
        } else {None};
        let stage = if i.core_selecting { *self.core_stage.lock().unwrap_or_else(|e|e.into_inner()) } else {None};
        let planned_core = (!state.automatic_core && state.settings.core=="sing-box-only" && state.selected.as_deref().is_some_and(|key|
            state.profiles.iter().any(|p|p.key()==key && crate::transport_preferences::secure_xray_extension(p))
        )).then_some("sing-box");
        let effective_core = if i.core.status=="connected" {
            if i.active_security_bridge {Some("sing-box")}
            else {i.confirmed_core.as_ref().map(|(_,entry)|entry.recipe.core())}
        }else{None};
        json!({"version":crate::VERSION,"platform":if self.host.android(){"android"}else{"windows"},"cores":{"sing-box":if self.host.android(){crate::LIBBOX}else{crate::SING_BOX},"mihomo":crate::MIHOMO,"xray":crate::XRAY},"status":i.core.status,"error":i.core.error,"stats":i.core.stats,"selected":state.selected,"active":i.active,"settings":settings,
            "dns_presets":dns::PRESETS,"active_dns":i.active_dns,"auto_selecting":i.auto_selecting,
            "automatic_core":state.automatic_core,"core_selecting":i.core_selecting,"automatic_core_config":auto_config,"automatic_core_stage":stage,"planned_core":planned_core,"effective_core":effective_core,"concord_install":self.concord.snapshot(),"core_versions":self.core_versions.snapshot(),
            "connection_error_code":i.connection_error_code.or_else(|| i.core.error.as_deref()
                .filter(|_| i.core.status == "error").map(automatic_core::classify)),
            "auto_server_result":state.auto_server_result,"auto_server_error":i.auto_server_error,"server_source":state.server_source(),"builtin_sources":builtin_sources,
            "profiles":profiles,
            "subscriptions":state.subscriptions.iter().map(|s|json!({"id":s.id,"name":s.name,"kind":s.kind,"description":s.description,"error":s.error,"last_success":s.last_success,"userinfo":s.userinfo,"count":state.profiles.iter().filter(|p|p.source_id.as_ref()==Some(&s.id)).count(),"rejected":s.rejected.len(),"duplicates":s.duplicates})).collect::<Vec<_>>(),
            "logs":self.log.lock().unwrap_or_else(|e|e.into_inner()).lines,"latency":visible,"measuring":measuring,"measure_total":i.measure_total,"measure_completed":i.measure_completed,"latency_method_used":method,"single_measure_key":i.single_measure_key})
    }
    async fn refresh(&self) {
        let Ok(_gate) = self.gate.try_lock() else {
            return;
        };
        if self
            .connector
            .lock()
            .await
            .as_ref()
            .is_some_and(|t| !t.is_finished())
        {
            return;
        }
        match self.host.snapshot().await {
            Ok(mut core) => {
                let mut i = self.inner.lock().await;
                if i.keep_connection_error && core.status == "disconnected" && core.error.is_none()
                {
                    return;
                }
                // Android's asynchronous new-service binding may briefly still
                // report the old disconnected state. Do not treat it as a new
                // connection result or persist a core before actual confirmation.
                if i.pending_core.as_ref().is_some_and(|p| p.started.elapsed() < Duration::from_secs(3))
                    && core.status == "disconnected" && core.error.is_none() {
                    return;
                }
                if i.pending_core.is_some() && core.status == "disconnected" {
                    core.status = "error".into();
                    core.error = Some("Соединение не было установлено.".into());
                }
                i.keep_connection_error = core.status == "error" && core.error.is_some();
                if core.error != i.core.error {
                    if let Some(error) = &core.error {
                        if i.pending_core.is_some() {
                            // finish_pending_core records a safe terminal reason.
                        } else if i.repo.state.automatic_core || i.confirmed_core.is_some() {
                            automatic_core::diagnostic(&self.log, format!("Состояние VPN: {}", automatic_core::failure_reason(error)));
                        } else {
                            self.log.lock().unwrap_or_else(|e| e.into_inner()).add(error);
                        }
                    }
                }
                if core.status == "connected" && i.core.status != "connected" {
                    i.last_server_check = Instant::now();
                    if i.auto_special_qwdtt() {
                        automatic_core::diagnostic(&self.log, "qWDTT: подключение подтверждено, используется встроенный адаптер sing-box");
                    }
                }
                self.finish_pending_core(&mut i, &core.status, core.error.as_deref()).await;
                if core.status == "error" {
                    i.connection_error_code = Some(core.error.as_deref()
                        .map_or("unknown", automatic_core::classify));
                } else if core.status == "connected" || core.status == "disconnected" {
                    i.connection_error_code = None;
                }
                i.core = core;
                if matches!(i.core.status.as_str(), "disconnected" | "error") {
                    i.active = None;
                    i.active_dns = None;
                    i.active_security_bridge = false;
                } else if i.core.status == "connected" && i.active.is_none() {
                    i.active = i.repo.state.selected.clone();
                }
            }
            Err(error) => {
                let mut i = self.inner.lock().await;
                if !i.keep_connection_error {
                    self.finish_pending_core(&mut i, "error", Some(&error)).await;
                    i.connection_error_code = Some(automatic_core::classify(&error));
                    i.core.status = "error".into();
                    i.core.error = Some(error);
                }
            }
        }
    }
    async fn flush_ping_cache(&self) {
        let mut i = self.inner.lock().await;
        let dir = i.repo.directory.clone();
        i.ping_cache.flush(&dir, self.host.as_ref()).await;
    }
    async fn cancel_measurement(&self) {
        if let Some(task) = self.measurement.lock().await.take() {
            task.abort();
            let _ = task.await;
            self.flush_ping_cache().await;
        }
    }
    // Called with the command gate held. Neither connect/disconnect nor a system
    // setting change is part of reset. In particular Android can be fail-closed
    // while showing a connection error, so require a fresh native idle snapshot.
    async fn reset_settings(&self) -> Result<()> {
        const BUSY: &str = "Сначала отключите VPN и дождитесь завершения подключения или подбора сервера.";
        if !self.inner.lock().await.idle_for_settings_reset() {
            return Err(BUSY.into());
        }
        let connecting = self.connector.lock().await.as_ref().is_some_and(|job| !job.is_finished());
        if connecting || !self.host.idle_for_settings_reset().await? {
            return Err(BUSY.into());
        }
        let mut i = self.inner.lock().await;
        if !i.idle_for_settings_reset() {
            return Err(BUSY.into());
        }
        let mut next = i.repo.state.clone();
        next.reset_client_settings(self.host.android(), self.lite_edition);
        // Persist atomically before invalidating running measurements or transient state.
        i.repo.commit(next).await?;
        self.launch_ping.cancel();
        i.core = CoreState::default();
        i.active_dns = None;
        i.connection_error_code = None;
        i.auto_server_error = None;
        i.keep_connection_error = false;
        i.last_server_check = Instant::now();
        i.measure_pending.clear();
        i.measure_completed = 0;
        i.measure_total = 0;
        i.result_method = None;
        i.single_measure_key = None;
        drop(i);
        self.cancel_measurement().await;
        Ok(())
    }

    async fn cancel_connector(&self) {
        if let Some(task) = self.connector.lock().await.take() {
            task.abort();
            let _ = task.await;
        }
        let mut i = self.inner.lock().await;
        i.auto_selecting = false;
        i.core_selecting = false;
        if let Some(pending) = i.pending_core.take() {
            automatic_core::diagnostic(&self.log, format!("{} — подключение отменено до подтверждения", pending.chosen.recipe.description()));
        }
        i.confirmed_core = None;
        i.active_security_bridge = false;
        i.auto_scope = None;
        *self.core_stage.lock().unwrap_or_else(|e|e.into_inner()) = None;
    }
    async fn disconnect(&self) -> Result<()> {
        self.cancel_measurement().await;
        self.cancel_connector().await;
        {
            let mut i = self.inner.lock().await;
            i.keep_connection_error = false;
            i.connection_error_code = None;
            i.core.status = "disconnecting".into();
            i.network_watch = NetworkWatch::default();
        }
        let result = self.host.disconnect().await;
        let mut i = self.inner.lock().await;
        match result {
            Ok(core) => {
                let stopped = core.status == "disconnected";
                let error = core.error.clone();
                i.core = core;
                if stopped {
                    i.active = None;
                    i.active_dns = None;
                    i.active_security_bridge = false;
                    Ok(())
                } else {
                    i.connection_error_code = Some("disconnect_failed");
                    Err(error.unwrap_or(
                        "Не удалось завершить подключение. Повторите отключение.".into(),
                    ))
                }
            }
            Err(error) => {
                i.core.status = "error".into();
                i.connection_error_code = Some("disconnect_failed");
                i.core.error = Some(error.clone());
                Err(error)
            }
        }
    }
    // Preserve the established standard command response on early validation
    // failures. Lite presents the structured failure inline, not just as a toast.
    fn connection_input_failure(&self, i: &mut Inner, error: String) -> Result<()> {
        if !self.lite_edition { return Err(error); }
        i.connection_error_code = Some(automatic_core::classify(&error));
        i.keep_connection_error = true;
        i.core = CoreState { status: "error".into(), error: Some(error), ..Default::default() };
        Ok(())
    }
    async fn connect(self: &Arc<Self>) -> Result<()> {
        self.cancel_measurement().await;
        self.cancel_connector().await;
        let (manual, candidates, settings, automatic) = {
            let mut i = self.inner.lock().await;
            let state = &i.repo.state;
            let manual = state
                .profiles
                .iter()
                .find(|p| Some(p.key()) == state.selected)
                .cloned();
            let mut settings = state.settings.clone();
            let automatic = state.automatic_core;
            if state.profiles.is_empty() || (!settings.auto_server && manual.is_none()) {
                return self.connection_input_failure(
                    &mut i,
                    "Добавьте подписку или импортируйте сервер.".into(),
                );
            }
            let candidates = if settings.auto_server {
                match AutoPlan::new(state, false) {
                    Ok(plan) => Some(plan),
                    Err(error) => return self.connection_input_failure(&mut i, error),
                }
            } else {
                None
            };
            if !settings.auto_server
                && manual
                    .as_ref()
                    .is_some_and(|p| p.protocol() == zapret::SOURCE)
            {
                settings.auto_dns = false;
            }
            i.auto_selecting = candidates.is_some() || settings.auto_dns;
            i.active = if !i.auto_selecting {
                manual.as_ref().map(Profile::key)
            } else {
                None
            };
            i.active_dns = None;
            i.keep_connection_error = false;
            i.connection_error_code = None;
            i.core_selecting = false;
            i.auto_server_error = None;
            i.core = CoreState {
                status: "connecting".into(),
                ..Default::default()
            };
            (manual, candidates, settings, automatic)
        };
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            if !automatic
                && settings.core == "concord"
                && (candidates.as_ref().is_some_and(|plan| {
                    plan.groups
                        .iter()
                        .all(|g| g.profiles.iter().all(|(_, p)| automatic_core::ordinary(p)))
                }) || candidates.is_none()
                    && manual.as_ref().is_some_and(automatic_core::ordinary))
            {
                if let Err(error) = e.concord.check_for_use().await {
                    e.connection_result(Err(error)).await;
                    return;
                }
            }
            let baseline = settings.clone();
            let result = if let Some(plan) = candidates {
                e.auto_connect(plan, settings, &[], None).await
            } else {
                match e.prepare_manual(manual, settings, automatic).await {
                    Ok((profile, settings)) => {
                        if automatic && automatic_core::ordinary(&profile) {
                            e.start_automatic(&profile, &settings, &baseline, None, None).await
                        } else {
                            e.connect_prepared(&profile, &settings).await
                        }
                    }
                    Err(e) => Err(e),
                }
            };
            e.connection_result(result).await;
        }));
        Ok(())
    }
    /// Re-read the live profile at the last boundary before starting a tunnel. A
    /// subscription can change its name (without changing its key) during a core trial.
    async fn connect_prepared(&self, profile: &Profile, settings: &Settings) -> Result<CoreState> {
        if settings.auto_server {
            let i = self.inner.lock().await;
            let state = &i.repo.state;
            if let Some(stamp)=i.auto_scope.as_ref(){stamp.check(state)?;}
            let key = profile.key();
            if !state.settings.auto_server || state.auto_server_result.as_deref() != Some(&key)
                || !server_candidates(state).is_ok_and(|items| items.iter().any(|(id, _)| id == &key)) {
                return Err("Список серверов или исключения изменились. Повторите подключение.".into());
            }
        }
        {
            let i = self.inner.lock().await;
            let state = &i.repo.state;
            if let Some(pending) = i.pending_core.as_ref() {
                if !state.automatic_core || state.settings != pending.baseline
                    || i.active.as_deref() != Some(&pending.profile_key)
                    || state.selected.as_deref() != Some(&pending.profile_key)
                    || !state.profiles.iter().any(|p| p.key() == pending.profile_key
                        && p.outbound == profile.outbound && p.options == profile.options) {
                    return Err("Выбор сервера или настройки изменились. Повторите подключение.".into());
                }
            }
        }
        if profile.protocol() == "qwdtt" && self.inner.lock().await.auto_special_qwdtt() {
            automatic_core::diagnostic(&self.log, "qWDTT: запускаем встроенный адаптер sing-box (перебор ядер не требуется)");
        }
        let bridge=settings.core=="sing-box-only" && crate::transport_preferences::secure_xray_extension(profile);
        let result=self.host.connect(profile, settings).await;
        let mut i=self.inner.lock().await;
        // Report the actual Xray path only after the native host
        // accepted this attempt. Current user settings cannot retroactively
        // relabel a connected session or an older Android snapshot.
        i.active_security_bridge=bridge && i.active.as_deref()==Some(&profile.key())
            && result.as_ref().is_ok_and(|state|matches!(state.status.as_str(),"connected"|"connecting"));
        drop(i);
        result
    }

    /// Test and start one concrete recipe at a time. A successful real start
    /// returns immediately. If its probe passed but its real start failed,
    /// resume *after* that exact recipe, never repeating a completed stage.
    async fn start_automatic(
        &self, profile: &Profile, settings: &Settings, baseline: &Settings,
        tested: Option<&AutomaticCoreConfig>, skip: Option<AutomaticCoreRecipe>,
    ) -> Result<CoreState> {
        let exact = tested.is_some_and(|c| automatic_core::applies(c, profile, settings, self.host.android()));
        let mut from = 0;
        let mut last = None;
        loop {
            let (recipe, effective) = match self.pick_core(profile, settings, baseline, tested, from, skip).await {
                Ok(choice) => choice,
                Err(err) if err == automatic_core::NO_COMPATIBLE || err == automatic_core::ALL_FAILED =>
                    return Err(last.unwrap_or(err)),
                Err(err) => return Err(err),
            };
            let result = self.start_checked(profile, &effective).await;
            let failure = match &result {
                Ok(s) if s.status == "error" => s.error.clone().unwrap_or_else(|| "Не удалось подключиться.".into()),
                Err(err) => err.clone(),
                // A successfully started, pending, or externally stopped session is not a failed route.
                _ => return result,
            };
            if exact || server_priority::must_stop(&failure)
                || failure == server_priority::INCOMPLETE || !self.host.auto_retry_allowed().await {
                return result;
            }
            from = recipe.next_stage();
            if from == automatic_core::ORDER.len() { return result; }
            let mut i = self.inner.lock().await;
            self.finish_pending_core(&mut i, "error", Some(&failure)).await;
            i.active_security_bridge = false;
            last = Some(failure);
        }
    }

    async fn pick_core(&self, profile: &Profile, settings: &Settings, baseline: &Settings, tested: Option<&AutomaticCoreConfig>, from: usize, skip: Option<AutomaticCoreRecipe>) -> Result<(AutomaticCoreRecipe, Settings)> {
        let cached = {
            let mut i = self.inner.lock().await;
            if !i.repo.state.automatic_core || &i.repo.state.settings != baseline
                || i.active.as_deref() != Some(&profile.key())
                || i.repo.state.selected.as_deref() != Some(&profile.key()) {
                automatic_core::diagnostic(&self.log, "Подбор остановлен: сервер или настройки изменились");
                return Err("Выбор сервера или настройки изменились. Повторите подключение.".into());
            }
            i.core_selecting = true;
            i.repo.state.automatic_core_configs.get(&profile.key()).cloned()
        };
        let choice = automatic_core::choose(self.host.as_ref(), profile, settings, tested, from, skip, cached.as_ref(),
            self.concord.eligible_for_auto(),
            |stage| *self.core_stage.lock().unwrap_or_else(|e|e.into_inner()) = Some(stage),
            Some(&self.log)).await;
        *self.core_stage.lock().unwrap_or_else(|e|e.into_inner()) = None;
        let mut i = self.inner.lock().await;
        if !i.repo.state.automatic_core || &i.repo.state.settings != baseline
            || i.active.as_deref() != Some(&profile.key())
            || i.repo.state.selected.as_deref() != Some(&profile.key()) {
            automatic_core::diagnostic(&self.log, "Подбор остановлен: сервер или настройки изменились");
            return Err("Настройки изменились. Повторите подключение.".into());
        }
        i.core_selecting = false;
        let (chosen, mut effective) = match choice {
            Ok(choice) => choice,
            Err(error) => {
                let mut next = i.repo.state.clone();
                if next.automatic_core_configs.remove(&profile.key()).is_some() {
                    let _ = i.repo.commit(next).await;
                }
                return Err(error);
            }
        };
        automatic_core::diagnostic(&self.log, format!("Выбрано ядро: {}. Запускаем VPN и проверяем действительное подключение", chosen.recipe.description()));
        let recipe = chosen.recipe;
        i.pending_core = Some(PendingAutomaticCore {
            profile_key: profile.key(), baseline: baseline.clone(), chosen, started: Instant::now(),
        });
        // Proxy verification is not proof of actual VPN readiness. Require the
        // existing HTTPS verification once before remembering the choice.
        effective.verify_connection = true;
        Ok((recipe, effective))
    }

    async fn finish_pending_core(&self, i: &mut Inner, status: &str, error: Option<&str>) {
        if !matches!(status, "connected" | "disconnected" | "error") { return; }
        let Some(pending) = i.pending_core.take() else { return; };
        let state = &i.repo.state;
        if !state.automatic_core || state.settings != pending.baseline
            || i.active.as_deref() != Some(&pending.profile_key)
            || state.selected.as_deref() != Some(&pending.profile_key)
            || (state.settings.auto_server && !server_candidates(state).is_ok_and(|items|
                items.iter().any(|(key,_)|key==&pending.profile_key))) {
            automatic_core::diagnostic(&self.log, "Результат подбора не сохранён: сервер или настройки изменились");
            return;
        }
        let mut next = state.clone();
        if status == "connected" {
            if !state.profiles.iter().any(|p| p.key() == pending.profile_key) { return; }
            automatic_core::diagnostic(&self.log, format!("Подключение подтверждено; итоговое ядро: {}", pending.chosen.recipe.description()));
            i.confirmed_core = Some((pending.profile_key.clone(),pending.chosen.clone()));
            next.automatic_core_configs.insert(pending.profile_key, pending.chosen);
            // Bound storage to present profiles and a modest independent cache.
            let valid: HashSet<_> = next.profiles.iter().map(Profile::key).collect();
            next.automatic_core_configs.retain(|key,_| valid.contains(key));
            while next.automatic_core_configs.len()>4096 {
                let key = next.automatic_core_configs.keys().next().cloned().unwrap();
                next.automatic_core_configs.remove(&key);
            }
        } else {
            automatic_core::diagnostic(&self.log, format!("{} — VPN не подключён: {}", pending.chosen.recipe.description(),
                error.map(automatic_core::failure_reason).unwrap_or("подключение завершилось без подтверждения")));
            i.confirmed_core = None;
            next.automatic_core_configs.remove(&pending.profile_key);
        }
        next.automatic_core_result = None; // legacy v2 fingerprint is not a recipe
        if next.automatic_core_configs != state.automatic_core_configs || next.automatic_core_result != state.automatic_core_result {
            if i.repo.commit(next).await.is_err() {
                self.log.lock().unwrap_or_else(|e|e.into_inner()).add("Не удалось сохранить результат автоподбора.");
            }
        }
    }

    async fn connection_result(&self, result: Result<CoreState>) {
        let mut i = self.inner.lock().await;
        i.auto_selecting = false;
        i.core_selecting = false;
        match result {
            Ok(core) => {
                i.last_server_check = Instant::now();
                if i.auto_special_qwdtt() {
                    match core.status.as_str() {
                        "connected" => automatic_core::diagnostic(&self.log, "qWDTT: подключение подтверждено, используется встроенный адаптер sing-box"),
                        "connecting" => automatic_core::diagnostic(&self.log, "qWDTT: ожидаем подтверждения запуска адаптера"),
                        "error" => automatic_core::diagnostic(&self.log, format!("qWDTT: адаптер не подключён: {}", core.error.as_deref().map(automatic_core::failure_reason).unwrap_or("нет подтверждения"))),
                        _ => {}
                    }
                }
                i.keep_connection_error = core.status == "error" && core.error.is_some();
                i.connection_error_code = if core.status == "error" {
                    Some(core.error.as_deref().map_or("unknown", automatic_core::classify))
                } else { None };
                if core.status == "connecting" {
                    if let Some(pending) = i.pending_core.as_mut() {
                        automatic_core::diagnostic(&self.log, "Ожидаем подтверждения запуска VPN");
                        // Android may have waited for a lengthy permission dialog.
                        // The service bind grace begins ONLY after native start.
                        pending.started = Instant::now();
                    }
                }
                self.finish_pending_core(&mut i, &core.status, core.error.as_deref()).await;
                i.core = core;
            }
            Err(error) => {
                if i.repo.state.automatic_core {
                    if i.pending_core.is_none() {
                        automatic_core::diagnostic(&self.log, format!("Подключение не выполнено: {}", automatic_core::failure_reason(&error)));
                    }
                } else {
                    self.log.lock().unwrap_or_else(|e| e.into_inner()).add(&error);
                }
                i.keep_connection_error = true;
                i.connection_error_code = Some(automatic_core::classify(&error));
                self.finish_pending_core(&mut i, "error", Some(&error)).await;
                i.core.status = "error".into();
                i.core.error = Some(error);
                i.active = None;
                i.active_dns = None;
            }
        }
    }
    async fn select_auto_server(
        self: &Arc<Self>,
        running: bool,
        source: Option<&str>,
    ) -> Result<()> {
        let (plan, settings) = {
            let mut i = self.inner.lock().await;
            let mut state = i.repo.state.clone();
            if let Some(source) = source {
                if !state.valid_server_source(source) {
                    return Err("Источник серверов уже удалён.".into());
                }
                state.server_source = Some(source.into());
            }
            let plan = AutoPlan::new(&state, false)?;
            if !state.settings.auto_server
                || state.server_source != i.repo.state.server_source
                || state.auto_server_result.is_some()
            {
                state.settings.auto_server = true;
                state.auto_server_result = None;
                i.repo.commit(state).await?;
            }
            (plan, i.repo.state.settings.clone())
        };
        if running {
            self.disconnect().await?;
            return self.connect().await;
        }

        self.cancel_measurement().await;
        self.cancel_connector().await;
        {
            let mut i = self.inner.lock().await;
            i.auto_server_error = None;
            i.auto_selecting = true;
            i.connection_error_code = None;
        }
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            let mut plan = plan;
            let result = e.auto_preview(&mut plan, &settings).await;
            if plan.stamp.automatic {
                if let Err(error) = &result {
                    automatic_core::diagnostic(&e.log, format!("Подбор сервера не выполнен: {}", automatic_core::failure_reason(error)));
                }
            }
            let _gate = e.gate.lock().await;
            let mut i = e.inner.lock().await;
            if i.repo.state.settings.auto_server {
                i.auto_server_error = result.err();
                if e.lite_edition {
                    i.connection_error_code =
                        i.auto_server_error.as_deref().map(automatic_core::classify);
                    if let Some(error) = i.auto_server_error.clone() {
                        i.core = CoreState {
                            status: "error".into(),
                            error: Some(error),
                            ..Default::default()
                        };
                        i.keep_connection_error = true;
                    }
                }
            }
            i.auto_selecting = false;
            i.core_selecting = false;
        }));
        Ok(())
    }
    async fn save_auto_server(repo: &mut Repository, ranked: &[String]) -> Result<Profile> {
        let state = &repo.state;
        let profiles = server_candidates(state)?
            .into_iter()
            .collect::<BTreeMap<_, _>>();
        let (key, profile) = ranked
            .iter()
            .find_map(|key| profiles.get(key).map(|profile| (key, profile)))
            .ok_or("Список серверов изменился. Повторите автоподбор.")?;
        let profile = (**profile).clone();
        if state.selected.as_ref() != Some(key) || state.auto_server_result.as_ref() != Some(key) {
            let mut state = state.clone();
            state.selected = Some(key.clone());
            state.auto_server_result = Some(key.clone());
            repo.commit(state).await?;
        }
        Ok(profile)
    }

    async fn prepare_manual(
        &self,
        manual: Option<Profile>,
        mut settings: Settings,
        automatic: bool,
    ) -> Result<(Profile, Settings)> {
        let p = manual.ok_or("Сервер уже удалён.")?;
        if !settings.auto_dns {
            return Ok((p, settings));
        }
        let ranked = dns::ranked(&settings).await?;
        let _gate = self.gate.lock().await;
        let mut i = self.inner.lock().await;
        let current = &i.repo.state.settings;
        if automatic
            && automatic_core::ordinary(&p)
            && (!i.repo.state.automatic_core || current != &settings)
        {
            return Err("Настройки изменились. Повторите подключение.".into());
        }
        let dns = if current.auto_dns {
            if current.dns_kind != settings.dns_kind {
                return Err("Протокол DNS изменился. Повторите подключение.".into());
            }
            Some(dns::fastest_allowed(ranked, current)?)
        } else {
            None
        };
        settings.cloudflare_dns = current.cloudflare_dns;
        settings.dns_exclusions.clone_from(&current.dns_exclusions);
        settings.bootstrap_dns.clone_from(&current.bootstrap_dns);
        settings.dns_kind.clone_from(&current.dns_kind);
        settings.auto_dns = dns.is_some();
        if let Some(choice) = dns {
            settings.dns_server = choice.dns_server.into();
            settings.dns_tls_name = choice.dns_tls_name.into();
        } else {
            settings.dns_server.clone_from(&current.dns_server);
            settings.dns_tls_name.clone_from(&current.dns_tls_name);
        }
        let k = p.key();
        let p = i
            .repo
            .state
            .profiles
            .iter()
            .find(|p| p.key() == k)
            .cloned()
            .ok_or("Сервер уже удалён.")?;
        i.active = Some(k);
        i.active_dns = dns.filter(|_| p.protocol() != zapret::SOURCE).map(|p| p.id);
        i.auto_selecting = false;
        i.core_selecting = false;
        Ok((p, settings))
    }
    async fn check_auto_server(self: &Arc<Self>) {
        let watching = {
            let mut i = self.inner.lock().await;
            if !i.watch_network() {
                i.network_watch = NetworkWatch::default();
                if !i.server_check_due() {
                    return;
                }
                false
            } else {
                true
            }
        };
        // Never hold the command gate during an OS query or a call to Android's main thread.
        let network = if watching {
            self.host.physical_network().await
        } else {
            None
        };
        let Ok(_gate) = self.gate.try_lock() else {
            return;
        };
        if self.closed.load(Ordering::SeqCst) {
            return;
        }
        let changed = {
            let mut i = self.inner.lock().await;
            if watching != i.watch_network() {
                return;
            }
            let changed = watching && i.network_watch.observe(network);
            if !changed && (!i.server_check_due() || i.network_watch.pending.is_some()) {
                return;
            }
            changed
        };
        if self
            .measurement
            .lock()
            .await
            .as_ref()
            .is_some_and(|t| !t.is_finished())
        {
            return;
        }
        let (plan, settings, active) = {
            let mut i = self.inner.lock().await;
            i.last_server_check = Instant::now();
            if changed {
                i.network_watch.baseline = network;
                i.network_watch.pending = None;
            }
            let state = &i.repo.state;
            // Local zapret strategies cannot run alongside an established session.
            if state.server_source() == zapret::SOURCE {
                return;
            }
            let plan = match AutoPlan::new(state, true) {
                Ok(plan) => plan,
                Err(error) => {
                    i.auto_server_error = Some(error);
                    return;
                }
            };
            let Some(active) = i.active.clone() else {
                return;
            };
            if plan.groups.is_empty() {
                return;
            }
            i.auto_server_error = None;
            (plan, i.repo.state.settings.clone(), active)
        };
        let e = self.clone();
        *self.measurement.lock().await = Some(tokio::spawn(async move {
            let automatic = plan.stamp.automatic;
            let result = e
                .periodic_priority(plan, settings, active, ServerCheck { network, changed })
                .await;
            if automatic {
                if let Err(error) = &result {
                    automatic_core::diagnostic(&e.log, format!("Повторный подбор: {}", automatic_core::failure_reason(error)));
                }
            }
            let mut i = e.inner.lock().await;
            i.measure_pending.clear();
            i.measure_total = i.measure_completed;
            if let Err(error) = result {
                i.auto_server_error = Some(error);
            }
        }));
    }
    async fn periodic_priority(
        self: &Arc<Self>,
        mut plan: AutoPlan,
        settings: Settings,
        active: String,
        check: ServerCheck,
    ) -> Result<()> {
        for index in 0..plan.groups.len() {
            self.policy_ok(&plan, &settings).await?;
            plan.groups[index].screen_proxy(&plan.stamp, &self.log).await;
            let group = &plan.groups[index];
            self.inner.lock().await.begin_ping(
                if group.method == settings.latency_method {
                    &group.profiles
                } else {
                    &[]
                },
                &settings.latency_method,
            );
            let mut r = self
                .rank_group(group, &settings, &plan.stamp, Some(&active))
                .await?;
            // Only cache results actually measured with the user's selected
            // method. A qWDTT raw compatibility probe is not TCP/ICMP/Incy.
            if group.method == settings.latency_method {
                let scope = ping_cache::Scope::new(&group.method, &settings);
                let mut i = self.inner.lock().await;
                for (k, v) in &r.samples {
                    i.accept_ping(k, v.clone(), &group.method, &settings, &scope);
                }
                drop(i);
                self.flush_ping_cache().await;
            }
            self.policy_ok(&plan, &settings).await?;
            let ordered = r.ordered(&group.profiles);
            if let Some(best) = ordered.first() {
                let current = ordered.iter().find(|k| *k == &active);
                let keep = settings.keep_working_auto_server && !check.changed;
                if current.is_some_and(|k| {
                    keep || r.samples[k].milliseconds <= r.samples[best].milliseconds
                }) {
                    return Ok(());
                }
                let winner = best.clone();
                let tested = r.recipes.remove(best);
                return self
                    .finish_server_check(&active, settings, check, plan, winner, tested)
                    .await;
            }
            if !r.complete {
                return Err(server_priority::INCOMPLETE.into());
            }
        }
        Err(automatic_core::UNREACHABLE.into())
    }
    async fn start_measurement(
        self: &Arc<Self>,
        profiles: Vec<(String, Profile)>,
        settings: Settings,
        method: String,
        active: Option<String>,
    ) {
        self.inner.lock().await.begin_ping(&profiles, &method);
        let e = self.clone();
        *self.measurement.lock().await = Some(tokio::spawn(async move {
            let scope = ping_cache::Scope::new(&method, &settings);
            let mut measurements = server_measurements(
                e.host.as_ref(),
                profiles,
                &settings,
                &method,
                active.as_deref(),
            );
            while let Some((key, value)) = measurements.next().await {
                e.inner
                    .lock()
                    .await
                    .accept_ping(&key, value, &method, &settings, &scope);
            }
            drop(measurements);
            e.flush_ping_cache().await;
        }));
    }
    async fn finish_server_check(
        self: &Arc<Self>,
        active: &str,
        settings: Settings,
        check: ServerCheck,
        plan: AutoPlan,
        winner: String,
        tested: Option<AutomaticCoreConfig>,
    ) -> Result<()> {
        let mut next = settings.clone();
        let mut active_dns = None;
        if settings.auto_dns {
            let preset = dns::fastest_allowed(dns::ranked(&settings).await?, &settings)?;
            next.dns_server = preset.dns_server.into();
            next.dns_tls_name = preset.dns_tls_name.into();
            active_dns = Some(preset.id);
        }
        if check.network.is_some() && self.host.physical_network().await != check.network {
            return Ok(());
        }
        let running = |s: &str| s == "connected" || (check.changed && s == "connecting");
        let _gate = self.gate.lock().await;
        if self.closed.load(Ordering::SeqCst) || !running(&self.host.snapshot().await?.status) {
            return Ok(());
        }
        {
            let mut i = self.inner.lock().await;
            if !running(&i.core.status)
                || i.active.as_deref() != Some(active)
                || i.repo.state.settings != settings
                || plan.stamp.check(&i.repo.state).is_err()
            {
                return Ok(());
            }
            Self::save_auto_server(&mut i.repo, std::slice::from_ref(&winner)).await?;
        }
        self.measurement.lock().await.take();
        self.disconnect().await?;
        {
            let mut i = self.inner.lock().await;
            i.active = Some(winner.clone());
            i.active_dns = active_dns;
            i.core.status = "connecting".into();
        }
        let previous = active.to_owned();
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            let mut result = e
                .auto_start_one(
                    &plan,
                    &winner,
                    &next,
                    &settings,
                    active_dns,
                    tested.as_ref(), None,
                )
                .await;
            let failure = result.as_ref().err().cloned().or_else(|| {
                result
                    .as_ref()
                    .ok()
                    .filter(|s| s.status == "error")
                    .map(|s| {
                        s.error
                            .clone()
                            .unwrap_or_else(|| "Не удалось подключиться.".into())
                    })
            });
            if let Some(error) = failure {
                if !server_priority::must_stop(&error)
                    && error != server_priority::CHANGED
                    && error != server_priority::INCOMPLETE
                    && e.policy_ok(&plan, &settings).await.is_ok()
                    && e.host.auto_retry_allowed().await
                {
                    {
                        let mut i = e.inner.lock().await;
                        e.finish_pending_core(&mut i, "error", Some(&error)).await;
                        i.auto_server_error =
                            Some("Не удалось переключиться на новый сервер.".into());
                    }
                    // Restore the previous connection directly only when it participated
                    // in the SAME comparable priority/method group. Otherwise re-run
                    // selection after this failed start: never leapfrog untested primaries.
                    let together = plan.groups.iter().any(|g| {
                        g.profiles.iter().any(|(k, _)| k == &winner)
                            && g.profiles.iter().any(|(k, _)| k == &previous)
                    });
                    // A periodic rank only certified one recipe on the new
                    // server. Reject that specific recipe, not the whole server:
                    // a lower primary recipe can still beat the reserve.
                    let rejected = tested.as_ref().map(|c| (winner.as_str(), c.recipe));
                    let mut failed = Vec::new();
                    if rejected.is_none() { failed.push(winner.clone()); }
                    if together && previous != winner {
                        result = e
                            .auto_start_one(&plan, &previous, &next, &settings, active_dns, None, None)
                            .await;
                        failed.push(previous);
                    }
                    let failure = result.as_ref().err().cloned().or_else(|| {
                        result
                            .as_ref()
                            .ok()
                            .filter(|s| s.status == "error")
                            .map(|s| {
                                s.error
                                    .clone()
                                    .unwrap_or_else(|| "Не удалось подключиться.".into())
                            })
                    });
                    if failure.as_deref().is_some_and(|err| {
                        !server_priority::must_stop(err)
                            && err != server_priority::CHANGED
                            && err != server_priority::INCOMPLETE
                    }) && plan
                        .groups
                        .iter()
                        .any(|g| g.profiles.iter().any(|(k, _)| !failed.contains(k)))
                        && e.policy_ok(&plan, &settings).await.is_ok()
                        && e.host.auto_retry_allowed().await
                    {
                        let mut i = e.inner.lock().await;
                        e.finish_pending_core(&mut i, "error", failure.as_deref()).await;
                        drop(i);
                        result = e.auto_connect(plan, settings, &failed, rejected).await;
                    }
                }
            }
            e.connection_result(result).await;
        }));
        Ok(())
    }
    async fn update_subscription(&self, id: &str) -> Result<()> {
        // Serialize refreshes without blocking VPN commands during network I/O.
        let _subscription_gate = self.subscription_gate.lock().await;
        if self.closed.load(Ordering::SeqCst) {
            return Err("Приложение завершает работу.".into());
        }
        let (url, mut hwid) = {
            let mut i = self.inner.lock().await;
            let sub = i
                .repo
                .state
                .subscriptions
                .iter()
                .find(|s| s.id == id)
                .ok_or("Подписка уже удалена.")?;
            if sub.kind == SubscriptionKind::Qwdtt {
                return Ok(());
            }
            let url = sub.url.clone();
            let hwid = i.repo.subscription_hwid(&url).await?;
            (url, hwid)
        };
        let model = if hwid.is_some() {
            let fallback = if self.host.android() { "Android" } else { "Windows PC" };
            let name = tokio::time::timeout(Duration::from_secs(2), self.host.subscription_device_model())
                .await.unwrap_or_else(|_| fallback.into());
            // The settings may have changed during the local model lookup.
            if !self.inner.lock().await.repo.state.settings.send_hwid { hwid = None; }
            hwid.as_ref().map(|_| name)
        } else { None };
        let result: Result<_> = async {
            let fetched = subscriptions::fetch_with_hwid(&url, hwid.as_deref(), model.as_deref()).await?;
            let source = id.to_string();
            tokio::task::spawn_blocking(move || -> Result<_> {
                let report = parser::parse_subscription(&fetched.body, Some(&source))?;
                Ok((report, fetched))
            })
            .await
            .map_err(|_| "Не удалось обработать подписку.".to_string())?
        }
        .await;
        // Merge into the latest state: selection/settings/deletion can change
        // while the subscription is downloading.
        let _gate = self.gate.lock().await;
        if self.closed.load(Ordering::SeqCst) {
            return Err("Приложение завершает работу.".into());
        }
        let mut i = self.inner.lock().await;
        let mut state = i.repo.state.clone();
        if !state.subscriptions.iter().any(|s| s.id == id) {
            return Err("Подписка удалена во время обновления.".into());
        }
        match result {
            Ok((report, fetched)) => {
                if report.profiles.is_empty() {
                    let error = "В обновлении нет валидных серверов. Предыдущие серверы сохранены."
                        .to_string();
                    if let Some(target) = state.subscriptions.iter_mut().find(|s| s.id == id) {
                        target.error = Some(error.clone());
                        target.rejected = report.rejected;
                        target.duplicates = report.duplicates;
                        i.repo.commit(state).await?;
                    }
                    return Err(error);
                }
                let rejected = report.rejected;
                let duplicates = report.duplicates;
                subscriptions::replace_profiles(&mut state, id, report.profiles);
                let target = state
                    .subscriptions
                    .iter_mut()
                    .find(|s| s.id == id)
                    .ok_or("Подписка удалена во время обновления.")?;
                target.last_success = Some(timestamp());
                target.error = None;
                target.userinfo = fetched.userinfo;
                target.description = fetched.description;
                target.rejected = rejected;
                target.duplicates = duplicates;
                if target.auto_name {
                    if let Some(name) = fetched.title {
                        target.name = name;
                    }
                }
                i.repo.commit(state).await?;
                i.prune_ping_profiles();
                Ok(())
            }
            Err(error) => {
                if let Some(s) = state.subscriptions.iter_mut().find(|s| s.id == id) {
                    s.error = Some(error.clone());
                    i.repo.commit(state).await?;
                }
                Err(error)
            }
        }
    }
    pub async fn dispatch(self: &Arc<Self>, method: &str, args: Value) -> Result<Value> {
        if !args.is_object() {
            return Err("Некорректный запрос интерфейса.".into());
        }
        if serde_json::to_vec(&args).map_or(true, |s| s.len() > parser::MAX_BODY + 65536) {
            return Err("Данные запроса слишком большие.".into());
        }
        if self.closed.load(Ordering::SeqCst) && method != "shutdown" {
            return Err("Приложение завершает работу.".into());
        }
        if method == "snapshot" {
            let lines = self.host.take_qwdtt_logs().await;
            if !lines.is_empty() {
                let mut log = self.log.lock().unwrap_or_else(|e| e.into_inner());
                for line in lines {
                    log.add(&line);
                }
            }
            self.refresh().await;
            return Ok(self.snapshot().await);
        }
        if method == "take_import_link" {
            return self.host.take_import_link().await;
        }
        if method == "qwdtt_vk_status" {
            return self.host.qwdtt_vk_status().await;
        }
        if method == "qwdtt_vk_login" {
            return self.host.qwdtt_vk_login().await;
        }
        if method == "qwdtt_vk_logout" {
            return self.host.qwdtt_vk_logout().await;
        }
        if method == "get_subscription_link" {
            let id = args["id"].as_str().ok_or("Не указана подписка.")?;
            let i = self.inner.lock().await;
            let subscription = i
                .repo
                .state
                .subscriptions
                .iter()
                .find(|s| s.id == id)
                .ok_or("Подписка уже удалена.")?;
            return Ok(json!(subscription
                .original_link
                .as_ref()
                .unwrap_or(&subscription.url)));
        }
        // Passive Android tile read: no subscriptions, profile names, snapshots with link data,
        // network checks, permission prompts or connector scheduling. Active is confirmed by Binder.
        if method == "quick_tile_state" || method == "quick_tile_refresh" {
            if method == "quick_tile_refresh" {
                // Issued only during a user-requested transition, never on shade-open.
                self.refresh().await;
            }
            let i = self.inner.lock().await;
            let s = &i.repo.state;
            let has_target = if s.settings.auto_server {
                !s.profiles.is_empty()
            } else {
                s.selected.as_ref().is_some_and(|key| s.profiles.iter().any(|p| &p.key() == key))
            };
            return Ok(json!({"status":i.core.status, "has_target":has_target}));
        }
        if method == "check_http_sites" || method == "public_ip" {
            let site = args
                .get("site")
                .map(|value| value.as_str().ok_or("Некорректный адрес сайта."))
                .transpose()?;
            let status = self.inner.lock().await.core.status.clone();
            if matches!(status.as_str(), "connecting" | "disconnecting") {
                return Err("Дождитесь завершения переключения VPN.".into());
            }
            if method == "public_ip" {
                return self.host.diagnostic(latency::Diagnostic::Ip {
                    connected: status == "connected",
                }).await;
            }
            return self.host.check_http_sites(site).await;
        }
        if method == "check_core_versions" {
            if args.as_object().is_none_or(|a| !a.is_empty()) {
                return Err("Проверка версий не принимает параметры.".into());
            }
            let phase = self.concord.snapshot()["status"].as_str().unwrap_or("unknown").to_owned();
            self.core_versions.start(self.host.clone(), self.concord.directory_for_inventory(), phase);
            return Ok(self.snapshot().await);
        }
        if method == "check_app_update" {
            let _check = self.update_check_gate.lock().await;
            let edition = updates::Edition::from_arg(args.get("edition"))?;
            let update = updates::check(self.host.android(), edition).await?;
            let value = serde_json::to_value(&update)
                .map_err(|_| "Не удалось прочитать сведения об обновлении.")?;
            *self.available_update.lock().await = update;
            return Ok(value);
        }
        if method == "download_app_update" {
            let _check = self.update_check_gate.lock().await;
            let update = self
                .available_update
                .lock()
                .await
                .clone()
                .ok_or("Сначала проверьте наличие обновления приложения.")?;
            let edition = updates::Edition::from_arg(args.get("edition"))?;
            let accepted = args["confirm_install"].as_bool() == Some(true);
            updates::accepted_update(&update, args["version"].as_str(), edition, accepted)?;
            if update.automatic_install {
                if self.host.android() {
                    return Err("Этот установщик предназначен для Windows.".into());
                }
                #[cfg(windows)]
                {
                    updates::start_signed_installer(&update, accepted).await?;
                    *self.available_update.lock().await = None;
                    return Ok(json!({"installer_started":true}));
                }
                #[cfg(not(windows))]
                return Err("Автоматическая установка доступна только в Windows.".into());
            }
            updates::validate_download_url(&update.download_url)?;
            self.host.open_update_url(&update.download_url).await?;
            return Ok(Value::Null);
        }
        if method == "shutdown" {
            self.shutdown().await?;
            return Ok(self.snapshot().await);
        }
        let string = |key: &str| args[key].as_str().unwrap_or("").to_string();
        // Downloading and parsing must not hold the shared command gate.
        if matches!(method, "preview_subscription_url" | "apply_subscription_url" | "discard_subscription_url") {
            return self.replace_url_command(method, &args).await;
        }
        if method == "update_subscription" {
            self.update_subscription(&string("id")).await?;
            return Ok(self.snapshot().await);
        }
        if method == "update_all" {
            let ids = self
                .inner
                .lock()
                .await
                .repo
                .state
                .subscriptions
                .iter()
                .filter(|s| s.kind == SubscriptionKind::Http)
                .map(|s| s.id.clone())
                .collect::<Vec<_>>();
            for id in ids {
                let _ = self.update_subscription(&id).await;
            }
            return Ok(self.snapshot().await);
        }
        let _gate = self.gate.lock().await;
        if self.closed.load(Ordering::SeqCst) {
            return Err("Приложение завершает работу.".into());
        }
        // A manual action always wins, even while the initial subscriptions are downloading.
        if matches!(method, "measure" | "cancel_measure" | "connect" | "toggle" | "disconnect" | "select_auto_server") {
            self.launch_ping.cancel();
        }
        match method {
            "connect"
            | "toggle"
            | "disconnect"
            | "select"
            | "select_auto_server"
            | "remove_profile"
            | "remove_subscription" => {
                let (running, selected, active) = {
                    let i = self.inner.lock().await;
                    (
                        matches!(
                            i.core.status.as_str(),
                            "connecting" | "connected" | "disconnecting"
                        ),
                        i.repo.state.selected.clone(),
                        i.active.clone(),
                    )
                };
                match method {
                    "connect" => {
                        if !running {
                            self.connect().await?;
                        }
                    }
                    "toggle" => {
                        if running {
                            self.disconnect().await?;
                        } else {
                            self.connect().await?;
                        }
                    }
                    "disconnect" => self.disconnect().await?,
                    "select_auto_server" => {
                        self.select_auto_server(running, args["source"].as_str())
                            .await?
                    }
                    "select" => {
                        let key = string("key");
                        let mut i = self.inner.lock().await;
                        if selected.as_ref() != Some(&key) || i.repo.state.settings.auto_server {
                            if !i.repo.state.profiles.iter().any(|p| p.key() == key) {
                                return Err("Сервер уже удалён.".into());
                            }
                            let reconnect = running
                                && (i.core.status != "connected" || active.as_ref() != Some(&key));
                            let mut state = i.repo.state.clone();
                            state.selected = Some(key);
                            state.settings.auto_server = false;
                            state.auto_server_result = None;
                            i.repo.commit(state).await?;
                            i.auto_server_error = None;
                            i.result_method = None;
                            drop(i);
                            self.cancel_measurement().await;
                            if reconnect {
                                self.disconnect().await?;
                                self.connect().await?;
                            } else {
                                self.cancel_measurement().await;
                                if !running {
                                    self.cancel_connector().await;
                                }
                            }
                        }
                    }
                    _ => {
                        let target = if method == "remove_profile" {
                            string("key")
                        } else {
                            string("id")
                        };
                        if method == "remove_subscription" && target == zapret::SOURCE {
                            return Err("Источник zapret 2 входит в комплект приложения.".into());
                        }
                        let active_removed = {
                            let i = self.inner.lock().await;
                            i.repo.state.profiles.iter().any(|p| {
                                Some(p.key()) == active
                                    && if method == "remove_profile" {
                                        p.key() == target
                                    } else {
                                        p.source_id.as_ref() == Some(&target)
                                    }
                            })
                        };
                        if running && active_removed {
                            self.disconnect().await?;
                        }
                        self.cancel_measurement().await;
                        let mut i = self.inner.lock().await;
                        let mut state = i.repo.state.clone();
                        state.auto_allowed_profiles.retain(|key| if method == "remove_profile" {
                            key != &target
                        } else {
                            key.split_once(':').is_none_or(|(source, _)| source != target)
                        });
                        if method == "remove_profile" {
                            state
                                .profiles
                                .retain(|p| p.key() != target || p.source_id.is_some());
                        } else {
                            state.subscriptions.retain(|s| s.id != target);
                            state
                                .profiles
                                .retain(|p| p.source_id.as_ref() != Some(&target));
                        }
                        let valid: HashSet<_> = state.profiles.iter().map(Profile::key).collect();
                        state.auto_reserve_overrides.retain(|key, _| valid.contains(key));
                        if !state
                            .profiles
                            .iter()
                            .any(|p| Some(p.key()) == state.selected)
                        {
                            state.selected = state.profiles.first().map(Profile::key);
                        }
                        i.repo.commit(state).await?;
                        i.prune_ping_profiles();
                    }
                }
            }
            "set_server_source" => {
                let source = string("source");
                let mut i = self.inner.lock().await;
                if !i.repo.state.valid_server_source(&source) {
                    return Err("Источник серверов уже удалён.".into());
                }
                if i.auto_selecting && i.core.status == "connecting" {
                    return Err("Дождитесь завершения автоподбора для подключения.".into());
                }
                if i.repo.state.server_source.as_deref() != Some(&source) {
                    let mut state = i.repo.state.clone();
                    state.server_source = Some(source);
                    state.auto_server_result = None;
                    let cancel = i.auto_selecting && i.core.status != "connecting";
                    i.repo.commit(state).await?;
                    i.auto_server_error = None;
                    i.result_method = None;
                    drop(i);
                    if cancel {
                        self.cancel_connector().await;
                    }
                    self.cancel_measurement().await;
                }
            }
            "import" => {
                let report = parser::import(&string("text"))?;
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                let mut seen: HashSet<_> = state
                    .profiles
                    .iter()
                    .filter(|p| p.source_id.is_none())
                    .map(Profile::identity)
                    .collect();
                let mut imported = 0;
                let mut duplicates = report.duplicates;
                for p in report.profiles {
                    if seen.insert(p.identity()) {
                        state.profiles.push(p);
                        imported += 1;
                    } else {
                        duplicates += 1;
                    }
                }
                if state.selected.is_none() {
                    state.selected = state.profiles.first().map(Profile::key);
                }
                i.repo.commit(state).await?;
                drop(i);
                return Ok(
                    json!({"snapshot":self.snapshot().await,"imported":imported,"rejected":report.rejected,"duplicates":duplicates}),
                );
            }
            "set_server_reserve" => {
                let key = string("key");
                let choice = match args.get("reserve") {
                    Some(Value::Bool(v)) => Some(*v),
                    Some(Value::Null) => None,
                    _ => return Err("Укажите приоритет сервера для автоподбора.".into()),
                };
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                if !state.profiles.iter().any(|p| p.key() == key) { return Err("Сервер уже удалён.".into()); }
                if state.auto_reserve_overrides.get(&key).copied() != choice {
                    if let Some(v) = choice { state.auto_reserve_overrides.insert(key, v); }
                    else { state.auto_reserve_overrides.remove(&key); }
                    state.auto_server_result = None;
                    i.repo.commit(state).await?;
                    i.auto_server_error = None;
                    drop(i);
                    self.cancel_measurement().await;
                }
            }
            "set_server_exclusion" => {
                let key = string("key");
                let exclude = args["excluded"].as_bool().ok_or("Укажите действие для исключения.")?;
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                state.set_server_exclusion(&key, exclude)?;
                i.repo.commit(state).await?;
                i.auto_server_error = None;
                drop(i);
                self.cancel_measurement().await;
            }
            "install_concord" | "cancel_concord" => {
                if args.as_object().is_none_or(|a| !a.is_empty()) {
                    return Err("Установка Concord не принимает адреса или параметры.".into());
                }
                if method == "install_concord" { self.concord.start().await?; }
                else { self.concord.cancel().await; }
            }
            "reset_settings" => { self.reset_settings().await?; self.concord.cancel().await; },
            "settings" => {
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                let mut settings = serde_json::to_value(&state.settings).unwrap();
                let values = args.as_object().ok_or("Некорректный тип настройки.")?;
                if (values.contains_key("core") || values.contains_key("automatic_core"))
                    && matches!(i.core.status.as_str(), "connecting" | "disconnecting") {
                    return Err("Дождитесь завершения подключения, прежде чем менять ядро.".into());
                }
                for (k, v) in values {
                    if k == "automatic_core" {
                        let enabled = v.as_bool().ok_or("Некорректный тип настройки.")?;
                        if state.automatic_core != enabled {
                            state.automatic_core = enabled;
                            state.automatic_core_result = None;
                            state.automatic_core_configs.clear();
                        }
                        continue;
                    }
                    if k == "server_exclusions" {
                        let list = serde_json::from_value(v.clone()).map_err(|_| "Некорректный список серверов.")?;
                        state.replace_server_exclusions(list);
                        settings[k] = json!(state.settings.server_exclusions);
                        continue;
                    }
                    if settings.get(k).is_none() {
                        return Err("Неизвестная настройка.".into());
                    }
                    settings[k] = v.clone();
                }
                // A manual selection wins even when the selected core hasn't changed
                // (or a caller sends both fields together).
                if values.contains_key("core") {
                    state.automatic_core = false;
                    state.automatic_core_result = None;
                    state.automatic_core_configs.clear();
                }
                if self.host.android() {
                    settings["mode"] = json!("tun");
                }
                state.settings =
                    serde_json::from_value(settings).map_err(|_| "Некорректный тип настройки.")?;
                if state.settings.mode != i.repo.state.settings.mode {
                    state.automatic_core_result = None;
                    state.automatic_core_configs.clear();
                }
                if i.repo.state.settings.cloudflare_dns && !state.settings.cloudflare_dns {
                    dns::replace_cloudflare(&mut state.settings);
                }
                state.settings.bypass_domains = state.settings.normalized_bypass_domains()?;
                state.settings.desktop_excluded_app_paths =
                    crate::models::windows_exclusions::normalize(&state.settings.desktop_excluded_app_paths)?;
                state.settings.validate()?;
                if values.contains_key("core") && state.settings.core == "concord" {
                    self.concord.check_for_use().await?;
                }
                let turn_off_launch_ping = !state.settings.ping_on_start;
                let auto_disabled =
                    i.repo.state.settings.auto_server && !state.settings.auto_server;
                let reset_interval = state.settings.auto_server
                    && (!i.repo.state.settings.auto_server
                        || i.repo.state.settings.auto_server_minutes
                            != state.settings.auto_server_minutes);
                let method_changed =
                    i.repo.state.settings.latency_method != state.settings.latency_method;
                let exclusions_changed =
                    i.repo.state.settings.server_exclusions != state.settings.server_exclusions
                    || i.repo.state.auto_allowed_profiles != state.auto_allowed_profiles;
                if method_changed && i.auto_selecting && i.core.status == "connecting" {
                    return Err("Дождитесь завершения автоподбора для подключения.".into());
                }
                let policy_changed = i.repo.state.automatic_core != state.automatic_core
                    || i.repo.state.settings.core != state.settings.core;
                let cancel_autopick = (auto_disabled || method_changed || policy_changed)
                    && i.auto_selecting
                    && !matches!(i.core.status.as_str(), "connecting" | "disconnecting");
                if method_changed
                    || state
                        .auto_server_result
                        .as_ref()
                        .is_some_and(|key| state.settings.server_exclusions.contains(key))
                {
                    state.auto_server_result = None;
                }
                i.repo.commit(state).await?;
                if method_changed { i.result_method = None; }
                if turn_off_launch_ping { self.launch_ping.cancel(); }
                if reset_interval {
                    i.last_server_check = Instant::now();
                }
                if auto_disabled || method_changed || exclusions_changed {
                    i.auto_server_error = None;
                }
                drop(i);
                if cancel_autopick {
                    self.cancel_connector().await;
                }
                self.cancel_measurement().await;
            }
            "add_subscription" => {
                let mut url = string("url").trim().to_string();
                let original_link = if url.to_lowercase().starts_with("lunaris:") {
                    let decoded = subscriptions::subscription_url(&url)?;
                    Some(std::mem::replace(&mut url, decoded))
                } else {
                    None
                };
                let name = string("name")
                    .trim()
                    .chars()
                    .filter(|c| !c.is_control())
                    .take(100)
                    .collect::<String>();
                let id = uuid::Uuid::new_v4().to_string();
                let is_qwdtt = qwdtt::is_share(&url);
                match args.get("kind").and_then(Value::as_str) {
                    Some("qwdtt" | "http") | None if is_qwdtt => {
                        let mut i = self.inner.lock().await;
                        let mut state = i.repo.state.clone();
                        let device = state
                            .qwdtt_device_id
                            .get_or_insert_with(|| uuid::Uuid::new_v4().to_string());
                        let mut profile = qwdtt::profile(&url, id.clone(), device.clone())?;
                        if !name.is_empty() {
                            profile.name = name;
                        }
                        let identity = profile.identity();
                        if state
                            .profiles
                            .iter()
                            .any(|p| p.protocol() == "qwdtt" && p.identity() == identity)
                        {
                            return Err("Этот профиль qWDTT уже добавлен.".into());
                        }
                        state.subscriptions.push(Subscription {
                            id,
                            name: profile.name.clone(),
                            url,
                            original_link,
                            kind: SubscriptionKind::Qwdtt,
                            ..Default::default()
                        });
                        if state.selected.is_none() {
                            state.selected = Some(profile.key());
                        }
                        state.profiles.push(profile);
                        i.repo.commit(state).await?;
                        drop(i);
                        return Ok(self.snapshot().await);
                    }
                    Some("qwdtt") => return Err("Вставьте ссылку qwdtt://config?…".into()),
                    Some("http") | None => {}
                    _ => return Err("Неизвестный тип подписки.".into()),
                }
                let parsed = subscriptions::validate_url(&url)?;
                let sub = Subscription {
                    id: id.clone(),
                    auto_name: name.is_empty(),
                    name: if name.is_empty() {
                        parsed.host_str().unwrap_or("Подписка").into()
                    } else {
                        name
                    },
                    url,
                    original_link,
                    userinfo: json!({}),
                    ..Default::default()
                };
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                state.subscriptions.push(sub);
                i.repo.commit(state).await?;
                drop(i);
                drop(_gate);
                self.update_subscription(&id).await?;
                return Ok(self.snapshot().await);
            }
            "cancel_measure" => self.cancel_measurement().await,
            "measure" => {
                self.cancel_measurement().await;
                let selected_only = args["selected"].as_bool().unwrap_or(false);
                let (profiles, settings, active) = {
                    let i = self.inner.lock().await;
                    if matches!(i.core.status.as_str(), "connecting" | "disconnecting") {
                        return Err("Дождитесь завершения переключения VPN.".into());
                    }
                    let mut profiles = i.repo.state.profiles.clone();
                    if selected_only {
                        profiles.retain(|p| Some(p.key()) == i.repo.state.selected);
                    }
                    if let Some(keys) = args.get("keys") {
                        let keys = keys.as_array().ok_or("Некорректный список серверов.")?;
                        profiles.retain(|p| keys.contains(&json!(p.key())));
                    }
                    (
                        profiles,
                        i.repo.state.settings.clone(),
                        i.active.clone().filter(|_| i.core.status == "connected"),
                    )
                };
                let method = args["method"]
                    .as_str()
                    .unwrap_or_else(|| {
                        if settings.latency_method != "incy"
                            && !profiles.is_empty()
                            && profiles.iter().all(|p| p.protocol() == zapret::SOURCE)
                        {
                            "proxy"
                        } else {
                            &settings.latency_method
                        }
                    })
                    .to_string();
                if !proxy_ping::valid_method(&method) {
                    return Err("Неизвестный метод измерения.".into());
                }
                let profiles = profiles.into_iter().map(|p| (p.key(), p)).collect();
                self.start_measurement(profiles, settings, method, active)
                    .await;
            }
            _ => return Err("Неизвестная команда интерфейса.".into()),
        }
        Ok(self.snapshot().await)
    }
    pub async fn shutdown(&self) -> Result<()> {
        if self.closed.swap(true, Ordering::SeqCst) {
            return Ok(());
        }
        if let Some(task) = self.scheduler.lock().await.take() {
            task.abort();
            let _ = task.await;
        }
        if let Some(task) = self.monitor.lock().await.take() {
            task.abort();
            let _ = task.await;
        }
        let _gate = self.gate.lock().await;
        // No queued install can be admitted after this point. Finish/cancel any
        // install that had already passed its closed check before shutdown.
        self.concord.shutdown().await;
        self.cancel_measurement().await;
        // A profile may have been removed after its last measurement finished.
        self.flush_ping_cache().await;
        if !self.host.android() {
            self.disconnect().await?;
        } else if {
            let i = self.inner.lock().await;
            i.core_selecting || i.auto_selecting
        } {
            // No actual VPN has been started during these trials; cancel their
            // leases rather than making a connection after closing the UI.
            self.cancel_connector().await;
        }
        Ok(())
    }
}

/// Operations provided by Android for permissions, storage and native VPN services.
pub type NativeCall = dyn Fn(&str, Value) -> Result<Value> + Send + Sync;
pub struct AndroidHost {
    pub call: Arc<NativeCall>,
}
#[async_trait]
impl Host for AndroidHost {
    async fn bundled_core_directory(&self) -> Option<PathBuf> {
        let value = self.invoke("bundled_core_directory", json!({})).await.ok()?;
        value.as_str().map(PathBuf::from).filter(|p| p.is_absolute())
    }
    async fn concord_mobile_directory(&self) -> Option<PathBuf> {
        let value = self.invoke("concord_package_root", json!({})).await.ok()?;
        value.as_str().filter(|s| !s.is_empty()).map(PathBuf::from).filter(|p| p.is_absolute())
    }
    async fn physical_network(&self) -> Option<u64> {
        self.invoke("physical_network", json!({})).await.ok()?.as_i64().map(|id| id as u64)
    }
    async fn subscription_device_model(&self) -> String {
        let model = self.invoke("subscription_device_model", json!({})).await.unwrap_or(Value::Null);
        subscriptions::device_model_name(
            model["manufacturer"].as_str().unwrap_or_default(),
            model["model"].as_str().unwrap_or_default(), "Android")
    }
    async fn startup_network_available(&self) -> bool {
        self.invoke("startup_network_available", json!({})).await.ok()
            .and_then(|value| value.as_bool()).unwrap_or(false)
    }
    fn android(&self) -> bool {
        true
    }
    async fn take_qwdtt_logs(&self) -> Vec<String> {
        self.invoke("take_qwdtt_logs", json!({}))
            .await
            .ok()
            .and_then(|value| serde_json::from_value(value).ok())
            .unwrap_or_default()
    }
    async fn encrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        self.vault("vault_encrypt", data).await
    }
    async fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>> {
        self.vault("vault_decrypt", data).await
    }
    async fn connect(&self, p: &Profile, s: &Settings) -> Result<CoreState> {
        let config = config::android(p, s, &secret(), &secret())?;
        let value=self.invoke("connect",json!({"config":config.to_string(),"probe_url":s.probe_url,"verify_connection":s.verify_connection,"server_name":p.name})).await?;
        serde_json::from_value(value)
            .map_err(|_| "Android VPN-служба вернула некорректное состояние.".into())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        serde_json::from_value(self.invoke("disconnect", json!({})).await?)
            .map_err(|_| "Android не подтвердил отключение.".into())
    }
    async fn auto_retry_allowed(&self) -> bool {
        self.invoke("snapshot", json!({})).await.is_ok_and(|s|
            matches!(s["status"].as_str(),Some("disconnected"|"error"))
            && s.get("failure_guard_active").is_none_or(|v|v.as_bool()==Some(false))
            && !s["error"].as_str().is_some_and(server_priority::must_stop))
    }
    async fn idle_for_settings_reset(&self) -> Result<bool> {
        let s = self.invoke("snapshot", json!({})).await?;
        // A fail-closed service can still own the traffic blocker after an error.
        Ok(s["status"] == "disconnected"
            && s.get("failure_guard_active").is_none_or(|guard| guard.as_bool() == Some(false)))
    }
    async fn snapshot(&self) -> Result<CoreState> {
        serde_json::from_value(self.invoke("snapshot", json!({})).await?)
            .map_err(|_| "Android VPN-служба вернула некорректное состояние.".into())
    }
    async fn diagnostic(&self, check: latency::Diagnostic<'_>) -> Result<Value> {
        let route = self.site_check_route().await?;
        let results = check.run(route.map(|(port, _)| port)).await?;
        if self.site_check_route().await.ok() != Some(route) {
            return Err("Подключение изменилось во время проверки.".into());
        }
        Ok(results)
    }
    async fn take_import_link(&self) -> Result<Value> {
        self.invoke("take_import_link", json!({})).await
    }
    async fn open_update_url(&self, url: &str) -> Result<()> {
        self.invoke("open_update_url", json!({"url":url})).await?;
        Ok(())
    }
    async fn qwdtt_vk_status(&self) -> Result<Value> {
        self.invoke("qwdtt_vk_status", json!({})).await
    }
    async fn qwdtt_vk_login(&self) -> Result<Value> {
        self.invoke("qwdtt_vk_login", json!({})).await
    }
    async fn qwdtt_vk_logout(&self) -> Result<Value> {
        self.invoke("qwdtt_vk_logout", json!({})).await
    }
    async fn probe_active(&self, settings: &Settings, _proxy_only: bool) -> Latency {
        match self.site_check_route().await {
            Ok(Some(route @ (port, _))) => {
                let result = latency::proxy_get(
                    &settings.probe_url,
                    &format!("http://127.0.0.1:{port}"),
                    None,
                    settings.server_timeout(),
                )
                .await;
                if self.site_check_route().await.ok() != Some(Some(route)) {
                    return Latency::error("Подключение изменилось во время проверки");
                }
                result
            }
            Ok(None) => Latency::error("VPN уже отключён"),
            Err(error) => Latency::error(&error),
        }
    }
    fn probe_many<'a>(
        &'a self,
        profiles: Vec<(String, Profile)>,
        settings: &'a Settings,
    ) -> BoxStream<'a, (String, Latency)> {
        // Concord uses a separately owned native session, never the sing-box/Mihomo
        // batch decoder. Serialize its independent probe leases across a list.
        if profiles.len() < 2 || settings.core == "concord" {
            return stream::iter(profiles)
                .then(move |(key, profile)| async move { (key, self.probe(&profile, settings).await) })
                .boxed();
        }
        let (send, receive) = tokio::sync::mpsc::unbounded_channel();
        let results = stream::unfold(receive, |mut receive| async {
            receive.recv().await.map(|result| (result, receive))
        });
        let host = Self {
            call: self.call.clone(),
        };
        let settings = settings.clone();
        let batch = stream::once(async move {
            host.run_probe_batch(profiles, settings, send).await;
            None
        })
        .filter_map(std::future::ready);
        stream::select(results, batch).boxed()
    }
    async fn probe(&self, profile: &Profile, settings: &Settings) -> Latency {
        let listener = || std::net::TcpListener::bind("127.0.0.1:0");
        let ports = (|| {
            let proxy = listener()?;
            let api = listener()?;
            Ok::<_, std::io::Error>((proxy.local_addr()?.port(), api.local_addr()?.port()))
        })();
        let Ok((port, api_port)) = ports else {
            return Latency::error("Нет свободного порта");
        };
        let mut settings = settings.clone();
        settings.mixed_port = port;
        settings.api_port = api_port;
        let password = secret();
        let config = match config::android_proxy_probe(profile, &settings, &secret(), &password) {
            Ok(config) => config,
            Err(error) => return Latency::error(&error),
        };
        let qwdtt = profile.protocol() == "qwdtt";
        let id = uuid::Uuid::new_v4().to_string();
        let (mut send, receive) = tokio::sync::oneshot::channel();
        let host = Self {
            call: self.call.clone(),
        };
        // Keep ownership of the native lease if the measurement task is cancelled.
        tokio::spawn(async move {
            let start = host.invoke(
                "proxy_probe_start",
                json!({
                    "id": id, "config": config.to_string(), "probe_url": settings.probe_url,
                    "port": port, "mihomo": config.get("sever_mihomo").is_some(), "qwdtt": qwdtt,
                }),
            );
            let result = async {
                start.await?;
                Ok::<_, String>(
                    android_proxy_get(&settings, port, "lunaris", &password).await,
                )
            };
            let result = tokio::select! {
                biased;
                _ = send.closed() => None,
                result = tokio::time::timeout(Duration::from_secs(if qwdtt { 145 } else { 40 }), result) => Some(match result {
                    Ok(Ok(result)) => result,
                    Ok(Err(error)) => Latency::error(&error),
                    Err(_) => Latency::error("Истекло время запуска прокси сервера"),
                }),
            };
            let _ = host.invoke("proxy_probe_stop", json!({"id": id})).await;
            if let Some(result) = result {
                let _ = send.send(result);
            }
        });
        receive
            .await
            .unwrap_or_else(|_| Latency::error("Прокси сервера недоступен"))
    }
}
impl AndroidHost {
    async fn run_probe_batch(
        &self,
        candidates: Vec<(String, Profile)>,
        settings: Settings,
        results: tokio::sync::mpsc::UnboundedSender<(String, Latency)>,
    ) {
        let (mihomo, sing_box) =
            crate::config::android_probe_batch(candidates, &settings, &results);
        tokio::join!(
            self.run_probe_group(mihomo, true, &settings, &results),
            self.run_probe_group(sing_box, false, &settings, &results),
        );
    }

    async fn run_probe_group(
        &self,
        group: Option<config::AndroidProbeGroup>,
        mihomo: bool,
        settings: &Settings,
        results: &tokio::sync::mpsc::UnboundedSender<(String, Latency)>,
    ) {
        let Some(group) = group else { return };
        let id = uuid::Uuid::new_v4().to_string();
        // The lease must stop the service even if the caller drops the result stream.
        let mut lease = AndroidProbeLease {
            call: self.call.clone(),
            id: Some(id.clone()),
        };
        let started = self
            .invoke(
                "proxy_probe_start",
                json!({
                    "id": id, "config": group.config.to_string(), "probe_url": settings.probe_url,
                    "mihomo": mihomo,
                }),
            )
            .await;
        match started {
            Ok(_) => {
                let password = group.password.as_str();
                stream::iter(group.probes)
                    .for_each_concurrent(settings.core_memory.launch_probe_width() * 2, |probe| async move {
                        let result = if let Some((port, qwdtt)) = probe.sidecar {
                            if wait_for_probe_port(port, if qwdtt { 120 } else { 12 }).await {
                                android_proxy_get(settings, probe.port, &probe.username, password).await
                            } else if qwdtt {
                                Latency::error("Ядро qWDTT не подтвердило подключение")
                            } else {
                                Latency::error("Мост Xray не запустился")
                            }
                        } else {
                            android_proxy_get(settings, probe.port, &probe.username, password).await
                        };
                        let _ = results.send((probe.key, result));
                    })
                    .await;
            }
            Err(error) => {
                for probe in group.probes {
                    let _ = results.send((probe.key, Latency::error(&error)));
                }
            }
        }
        let _ = self.invoke("proxy_probe_stop", json!({"id": id})).await;
        lease.id = None;
    }

    async fn site_check_route(&self) -> Result<Option<(u16, u64)>> {
        let snapshot = self.invoke("snapshot", json!({})).await?;
        let port = snapshot["site_proxy_port"]
            .as_u64()
            .and_then(|n| u16::try_from(n).ok());
        match (snapshot["status"].as_str(), port) {
            (Some("connected"), Some(port)) if port != 0 => snapshot["site_proxy_session"]
                .as_u64()
                .filter(|session| *session > 0)
                .map(|session| Some((port, session)))
                .ok_or_else(|| "Не удалось определить текущий сеанс VPN.".into()),
            (Some("disconnected" | "error"), Some(0)) => Ok(None),
            (Some("connecting" | "disconnecting"), _) => {
                Err("Дождитесь завершения переключения VPN.".into())
            }
            _ => Err("Не удалось определить маршрут проверки сайта на Android.".into()),
        }
    }

    pub async fn invoke(&self, method: &str, args: Value) -> Result<Value> {
        let call = self.call.clone();
        let method = method.to_string();
        tokio::task::spawn_blocking(move || call(&method, args))
            .await
            .map_err(|_| "Android bridge stopped".to_string())?
    }
    async fn vault(&self, method: &str, data: &[u8]) -> Result<Vec<u8>> {
        let value = self
            .invoke(method, json!({"data":subscriptions::b64(data)}))
            .await?;
        parser::unbase64(value.as_str().ok_or("Android Keystore недоступен.")?)
    }
}

struct AndroidProbeLease {
    call: Arc<NativeCall>,
    id: Option<String>,
}

impl Drop for AndroidProbeLease {
    fn drop(&mut self) {
        if let Some(id) = self.id.take() {
            let call = self.call.clone();
            tokio::task::spawn_blocking(move || {
                let _ = call("proxy_probe_stop", json!({"id": id}));
            });
        }
    }
}

async fn wait_for_probe_port(port: u16, seconds: u64) -> bool {
    let local = (std::net::Ipv4Addr::LOCALHOST, port);
    tokio::time::timeout(Duration::from_secs(seconds), async {
        loop {
            let attempt = tokio::time::timeout(
                Duration::from_millis(200),
                tokio::net::TcpStream::connect(local),
            );
            if matches!(attempt.await, Ok(Ok(_))) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .is_ok()
}

async fn android_proxy_get(settings: &Settings, port: u16, username: &str, password: &str) -> Latency {
    if !wait_for_probe_port(port, 4).await {
        return Latency::error("Локальный порт проверки Android недоступен.");
    }
    latency::proxy_get(
        &settings.probe_url,
        &format!("socks5h://127.0.0.1:{port}"),
        Some((username, password)),
        settings.server_timeout(),
    )
    .await
}
