//! Explicit, asynchronous, read-only inventory. Neither polling a snapshot nor
//! constructing an Engine contacts GitHub. Results live in memory only.
mod installed;
mod releases;

use crate::engine::Host;
use releases::{Answers, Repo};
use serde_json::{json, Value};
use std::{
    cmp::Ordering,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum Platform {
    Windows,
    AndroidArm64,
    AndroidX64,
}
impl Platform {
    fn runtime(android: bool) -> Self {
        if !android {
            Self::Windows
        } else if cfg!(target_arch = "x86_64") {
            Self::AndroidX64
        } else {
            Self::AndroidArm64
        }
    }
}
#[derive(Clone, Copy)]
enum RowId {
    Sing,
    Box,
    Xray,
    Mihomo,
    Adapter,
    Concord,
}
#[derive(Clone, Copy)]
enum Local {
    Verified(&'static str),
    Missing(&'static str),
    Unknown(&'static str),
}
struct Item {
    id: RowId,
    local: Local,
}
#[derive(Clone)]
pub(crate) struct CoreVersions(Arc<Mutex<Value>>);
impl Default for CoreVersions {
    fn default() -> Self {
        Self(Arc::new(Mutex::new(
            json!({"status":"idle","results":[],"error":null}),
        )))
    }
}
impl CoreVersions {
    fn lock(&self) -> std::sync::MutexGuard<'_, Value> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }
    pub fn snapshot(&self) -> Value {
        self.lock().clone()
    }
    fn begin(&self) -> bool {
        let mut s = self.lock();
        if s["status"] == "checking" {
            return false;
        }
        *s = json!({"status":"checking","results":[],"error":null});
        true
    }
    pub fn start(&self, host: Arc<dyn Host>, optional: Option<PathBuf>, phase: String) {
        if !self.begin() {
            return;
        }
        let state = self.clone();
        tokio::spawn(async move {
            let job = tokio::spawn(async move {
                let platform = Platform::runtime(host.android());
                let local = async {
                    let root = host.bundled_core_directory().await;
                    tokio::task::spawn_blocking(move || {
                        installed::inventory(platform, root.as_deref(), optional.as_deref(), &phase)
                    })
                    .await
                };
                let remote =
                    async { releases::check(platform, host.core_version_proxy().await).await };
                let (items, answers) = tokio::join!(local, remote);
                let rows = items
                    .ok()?
                    .into_iter()
                    .map(|i| row(platform, i, &answers))
                    .collect::<Vec<_>>();
                Some(json!({"status":"done","results":rows,"error":null}))
            });
            let mut job = job;
            let result = tokio::time::timeout(Duration::from_secs(28), &mut job).await;
            let value = match result {
                Ok(Ok(Some(v))) => v,
                _ => {
                    job.abort();
                    json!({"status":"error","results":[],"error":"Не удалось завершить проверку. Попробуйте ещё раз."})
                }
            };
            *state.lock() = value;
        });
    }
}
fn row(p: Platform, item: Item, a: &Answers) -> Value {
    let win = p == Platform::Windows;
    let (key, name, repo) = match item.id {
        RowId::Sing => ("sing_box", "sing-box", Repo::Sing),
        RowId::Box => ("libbox", "sing-box (Android libbox)", Repo::Libbox),
        RowId::Xray => ("xray", "Xray-core", Repo::Xray),
        RowId::Mihomo => (
            "mihomo",
            if win {
                "Mihomo"
            } else {
                "Mihomo (адаптер FlClash)"
            },
            Repo::Mihomo,
        ),
        RowId::Adapter => ("flclash_adapter", "Mihomo в адаптере FlClash", Repo::Mihomo),
        RowId::Concord => (
            "concord",
            if win {
                "Concord"
            } else {
                "Concord (пакет FlClash)"
            },
            if win { Repo::Concord } else { Repo::FlClash },
        ),
    };
    let optional = matches!(item.id, RowId::Concord);
    let known = if let Local::Verified(v) = item.local {
        Some(v)
    } else {
        None
    };
    let source = if optional {
        if known.is_some() {
            "Скачанный пакет"
        } else {
            "Дополнительный пакет"
        }
    } else if win {
        "Файлы установки"
    } else {
        "Встроено в APK"
    };
    let mut notes: Vec<String> = Vec::new();
    if let Local::Missing(h) | Local::Unknown(h) = item.local {
        notes.push(h.into())
    }
    if matches!(item.id, RowId::Adapter) || (matches!(item.id, RowId::Mihomo) && !win) {
        notes.push(match known{Some("1.19.36")=>"Адаптер FlClash 0.9.5. Сравнивается версия ядра Mihomo, а не приложения FlClash.",
            Some("1.19.34")=>"Адаптер FlClash 0.9.4. Сравнивается версия ядра Mihomo, а не приложения FlClash.",
            _=>"Сравнивается ядро Mihomo, а не номер версии приложения FlClash."}.into());
    }
    if optional && !win {
        notes.push("Сравнивается версия Android-пакета FlClash с библиотекой Concord, а не номер Windows-ядра.".into())
    }
    if matches!(item.id, RowId::Box) {
        notes.push("Сравнивается Android-библиотека издателя singbox-android/libbox.".into());
        notes.push(match a.get(&Repo::Sing) {
            Some(Ok(v)) => format!("Исходный sing-box: {v}."),
            Some(Err(e)) => format!("Исходный sing-box: {e}"),
            None => "Нет данных об исходном sing-box.".into(),
        });
    }
    let retrieved = a
        .get(&repo)
        .cloned()
        .unwrap_or(Err("Нет данных GitHub для этого ядра."));
    let latest = retrieved.as_ref().ok().map(String::as_str);
    let error = retrieved.as_ref().err().copied();
    let local_tag = if optional && !win {
        known
            .and_then(|s| s.strip_prefix("FlClash "))
            .and_then(|s| s.split_once(" ("))
            .map(|x| x.0)
    } else {
        known
    };
    let status = match item.local {
        Local::Missing(_) => "not_installed",
        Local::Unknown(_) => "unknown",
        Local::Verified(_) => match latest {
            None => "error",
            Some(v) => match local_tag.and_then(|s| releases::compare(s, v, repo)) {
                Some(Ordering::Equal) => "current",
                Some(Ordering::Less) => "outdated",
                Some(Ordering::Greater) => "different",
                None => "unknown",
            },
        },
    };
    let shown = latest.map(|s| {
        if optional && !win {
            format!("FlClash {s}")
        } else {
            s.to_owned()
        }
    });
    json!({"key":key,"name":name,"current":known,"latest":shown,"status":status,"source":source,
            "detail":notes.join(" "),"error":error})
}
#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn manual_worker_returns_results_without_running_cores_or_network() {
        use crate::{
            models::{CoreState, Profile, Settings},
            Result,
        };
        use std::sync::atomic::{AtomicUsize, Ordering as O};
        struct Offline {
            dir: PathBuf,
            requests: AtomicUsize,
        }
        #[async_trait::async_trait]
        impl Host for Offline {
            async fn bundled_core_directory(&self) -> Option<PathBuf> {
                Some(self.dir.clone())
            }
            async fn core_version_proxy(&self) -> std::result::Result<Option<u16>, ()> {
                self.requests.fetch_add(1, O::SeqCst);
                Err(())
            }
            async fn encrypt(&self, _: &[u8]) -> Result<Vec<u8>> {
                unreachable!()
            }
            async fn decrypt(&self, _: &[u8]) -> Result<Vec<u8>> {
                unreachable!()
            }
            async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
                unreachable!()
            }
            async fn disconnect(&self) -> Result<CoreState> {
                unreachable!()
            }
            async fn snapshot(&self) -> Result<CoreState> {
                unreachable!()
            }
        }
        let tmp = tempfile::tempdir().unwrap();
        let host = Arc::new(Offline {
            dir: tmp.path().into(),
            requests: AtomicUsize::new(0),
        });
        let worker = CoreVersions::default();
        assert_eq!(host.requests.load(O::SeqCst), 0);
        worker.start(host.clone(), None, "not_installed".into());
        worker.start(host.clone(), None, "not_installed".into());
        tokio::time::timeout(Duration::from_secs(2), async {
            while worker.snapshot()["status"] == "checking" {
                tokio::task::yield_now().await
            }
        })
        .await
        .unwrap();
        let s = worker.snapshot();
        assert_eq!(host.requests.load(O::SeqCst), 1);
        assert_eq!(s["status"], "done");
        let rows = s["results"].as_array().unwrap();
        assert_eq!(rows.len(), 5);
        assert!(rows
            .iter()
            .all(|r| r["current"].is_null() && r["latest"].is_null() && r["error"].is_string()));
    }
    #[test]
    fn manual_only_and_duplicate_check_is_suppressed() {
        let v = CoreVersions::default();
        assert_eq!(v.snapshot()["status"], "idle");
        assert!(v.begin());
        assert!(!v.begin());
        assert_eq!(v.snapshot()["status"], "checking");
    }
    #[test]
    fn missing_never_appears_installed_and_network_error_keeps_local() {
        let mut ans = Answers::new();
        ans.insert(Repo::Concord, Ok("0.1.1+3".into()));
        let r = row(
            Platform::Windows,
            Item {
                id: RowId::Concord,
                local: Local::Missing("Нет."),
            },
            &ans,
        );
        assert_eq!(r["status"], "not_installed");
        assert!(r["current"].is_null());
        assert_eq!(r["latest"], "0.1.1+3");
        let r = row(
            Platform::Windows,
            Item {
                id: RowId::Xray,
                local: Local::Verified("26.12.22"),
            },
            &ans,
        );
        assert_eq!(r["status"], "error");
        assert_eq!(r["current"], "26.12.22");
        assert!(r["latest"].is_null());
        assert!(r["error"].is_string());
    }
    #[test]
    fn mobile_compares_its_package_not_desktop_semver_or_unrelated_upstream() {
        let mut a = Answers::new();
        a.insert(Repo::FlClash, Ok("0.9.7".into()));
        a.insert(Repo::Libbox, Ok("1.14.10".into()));
        a.insert(Repo::Sing, Ok("1.14.11".into()));
        let r = row(
            Platform::AndroidArm64,
            Item {
                id: RowId::Concord,
                local: Local::Verified("FlClash 0.9.7 (75f4014)"),
            },
            &a,
        );
        assert_eq!(r["status"], "current");
        assert_eq!(r["latest"], "FlClash 0.9.7");
        let r = row(
            Platform::AndroidArm64,
            Item {
                id: RowId::Box,
                local: Local::Verified("1.14.10"),
            },
            &a,
        );
        assert_eq!(r["status"], "current");
        assert_eq!(r["latest"], "1.14.10");
        assert!(r["detail"].as_str().unwrap().contains("1.14.11"));
        let r = row(
            Platform::AndroidArm64,
            Item {
                id: RowId::Mihomo,
                local: Local::Unknown("Файл не распознан."),
            },
            &a,
        );
        assert!(r["current"].is_null());
        assert_eq!(r["status"], "unknown");
    }
}
