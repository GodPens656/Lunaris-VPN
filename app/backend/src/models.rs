use crate::Result;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Profile {
    pub name: String,
    pub outbound: Value,
    #[serde(default)]
    pub source_id: Option<String>,
    #[serde(default = "object")]
    pub options: Value,
}
pub fn object() -> Value {
    json!({})
}
impl Profile {
    pub fn identity(&self) -> String {
        // serde_json's sorted maps match Python's sort_keys canonical format.
        let mut value = self.outbound.clone();
        if let Some(map) = value.as_object_mut() {
            map.remove("tag");
            if self.options.as_object().is_some_and(|v| !v.is_empty()) {
                map.insert("share_options".into(), self.options.clone());
            }
        }
        format!(
            "{:x}",
            Sha256::digest(serde_json::to_vec(&value).unwrap_or_default())
        )
    }
    pub fn key(&self) -> String {
        format!(
            "{}:{}",
            self.source_id.as_deref().unwrap_or("manual"),
            self.identity()
        )
    }
    pub fn protocol(&self) -> &str {
        self.outbound["type"].as_str().unwrap_or("")
    }
    pub fn has_vless_encryption(&self) -> bool {
        self.protocol() == "vless"
            && self.options["encryption"].as_str().is_some_and(|s| !s.is_empty() && s != "none")
    }
    /// True only for a valid *non-default* client-side REALITY failure path.
    /// The UI can explain Concord's fail-closed behavior without revealing the path.
    pub fn concord_spiderx_hint(&self) -> bool {
        self.outbound["tls"]["reality"].is_object()
            && self.options["spx"].as_str().is_some_and(|p|
                p.starts_with('/') && p != "/" && !p.chars().any(char::is_control))
    }
    pub fn xray_grpc(&self) -> bool {
        self.outbound["transport"]["type"] == "grpc"
            && (self.options["grpc_mode"] == "multi"
                || self.options["grpc_authority"]
                    .as_str()
                    .is_some_and(|s| !s.is_empty()))
    }
    // Reality hints such as spiderX select Xray in hybrid mode, but are not
    // part of the server transport required for a native Reality connection.
    pub fn sing_box_incompatibility(&self) -> Option<&'static str> {
        if self.outbound["transport"]["type"] == "xhttp" {
            Some("XHTTP")
        } else if self.xray_grpc() {
            Some("gRPC с mode=multi или authority")
        } else if self.options.get("pqv").is_some_and(|v| v.as_str() != Some("")) {
            Some("дополнительную проверку подлинности REALITY (pqv)")
        } else if self.has_vless_encryption() {
            Some("VLESS с дополнительным шифрованием")
        } else {
            None
        }
    }

    pub fn requires_xray(&self) -> bool {
        matches!(self.protocol(), "vless" | "trojan")
            && (self.sing_box_incompatibility().is_some()
                || self.options.get("spx").is_some()
                || self.options.get("support-x25519mlkem768").is_some())
    }
}

/// Soft Go runtime budget per ordinary VPN core, not a process or app RSS cap.
#[derive(Clone, Copy, Serialize, Deserialize, Debug, Default, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CoreMemory {
    #[default]
    System,
    Balanced,
    Low,
}
impl CoreMemory {
    pub fn target_mib(self) -> Option<u32> {
        match self { Self::System => None, Self::Balanced => Some(128), Self::Low => Some(64) }
    }
    pub(crate) fn launch_probe_width(self) -> usize {
        match self { Self::System => 4, Self::Balanced => 2, Self::Low => 1 }
    }
}

#[derive(Clone, Serialize, Deserialize, Debug, PartialEq)]
#[serde(default, deny_unknown_fields)]
pub struct Settings {
    pub profile_transports: crate::transport_preferences::ProfileTransports,
    pub mode: String,
    pub mixed_port: u16,
    pub api_port: u16,
    pub dns_server: String,
    pub dns_tls_name: String,
    pub dns_kind: String,
    pub bootstrap_dns: String,
    pub cloudflare_dns: bool,
    pub auto_dns: bool,
    pub dns_exclusions: Vec<String>,
    pub ipv6: bool,
    pub send_hwid: bool,
    pub update_on_start: bool,
    pub update_minutes: u32,
    pub probe_url: String,
    pub server_timeout_secs: u64,
    pub verify_connection: bool,
    pub ping_on_start: bool,
    pub core_memory: CoreMemory,
    pub latency_method: String,
    pub auto_sort_ping: bool,
    pub auto_server: bool,
    pub fast_auto_server: bool,
    pub keep_working_auto_server: bool,
    pub auto_server_on_network_change: bool,
    pub auto_server_minutes: u32,
    pub server_exclusions: Vec<String>,
    pub minimize_to_tray: bool,
    pub close_to_tray: bool,
    pub core_path: String,
    pub core: String,
    /// Ephemeral auto-recipe constraint. Never persisted or accepted from UI JSON.
    #[serde(skip)]
    pub automatic_strict_hybrid: bool,
    #[serde(skip)]
    pub fast_rank_probe: bool,
    pub mihomo_path: String,
    pub bypass_russian_domains: bool,
    pub bypass_domains: Vec<String>,
    pub desktop_excluded_app_paths: Vec<String>,
    pub qwdtt_vk_auth: bool,
    pub qwdtt_vk_teams: bool,
    pub qwdtt_teams_obfs: String,
    pub qwdtt_mode: String,
}
pub(crate) mod windows_exclusions;
pub(crate) mod server_exclusions;

impl Default for Settings {
    fn default() -> Self {
        Self {
            profile_transports: Default::default(),
            mode: "proxy".into(),
            mixed_port: 2080,
            api_port: 2081,
            dns_server: crate::dns::GOOGLE.dns_server.into(),
            dns_tls_name: crate::dns::GOOGLE.dns_tls_name.into(),
            dns_kind: "https".into(),
            bootstrap_dns: crate::dns::GOOGLE.bootstrap_dns.into(),
            cloudflare_dns: false,
            auto_dns: false,
            dns_exclusions: Vec::new(),
            ipv6: false,
            send_hwid: true,
            update_on_start: true,
            update_minutes: 360,
            probe_url: "https://www.gstatic.com/generate_204".into(),
            server_timeout_secs: 5,
            verify_connection: false,
            ping_on_start: true,
            core_memory: CoreMemory::default(),
            latency_method: crate::proxy_ping::DEFAULT_METHOD.into(),
            auto_sort_ping: true,
            auto_server: false,
            fast_auto_server: true,
            keep_working_auto_server: false,
            auto_server_on_network_change: false,
            auto_server_minutes: 10,
            server_exclusions: Vec::new(),
            minimize_to_tray: true,
            close_to_tray: true,
            core_path: String::new(),
            core: "sing-box".into(),
            automatic_strict_hybrid: false,
            fast_rank_probe: false,
            mihomo_path: String::new(),
            bypass_russian_domains: false,
            bypass_domains: Vec::new(),
            desktop_excluded_app_paths: Vec::new(),
            qwdtt_vk_auth: false,
            qwdtt_vk_teams: false,
            qwdtt_teams_obfs: "profile".into(),
            qwdtt_mode: "raw".into(),
        }
    }
}
impl Settings {
    pub(crate) fn probe_width(&self) -> usize {
        if self.fast_rank_probe && matches!(self.core_memory, CoreMemory::System) {
            8
        } else {
            self.core_memory.launch_probe_width()
        }
    }

    pub fn server_timeout(&self) -> std::time::Duration {
        std::time::Duration::from_secs(self.server_timeout_secs)
    }
    pub fn normalized_bypass_domains(&self) -> Result<Vec<String>> {
        let mut domains = Vec::new();
        for value in &self.bypass_domains {
            let raw = value.trim();
            let invalid = || {
                format!("Некорректный домен «{value}». Введите домен без ссылки, пути, порта и маски, например example.com.")
            };
            if raw.is_empty()
                || raw
                    .chars()
                    .any(|c| c.is_whitespace() || c.is_control() || "/\\:@?#%*[],;".contains(c))
            {
                return Err(invalid());
            }
            let url::Host::Domain(domain) = url::Host::parse(raw).map_err(|_| invalid())? else {
                return Err(invalid());
            };
            let domain = domain.strip_suffix('.').unwrap_or(&domain);
            if domain.len() > 253
                || !domain.contains('.')
                || domain.split('.').any(|label| {
                    label.is_empty()
                        || label.len() > 63
                        || label.starts_with('-')
                        || label.ends_with('-')
                        || !label
                            .bytes()
                            .all(|c| c.is_ascii_alphanumeric() || c == b'-')
                })
            {
                return Err(invalid());
            }
            if !domains.iter().any(|existing| existing == domain) {
                domains.push(domain.to_string());
            }
        }
        Ok(domains)
    }

    pub fn validate(&self) -> Result<()> {
        if !(1..=30).contains(&self.server_timeout_secs) {
            return Err("Введите тайм-аут сервера от 1 до 30 секунд.".into());
        }
        crate::transport_preferences::validate(&self.profile_transports)?;
        if !matches!(self.core.as_str(), "sing-box" | "sing-box-only" | "mihomo" | "concord") {
            return Err("Неизвестное ядро подключения.".into());
        }
        if !matches!(self.mode.as_str(), "proxy" | "tun") {
            return Err("Неизвестный режим подключения.".into());
        }
        if !matches!(
            self.qwdtt_teams_obfs.as_str(),
            "profile" | "audio" | "video" | "unified"
        ) {
            return Err("Неизвестный режим маскировки qWDTT для VK Teams.".into());
        }
        if !matches!(self.qwdtt_mode.as_str(), "auto" | "wg" | "raw") {
            return Err("Допустимые режимы qWDTT — автоматически, WG и Raw.".into());
        }
        if !crate::proxy_ping::valid_method(&self.latency_method) {
            return Err("Неизвестный метод измерения.".into());
        }
        if self.mixed_port < 1024 || self.api_port < 1024 || self.mixed_port == self.api_port {
            return Err("Локальные порты должны различаться и быть в диапазоне 1024–65535.".into());
        }
        if self.dns_server.parse::<std::net::IpAddr>().is_err()
            || self.bootstrap_dns.parse::<std::net::IpAddr>().is_err()
        {
            return Err("Для DNS нужен IP-адрес, чтобы избежать циклического разрешения.".into());
        }
        if !matches!(self.dns_kind.as_str(), "https" | "tls" | "udp") {
            return Err("Выберите HTTPS, TLS или UDP DNS.".into());
        }
        if !self.cloudflare_dns && crate::dns::uses_cloudflare(self) {
            return Err(
                "Cloudflare DNS выключен. Выберите другой DNS или включите Cloudflare DNS.".into(),
            );
        }
        if self
            .dns_exclusions
            .iter()
            .any(|id| !crate::dns::auto_presets().any(|preset| preset.id == id))
        {
            return Err("Неизвестный DNS-сервис в исключениях.".into());
        }
        if self.dns_kind != "udp"
            && (self.dns_tls_name.is_empty()
                || self
                    .dns_tls_name
                    .chars()
                    .any(|c| c.is_whitespace() || c.is_control() || "/:".contains(c)))
        {
            return Err("Введите корректное TLS-имя DNS-сервера.".into());
        }
        if !(1..=10080).contains(&self.auto_server_minutes) {
            return Err("Интервал автоподбора серверов — от 1 до 10 080 минут.".into());
        }
        if self.update_minutes > 10080 {
            return Err("Интервал обновления: 0 (выключено) или 1–10080 минут.".into());
        }
        let url =
            url::Url::parse(&self.probe_url).map_err(|_| "Некорректный адрес HTTPS-проверки.")?;
        if url.scheme() != "https"
            || url.host_str().is_none()
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Err(
                "Адрес проверки соединения должен быть HTTPS URL без учётных данных.".into(),
            );
        }
        self.normalized_bypass_domains()?;
        windows_exclusions::normalize(&self.desktop_excluded_app_paths)?;
        Ok(())
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize, Debug)]
#[serde(rename_all = "lowercase")]
pub enum SubscriptionKind {
    #[default]
    Http,
    Qwdtt,
}

#[derive(Clone, Default, Serialize, Deserialize, Debug)]
pub struct Subscription {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub original_link: Option<String>,
    #[serde(default)]
    pub kind: SubscriptionKind,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub last_success: Option<f64>,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default = "object")]
    pub userinfo: Value,
    #[serde(default)]
    pub rejected: Vec<Rejection>,
    #[serde(default)]
    pub duplicates: usize,
    #[serde(default)]
    pub auto_name: bool,
}
/// Random installation secret for the opt-out subscription identity. Never included in snapshots.
#[derive(Clone, Serialize, Deserialize)]
#[serde(transparent)]
pub struct SubscriptionHwid([u8; 16]);
impl std::fmt::Debug for SubscriptionHwid {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("<private subscription installation ID>")
    }
}
impl SubscriptionHwid {
    pub fn new() -> Self {
        Self(*uuid::Uuid::new_v4().as_bytes())
    }

    /// The provider sees an opaque stable UUID. Separate origins cannot correlate it.
    pub fn for_origin(&self, url: &url::Url) -> String {
        let mut hash = Sha256::new();
        hash.update(b"LunarisVPN subscription HWID v1\0");
        hash.update(self.0);
        hash.update(url.origin().ascii_serialization().as_bytes());
        let digest = hash.finalize();
        let mut bytes = [0;16];
        bytes.copy_from_slice(&digest[..16]);
        uuid::Builder::from_random_bytes(bytes).into_uuid().to_string().to_uppercase()
    }
}

#[derive(Clone, Default, Serialize, Deserialize, Debug)]
pub struct State {
    /// Runtime-only, taken from the installed build, not from shared preferences or UI appearance.
    #[serde(skip)]
    pub lite_server_defaults: bool,
    /// Explicit exceptions to the Lite leading-flag rule, separate from manual exclusions.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub auto_allowed_profiles: Vec<String>,
    /// Explicit per-source/profile priority; absence follows the current protocol.
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub auto_reserve_overrides: std::collections::BTreeMap<String, bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subscription_hwid: Option<SubscriptionHwid>,
    #[serde(default, serialize_with = "serialize_saved_profiles")]
    pub profiles: Vec<Profile>,
    #[serde(default)]
    pub subscriptions: Vec<Subscription>,
    #[serde(default)]
    pub selected: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_server_result: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub server_source: Option<String>,
    /// User preference: choose an ordinary core automatically rather than a fixed core.
    #[serde(default)]
    pub automatic_core: bool,
    /// Private fingerprint of the last confirmed ordinary core/profile/settings combination.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub automatic_core_result: Option<String>,
    /// Confirmed, automatic-only transport recipes. The user's manual core and
    /// profile transport settings are never rewritten by the auto picker.
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub automatic_core_configs: std::collections::BTreeMap<String, AutomaticCoreConfig>,
    #[serde(default)]
    pub settings: Settings,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub qwdtt_device_id: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AutomaticCoreRecipe {
    Concord,
    Mihomo,
    MihomoMux,
    Sing,
    SingFragment,
    SingMux,
    Hybrid,
    HybridFragment,
    HybridMux,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct AutomaticCoreConfig {
    pub recipe: AutomaticCoreRecipe,
    pub fingerprint: String,
}

impl State {
    /// For a new vault or an explicit reset only; upgrades retain saved choices.
    pub(crate) fn apply_fresh_edition_defaults(&mut self, android: bool, lite: bool) {
        // New installations and explicit resets start in tunnel mode on both
        // platforms. Keep the deserialization fallback for legacy sparse vaults
        // in Settings::default; opening an existing installation is not a reset.
        self.settings.mode = "tun".into();
        if !android {
            self.settings.core = "mihomo".into();
        }
        if lite {
            self.settings.auto_server = true;
            self.server_source = Some("all".into());
            self.automatic_core = true;
        }
    }

    /// Reset only preferences. Vault contents (including profile credentials,
    /// subscription identifiers and installation keys) are intentionally left alone.
    pub(crate) fn reset_client_settings(&mut self, android: bool, lite: bool) {
        self.settings = Settings {
            qwdtt_vk_auth: self.settings.qwdtt_vk_auth,
            qwdtt_vk_teams: self.settings.qwdtt_vk_teams,
            qwdtt_teams_obfs: self.settings.qwdtt_teams_obfs.clone(),
            qwdtt_mode: self.settings.qwdtt_mode.clone(),
            ..Settings::default()
        };
        self.auto_allowed_profiles.clear();
        self.auto_reserve_overrides.clear();
        self.auto_server_result = None;
        self.server_source = None;
        self.automatic_core = false;
        self.automatic_core_result = None;
        self.automatic_core_configs.clear();
        self.apply_fresh_edition_defaults(android, lite);
    }

    pub fn auto_reserve(&self, p: &Profile, key: &str) -> bool {
        self.auto_reserve_overrides.get(key).copied()
            .unwrap_or_else(|| matches!(p.protocol(), "hysteria2" | "qwdtt"))
    }

    pub fn valid_server_source(&self, source: &str) -> bool {
        matches!(source, "all" | "manual")
            || self.subscriptions.iter().any(|s| s.id == source)
            || (source == crate::zapret::SOURCE
                && self
                    .profiles
                    .iter()
                    .any(|p| p.source_id.as_deref() == Some(source)))
    }

    pub fn server_source(&self) -> &str {
        if let Some(source) = self
            .server_source
            .as_deref()
            .filter(|s| self.valid_server_source(s))
        {
            return source;
        }
        if let Some(profile) = self
            .profiles
            .iter()
            .find(|p| Some(p.key()) == self.selected)
        {
            return profile.source_id.as_deref().unwrap_or("manual");
        }
        self.subscriptions
            .first()
            .map_or("manual", |source| source.id.as_str())
    }
}
fn serialize_saved_profiles<S>(
    profiles: &[Profile],
    serializer: S,
) -> std::result::Result<S::Ok, S::Error>
where
    S: serde::Serializer,
{
    serializer.collect_seq(
        profiles
            .iter()
            .filter(|p| p.source_id.as_deref() != Some(crate::zapret::SOURCE)),
    )
}
#[derive(Clone, Serialize, Deserialize, Debug)]
pub struct Rejection {
    pub line: usize,
    pub reason: String,
}
#[derive(Default, Serialize, Deserialize, Debug)]
pub struct ImportReport {
    pub profiles: Vec<Profile>,
    pub rejected: Vec<Rejection>,
    pub duplicates: usize,
}
#[derive(Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Stats {
    pub upload: u64,
    pub download: u64,
    pub duration: u64,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct CoreState {
    pub status: String,
    pub error: Option<String>,
    #[serde(flatten)]
    pub stats: Stats,
}
impl Default for CoreState {
    fn default() -> Self {
        Self {
            status: "disconnected".into(),
            error: None,
            stats: Stats::default(),
        }
    }
}
pub fn timestamp() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}
