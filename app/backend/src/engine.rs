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
pub type Log = Arc<StdMutex<SafeLog>>;

#[async_trait]
pub trait Host: Send + Sync {
    async fn prepare_zapret_selection(&self) -> Result<()> {
        Ok(())
    }
    fn android(&self) -> bool {
        false
    }
    fn builtin_profiles(&self) -> Vec<Profile> {
        Vec::new()
    }
    async fn encrypt(&self, data: &[u8]) -> Result<Vec<u8>>;
    async fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>>;
    async fn connect(&self, profile: &Profile, settings: &Settings) -> Result<CoreState>;
    async fn disconnect(&self) -> Result<CoreState>;
    async fn snapshot(&self) -> Result<CoreState>;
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
    async fn check_http_sites(&self, _site: Option<&str>) -> Result<Value> {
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
    let excluded = state
        .settings
        .server_exclusions
        .iter()
        .collect::<HashSet<_>>();
    let source = state.server_source();
    let mut supported = state
        .profiles
        .iter()
        .filter(move |p| source == "all" || p.source_id.as_deref().unwrap_or("manual") == source)
        .filter(move |p| {
            ProxyTiming::from_method(&state.settings.latency_method)
                .map_or(true, |timing| timing.allows(p.protocol()))
        })
        .filter(move |p| {
            source == zapret::SOURCE
                || state.settings.latency_method == "proxy"
                || !matches!(p.protocol(), "qwdtt" | zapret::SOURCE)
        })
        .peekable();
    if supported.peek().is_none() {
        return Err("В выбранном источнике нет серверов для этого метода автоподбора.".into());
    }
    let candidates: Vec<_> = supported
        .filter_map(move |p| {
            let key = p.key();
            (!excluded.contains(&key)).then_some((key, p))
        })
        .collect();
    if candidates.is_empty() {
        return Err(
            "Все подходящие серверы в выбранном источнике исключены из автоподбора.".into(),
        );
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

async fn ranked_servers(
    host: &dyn Host,
    candidates: Vec<(String, Profile)>,
    settings: &Settings,
) -> Result<Vec<String>> {
    let method = settings.latency_method.as_str();
    let order: BTreeMap<_, _> = candidates
        .iter()
        .enumerate()
        .map(|(index, (key, _))| (key.clone(), index))
        .collect();
    let measurements = if let Some(timing) = ProxyTiming::from_method(method) {
        proxy_ping::measurements(timing, host, candidates, settings, None)
    } else if candidates.iter().all(|(_, p)| p.protocol() == zapret::SOURCE) {
        host.probe_many(candidates, settings)
    } else {
        stream::iter(candidates)
            .map(|(key, profile)| async move {
                (
                    key,
                    latency::measure(&profile, settings, method, false).await,
                )
            })
            .buffer_unordered(24)
            .take_until(tokio::time::sleep(Duration::from_secs(15)))
            .boxed()
    };
    let mut measured = measurements
        .filter_map(|(key, result)| {
            let index = order[&key];
            async move { result.milliseconds.map(|ms| (ms, index, key)) }
        })
        .collect::<Vec<_>>()
        .await;
    if measured.is_empty() {
        return Err("Ни один VPN-сервер не ответил при автоподборе.".into());
    }
    measured.sort_unstable_by(|(left, a, _), (right, b, _)| left.total_cmp(right).then(a.cmp(b)));
    Ok(measured.into_iter().map(|(_, _, key)| key).collect())
}
struct Inner {
    repo: Repository,
    core: CoreState,
    active: Option<String>,
    active_dns: Option<&'static str>,
    auto_selecting: bool,
    auto_server_error: Option<String>,
    keep_connection_error: bool,
    results: BTreeMap<String, Latency>,
    measure_total: usize,
    last_server_check: Instant,
}
impl Inner {
    fn server_check_due(&self) -> bool {
        let settings = &self.repo.state.settings;
        settings.auto_server
            && self.core.status == "connected"
            && self.active.is_some()
            && self.last_server_check.elapsed()
                >= Duration::from_secs(u64::from(settings.auto_server_minutes) * 60)
    }
}
pub struct Engine {
    inner: Mutex<Inner>,
    host: Arc<dyn Host>,
    pub log: Log,
    gate: Mutex<()>,
    subscription_gate: Mutex<()>,
    connector: Mutex<Option<JoinHandle<()>>>,
    measurement: Mutex<Option<JoinHandle<()>>>,
    scheduler: Mutex<Option<JoinHandle<()>>>,
    monitor: Mutex<Option<JoinHandle<()>>>,
    closed: AtomicBool,
    available_update: Mutex<Option<updates::Update>>,
    update_check_gate: Mutex<()>,
}
impl Engine {
    pub async fn new(directory: PathBuf, host: Arc<dyn Host>, log: Log) -> Result<Arc<Self>> {
        let mut repo = Repository::open(directory, host.clone()).await?;
        // Desktop 0.6.0 selected Mihomo on first launch; retain that default.
        if !repo.directory.join("state.enc").exists() && !host.android() {
            repo.state.settings.core = "mihomo".into();
        }
        let core = if host.android() {
            host.snapshot().await?
        } else {
            CoreState::default()
        };
        let active = (core.status == "connected")
            .then(|| repo.state.selected.clone())
            .flatten();
        let e = Arc::new(Self {
            inner: Mutex::new(Inner {
                repo,
                core,
                active,
                active_dns: None,
                auto_selecting: false,
                auto_server_error: None,
                keep_connection_error: false,
                results: BTreeMap::new(),
                measure_total: 0,
                last_server_check: Instant::now(),
            }),
            host,
            log,
            gate: Mutex::new(()),
            subscription_gate: Mutex::new(()),
            connector: Mutex::new(None),
            measurement: Mutex::new(None),
            scheduler: Mutex::new(None),
            monitor: Mutex::new(None),
            closed: AtomicBool::new(false),
            available_update: Mutex::new(None),
            update_check_gate: Mutex::new(()),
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
                        i.repo.state.settings.auto_server
                            && (i.core.status == "connecting" || i.server_check_due())
                    } {
                        e.refresh().await;
                    }
                    e.check_server_interval().await;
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
        json!({"version":crate::VERSION,"platform":if self.host.android(){"android"}else{"windows"},"cores":{"sing-box":crate::SING_BOX,"mihomo":crate::MIHOMO},"status":i.core.status,"error":i.core.error,"stats":i.core.stats,"selected":state.selected,"active":i.active,"settings":state.settings,
            "dns_presets":dns::PRESETS,"active_dns":i.active_dns,"auto_selecting":i.auto_selecting,
            "auto_server_result":state.auto_server_result,"auto_server_error":i.auto_server_error,"server_source":state.server_source(),"builtin_sources":builtin_sources,
            "profiles":state.profiles.iter().map(|p| {
                let mut summary = json!({"key":p.key(),"name":p.name,"protocol":p.protocol(),"source_id":p.source_id});
                if qwdtt::teams_only(p) {
                    summary["qwdtt_teams_only"] = json!(true);
                }
                summary
            }).collect::<Vec<_>>(),
            "subscriptions":state.subscriptions.iter().map(|s|json!({"id":s.id,"name":s.name,"kind":s.kind,"description":s.description,"error":s.error,"last_success":s.last_success,"userinfo":s.userinfo,"count":state.profiles.iter().filter(|p|p.source_id.as_ref()==Some(&s.id)).count(),"rejected":s.rejected.len(),"duplicates":s.duplicates})).collect::<Vec<_>>(),
            "logs":self.log.lock().unwrap_or_else(|e|e.into_inner()).lines,"latency":i.results,"measuring":measuring,"measure_total":i.measure_total})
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
            Ok(core) => {
                let mut i = self.inner.lock().await;
                if i.keep_connection_error && core.status == "disconnected" && core.error.is_none()
                {
                    return;
                }
                i.keep_connection_error = core.status == "error" && core.error.is_some();
                if core.error != i.core.error {
                    if let Some(error) = &core.error {
                        self.log
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .add(error);
                    }
                }
                if core.status == "connected" && i.core.status != "connected" {
                    i.last_server_check = Instant::now();
                }
                i.core = core;
                if matches!(i.core.status.as_str(), "disconnected" | "error") {
                    i.active = None;
                    i.active_dns = None;
                } else if i.core.status == "connected" && i.active.is_none() {
                    i.active = i.repo.state.selected.clone();
                }
            }
            Err(error) => {
                let mut i = self.inner.lock().await;
                if !i.keep_connection_error {
                    i.core.status = "error".into();
                    i.core.error = Some(error);
                }
            }
        }
    }
    async fn cancel_measurement(&self) {
        if let Some(task) = self.measurement.lock().await.take() {
            task.abort();
            let _ = task.await;
        }
    }
    async fn cancel_connector(&self) {
        if let Some(task) = self.connector.lock().await.take() {
            task.abort();
            let _ = task.await;
        }
        self.inner.lock().await.auto_selecting = false;
    }
    async fn disconnect(&self) -> Result<()> {
        self.cancel_measurement().await;
        self.cancel_connector().await;
        {
            let mut i = self.inner.lock().await;
            i.keep_connection_error = false;
            i.core.status = "disconnecting".into();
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
                    Ok(())
                } else {
                    Err(error.unwrap_or(
                        "Не удалось завершить подключение. Повторите отключение.".into(),
                    ))
                }
            }
            Err(error) => {
                i.core.status = "error".into();
                i.core.error = Some(error.clone());
                Err(error)
            }
        }
    }
    async fn connect(self: &Arc<Self>) -> Result<()> {
        self.cancel_measurement().await;
        self.cancel_connector().await;
        let (manual, candidates, settings) = {
            let mut i = self.inner.lock().await;
            let state = &i.repo.state;
            let manual = state
                .profiles
                .iter()
                .find(|p| Some(p.key()) == state.selected)
                .cloned();
            let mut settings = state.settings.clone();
            if state.profiles.is_empty() || (!settings.auto_server && manual.is_none()) {
                return Err("Добавьте подписку или импортируйте сервер.".into());
            }
            let candidates = if settings.auto_server {
                Some(
                    server_candidates(state)?
                        .into_iter()
                        .map(|(key, p)| (key, p.clone()))
                        .collect(),
                )
            } else {
                None
            };
            let uses_zapret = if settings.auto_server {
                state.server_source() == zapret::SOURCE
            } else {
                manual.as_ref().is_some_and(|p| p.protocol() == zapret::SOURCE)
            };
            if uses_zapret {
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
            i.auto_server_error = None;
            i.core = CoreState {
                status: "connecting".into(),
                ..Default::default()
            };
            (manual, candidates, settings)
        };
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            let result = match e.prepare_connection(manual, candidates, settings).await {
                Ok((profile, settings)) => e.host.connect(&profile, &settings).await,
                Err(error) => Err(error),
            };
            e.connection_result(result).await;
        }));
        Ok(())
    }
    async fn connection_result(&self, result: Result<CoreState>) {
        let mut i = self.inner.lock().await;
        i.auto_selecting = false;
        match result {
            Ok(core) => {
                i.last_server_check = Instant::now();
                i.keep_connection_error = core.status == "error" && core.error.is_some();
                i.core = core;
            }
            Err(error) => {
                self.log
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .add(&error);
                i.keep_connection_error = true;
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
        let (candidates, settings) = {
            let mut i = self.inner.lock().await;
            let mut state = i.repo.state.clone();
            if let Some(source) = source {
                if !state.valid_server_source(source) {
                    return Err("Источник серверов уже удалён.".into());
                }
                state.server_source = Some(source.into());
            }
            let candidates = server_candidates(&state)?
                .into_iter()
                .map(|(key, p)| (key, p.clone()))
                .collect();
            if !state.settings.auto_server || state.server_source != i.repo.state.server_source {
                state.settings.auto_server = true;
                state.auto_server_result = None;
                i.repo.commit(state).await?;
            }
            (candidates, i.repo.state.settings.clone())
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
        }
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            let ranked = ranked_servers(e.host.as_ref(), candidates, &settings).await;
            let _gate = e.gate.lock().await;
            let mut i = e.inner.lock().await;
            if i.repo.state.settings.auto_server {
                let result = match ranked {
                    Ok(ranked) => Self::save_auto_server(&mut i.repo, &ranked)
                        .await
                        .map(|_| ()),
                    Err(error) => Err(error),
                };
                i.auto_server_error = result.err();
            }
            i.auto_selecting = false;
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

    async fn prepare_connection(
        &self,
        manual: Option<Profile>,
        candidates: Option<Vec<(String, Profile)>>,
        mut settings: Settings,
    ) -> Result<(Profile, Settings)> {
        // Automatic selection runs a series of real connections before connect().
        if candidates.as_ref().is_some_and(|items| {
            !items.is_empty() && items.iter().all(|(_, p)| p.protocol() == zapret::SOURCE)
        }) {
            self.host.prepare_zapret_selection().await?;
        }
        if candidates.is_none() && !settings.auto_dns {
            return Ok((manual.ok_or("Сервер уже удалён.")?, settings));
        }
        let dns = async {
            if settings.auto_dns {
                dns::ranked(&settings).await.map(Some)
            } else {
                Ok(None)
            }
        };
        let servers = async {
            match candidates {
                Some(candidates) => ranked_servers(self.host.as_ref(), candidates, &settings)
                    .await
                    .map(Some),
                None => Ok(None),
            }
        };
        let (dns, ranked) = tokio::try_join!(dns, servers)?;
        // Recheck the candidates against the current list after probing outside the gate.
        let _gate = self.gate.lock().await;
        let mut i = self.inner.lock().await;
        let current = &i.repo.state.settings;
        let dns = match dns {
            Some(ranked) if current.auto_dns => {
                if current.dns_kind != settings.dns_kind {
                    return Err("Протокол DNS изменился. Повторите подключение.".into());
                }
                Some(dns::fastest_allowed(ranked, current)?)
            }
            _ => None,
        };
        settings.cloudflare_dns = current.cloudflare_dns;
        settings.dns_exclusions.clone_from(&current.dns_exclusions);
        settings.bootstrap_dns.clone_from(&current.bootstrap_dns);
        settings.dns_kind.clone_from(&current.dns_kind);
        settings.auto_dns = dns.is_some();
        if let Some(preset) = dns {
            settings.dns_server = preset.dns_server.into();
            settings.dns_tls_name = preset.dns_tls_name.into();
        } else {
            settings.dns_server.clone_from(&current.dns_server);
            settings.dns_tls_name.clone_from(&current.dns_tls_name);
        }
        let profile = if let Some(ranked) = &ranked {
            Self::save_auto_server(&mut i.repo, ranked).await?
        } else {
            let key = manual.as_ref().map(Profile::key);
            i.repo
                .state
                .profiles
                .iter()
                .find(|p| Some(p.key()) == key)
                .cloned()
                .ok_or("Сервер уже удалён.")?
        };
        i.active = Some(profile.key());
        i.active_dns = dns
            .filter(|_| profile.protocol() != zapret::SOURCE)
            .map(|preset| preset.id);
        i.auto_selecting = false;
        Ok((profile, settings))
    }
    async fn check_server_interval(self: &Arc<Self>) {
        let Ok(_gate) = self.gate.try_lock() else {
            return;
        };
        if self.closed.load(Ordering::SeqCst) || !self.inner.lock().await.server_check_due() {
            return;
        }
        if self
            .measurement
            .lock()
            .await
            .as_ref()
            .is_some_and(|t| !t.is_finished())
        {
            return;
        }
        let (profiles, settings, active) = {
            let mut i = self.inner.lock().await;
            i.last_server_check = Instant::now();
            let state = &i.repo.state;
            // Local zapret strategies cannot run alongside an established session.
            if state.server_source() == zapret::SOURCE {
                return;
            }
            let profiles = match server_candidates(state) {
                Ok(profiles) => profiles
                    .into_iter()
                    .filter(|(_, p)| p.protocol() != zapret::SOURCE)
                    .map(|(key, p)| (key, p.clone()))
                    .collect::<Vec<_>>(),
                Err(error) => {
                    i.auto_server_error = Some(error);
                    return;
                }
            };
            if profiles.is_empty() {
                return;
            }
            i.auto_server_error = None;
            (profiles, i.repo.state.settings.clone(), i.active.clone())
        };
        let method = settings.latency_method.clone();
        self.start_measurement(profiles, settings, method, active, true)
            .await;
    }

    async fn start_measurement(
        self: &Arc<Self>,
        profiles: Vec<(String, Profile)>,
        settings: Settings,
        method: String,
        active: Option<String>,
        periodic: bool,
    ) {
        {
            let mut i = self.inner.lock().await;
            i.results.clear();
            i.measure_total = profiles.len();
        }
        let e = self.clone();
        *self.measurement.lock().await = Some(tokio::spawn(async move {
            let mut measurements = server_measurements(
                e.host.as_ref(),
                profiles,
                &settings,
                &method,
                active.as_deref(),
            );
            while let Some((key, result)) = measurements.next().await {
                e.inner.lock().await.results.insert(key, result);
            }
            drop(measurements);
            if periodic {
                if let Some(active) = active {
                    if let Err(error) = e.finish_server_check(&active, settings).await {
                        e.inner.lock().await.auto_server_error = Some(error);
                    }
                }
            }
        }));
    }

    async fn finish_server_check(self: &Arc<Self>, active: &str, settings: Settings) -> Result<()> {
        let winner = {
            let i = self.inner.lock().await;
            let candidates = server_candidates(&i.repo.state)?;
            let (key, best_ms) = candidates
                .into_iter()
                .filter_map(|(key, _)| {
                    let ms = i.results.get(&key)?.milliseconds?;
                    Some((key, ms))
                })
                .min_by(|(_, a), (_, b)| a.total_cmp(b))
                .ok_or("Ни один VPN-сервер не ответил при автоподборе.")?;
            let current_ms = i.results.get(active).and_then(|r| r.milliseconds);
            if current_ms.is_some_and(|ms| settings.keep_working_auto_server || ms <= best_ms) {
                return Ok(());
            }
            key
        };
        // Resolve DNS before interrupting the working tunnel. The command gate
        // remains free so a user action can cancel the entire measurement.
        let mut next = settings.clone();
        let mut active_dns = None;
        if settings.auto_dns {
            let preset = dns::fastest_allowed(dns::ranked(&settings).await?, &settings)?;
            next.dns_server = preset.dns_server.into();
            next.dns_tls_name = preset.dns_tls_name.into();
            active_dns = Some(preset.id);
        }
        let _gate = self.gate.lock().await;
        if self.closed.load(Ordering::SeqCst) || self.host.snapshot().await?.status != "connected" {
            return Ok(());
        }
        let profile = {
            let mut i = self.inner.lock().await;
            if i.core.status != "connected"
                || i.active.as_deref() != Some(active)
                || !i.repo.state.settings.auto_server
                || i.repo.state.settings != settings
            {
                return Ok(());
            }
            Self::save_auto_server(&mut i.repo, &[winner]).await?
        };
        // We hold the command gate. Detach this completed measurement before
        // disconnect() cancels measurement jobs, then use the measured winner once.
        self.measurement.lock().await.take();
        self.disconnect().await?;
        {
            let mut i = self.inner.lock().await;
            i.active = Some(profile.key());
            i.active_dns = active_dns;
            i.core.status = "connecting".into();
        }
        let previous = active.to_owned();
        let e = self.clone();
        *self.connector.lock().await = Some(tokio::spawn(async move {
            let mut result = e.host.connect(&profile, &next).await;
            if result.is_err() || result.as_ref().is_ok_and(|core| core.status == "error") {
                // A latency probe can succeed even when starting the real tunnel
                // fails. Only retry the previous server if it is still eligible.
                let fallback = {
                    let _gate = e.gate.lock().await;
                    let mut i = e.inner.lock().await;
                    if !e.closed.load(Ordering::SeqCst) && i.repo.state.settings == settings {
                        let fallback = Self::save_auto_server(&mut i.repo, &[previous]).await.ok();
                        if let Some(p) = &fallback {
                            i.active = Some(p.key());
                            i.auto_server_error =
                                Some("Не удалось переключиться на новый сервер.".into());
                        }
                        fallback
                    } else {
                        None
                    }
                };
                if let Some(fallback) = fallback {
                    result = e.host.connect(&fallback, &next).await;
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
        let url = {
            let i = self.inner.lock().await;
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
            sub.url.clone()
        };
        let result: Result<_> = async {
            let fetched = subscriptions::fetch(&url).await?;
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
                i.repo.commit(state).await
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
        if method == "check_http_sites" {
            let site = args
                .get("site")
                .map(|value| value.as_str().ok_or("Некорректный адрес сайта."))
                .transpose()?;
            if matches!(
                self.inner.lock().await.core.status.as_str(),
                "connecting" | "disconnecting"
            ) {
                return Err("Дождитесь завершения переключения VPN.".into());
            }
            return self.host.check_http_sites(site).await;
        }
        if method == "check_app_update" {
            let _check = self.update_check_gate.lock().await;
            let update = updates::check(self.host.android()).await?;
            let value = serde_json::to_value(&update)
                .map_err(|_| "Не удалось прочитать сведения об обновлении.")?;
            *self.available_update.lock().await = update;
            return Ok(value);
        }
        if method == "download_app_update" {
            let update = self
                .available_update
                .lock()
                .await
                .clone()
                .ok_or("Сначала проверьте наличие обновления приложения.")?;
            if args["version"].as_str() != Some(update.version.as_str()) {
                return Err("Версия обновления изменилась. Проверьте обновление ещё раз.".into());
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
                        if !state
                            .profiles
                            .iter()
                            .any(|p| Some(p.key()) == state.selected)
                        {
                            state.selected = state.profiles.first().map(Profile::key);
                        }
                        i.repo.commit(state).await?;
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
            "settings" => {
                let mut i = self.inner.lock().await;
                let mut state = i.repo.state.clone();
                let mut settings = serde_json::to_value(&state.settings).unwrap();
                for (k, v) in args.as_object().unwrap() {
                    if settings.get(k).is_none() {
                        return Err("Неизвестная настройка.".into());
                    }
                    settings[k] = v.clone();
                }
                if self.host.android() {
                    settings["mode"] = json!("tun");
                }
                state.settings =
                    serde_json::from_value(settings).map_err(|_| "Некорректный тип настройки.")?;
                if i.repo.state.settings.cloudflare_dns && !state.settings.cloudflare_dns {
                    dns::replace_cloudflare(&mut state.settings);
                }
                state.settings.bypass_domains = state.settings.normalized_bypass_domains()?;
                state.settings.validate()?;
                let auto_disabled =
                    i.repo.state.settings.auto_server && !state.settings.auto_server;
                let reset_interval = state.settings.auto_server
                    && (!i.repo.state.settings.auto_server
                        || i.repo.state.settings.auto_server_minutes
                            != state.settings.auto_server_minutes);
                let method_changed =
                    i.repo.state.settings.latency_method != state.settings.latency_method;
                let exclusions_changed =
                    i.repo.state.settings.server_exclusions != state.settings.server_exclusions;
                if method_changed && i.auto_selecting && i.core.status == "connecting" {
                    return Err("Дождитесь завершения автоподбора для подключения.".into());
                }
                let cancel_autopick = (auto_disabled || method_changed)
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
                self.start_measurement(profiles, settings, method, active, false)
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
        self.cancel_measurement().await;
        if !self.host.android() {
            self.disconnect().await?;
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
    async fn snapshot(&self) -> Result<CoreState> {
        serde_json::from_value(self.invoke("snapshot", json!({})).await?)
            .map_err(|_| "Android VPN-служба вернула некорректное состояние.".into())
    }
    async fn check_http_sites(&self, site: Option<&str>) -> Result<Value> {
        let route = self.site_check_route().await?;
        let results = latency::check_http_sites(route.map(|(port, _)| port), site).await?;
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
        if profiles.len() < 2 {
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
                    android_proxy_get(&settings.probe_url, port, "lunaris", &password).await,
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
            self.run_probe_group(mihomo, true, &settings.probe_url, &results),
            self.run_probe_group(sing_box, false, &settings.probe_url, &results),
        );
    }

    async fn run_probe_group(
        &self,
        group: Option<config::AndroidProbeGroup>,
        mihomo: bool,
        url: &str,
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
                    "id": id, "config": group.config.to_string(), "probe_url": url,
                    "mihomo": mihomo,
                }),
            )
            .await;
        match started {
            Ok(_) => {
                let password = group.password.as_str();
                stream::iter(group.probes)
                    .for_each_concurrent(None, |probe| async move {
                        let result = if let Some((port, qwdtt)) = probe.sidecar {
                            if wait_for_probe_port(port, if qwdtt { 120 } else { 12 }).await {
                                android_proxy_get(url, probe.port, &probe.username, password).await
                            } else if qwdtt {
                                Latency::error("Ядро qWDTT не подтвердило подключение")
                            } else {
                                Latency::error("Мост Xray не запустился")
                            }
                        } else {
                            android_proxy_get(url, probe.port, &probe.username, password).await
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

async fn android_proxy_get(url: &str, port: u16, username: &str, password: &str) -> Latency {
    if !wait_for_probe_port(port, 4).await {
        return Latency::error("Локальный порт проверки Android недоступен.");
    }
    latency::proxy_get(
        url,
        &format!("socks5h://127.0.0.1:{port}"),
        Some((username, password)),
    )
    .await
}
