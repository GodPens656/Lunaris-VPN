//! Shared application backend. No Python interpreter or WebView credentials.
pub mod bootstrap;
#[cfg(all(feature = "compose", any(windows, target_os = "android")))]
mod compose;
pub mod config;
pub mod concord_package;
mod core_versions;
mod dns;
pub mod engine;
#[cfg(windows)]
mod flclash;
pub mod latency;
pub mod models;
pub mod parser;
mod proxy_ping;
mod qwdtt;
pub mod redaction;
pub mod storage;
pub mod subscriptions;
pub mod transport_preferences;
pub mod updates;
#[cfg(windows)]
pub mod windows;
mod zapret;

pub type Result<T> = std::result::Result<T, String>;
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const SING_BOX: &str = "1.14.11";
pub const LIBBOX: &str = "1.14.10";
pub const XRAY: &str = "26.12.22";
pub const MIHOMO: &str = "1.19.36";
