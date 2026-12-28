//! On-demand optional package lifecycle. Opening a vault, polling, auto-selection,
//! probing and normal startup never initiate a download. Only install_concord does.
use crate::{concord_package as package, Result};
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use tokio::{sync::Mutex as AsyncMutex, task::JoinHandle};

pub(super) const MISSING: &str =
    "Concord не установлен или повреждён. Откройте настройки подключения и установите ядро.";
const UNSUPPORTED: &str = "Для этой платформы или версии системы нет совместимого пакета Concord.";

#[derive(Default)]
struct Progress {
    phase: Phase,
    received: u64,
    cancelling: bool,
    error: Option<String>,
}
#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
enum Phase {
    #[default]
    Missing,
    Downloading,
    Installed,
    Failed,
}
struct Job {
    cancel: Arc<AtomicBool>,
    handle: JoinHandle<()>,
}
struct Shared {
    progress: Mutex<Progress>,
    job: AsyncMutex<Option<Job>>,
}
type Reporter<'a> = dyn Fn(u64, u64) + Send + Sync + 'a;
#[async_trait::async_trait]
trait Driver: Send + Sync {
    fn installed(&self, root: &Path, android: bool) -> bool;
    async fn install(
        &self,
        root: &Path,
        android: bool,
        cancel: &AtomicBool,
        report: &Reporter<'_>,
    ) -> Result<()>;
}
struct PinnedRelease;
#[async_trait::async_trait]
impl Driver for PinnedRelease {
    fn installed(&self, root: &Path, android: bool) -> bool {
        package::installed(root, android)
    }
    async fn install(
        &self,
        root: &Path,
        android: bool,
        cancel: &AtomicBool,
        report: &Reporter<'_>,
    ) -> Result<()> {
        package::install(root, android, cancel, report).await
    }
}
pub(super) struct OptionalCore {
    driver: Arc<dyn Driver>,
    root: Option<PathBuf>,
    android: bool,
    shared: Arc<Shared>,
}
type Guard<'a> = std::sync::MutexGuard<'a, Progress>;
impl Shared {
    fn state(&self) -> Guard<'_> {
        self.progress.lock().unwrap_or_else(|e| e.into_inner())
    }
}
impl OptionalCore {
    pub async fn open(root: Option<PathBuf>, android: bool) -> Self {
        Self::open_with(root, android, Arc::new(PinnedRelease)).await
    }
    async fn open_with(root: Option<PathBuf>, android: bool, driver: Arc<dyn Driver>) -> Self {
        let root = root
            .filter(|path| path.is_absolute())
            .filter(|_| package::download_bytes(android) != 0);
        let installed = if let Some(dir) = root.clone() {
            let verify = driver.clone();
            tokio::task::spawn_blocking(move || verify.installed(&dir, android))
                .await
                .unwrap_or(false)
        } else {
            false
        };
        Self {
            driver,
            root,
            android,
            shared: Arc::new(Shared {
                progress: Mutex::new(Progress {
                    phase: if installed {
                        Phase::Installed
                    } else {
                        Phase::Missing
                    },
                    ..Default::default()
                }),
                job: AsyncMutex::new(None),
            }),
        }
    }
    /// Read-only version inventory revalidates the package without mutating download state.
    pub fn directory_for_inventory(&self) -> Option<PathBuf> { self.root.clone() }
    pub fn snapshot(&self) -> Value {
        let p = self.shared.state();
        let kind = match p.phase {
            Phase::Missing => "not_installed",
            Phase::Downloading => "downloading",
            Phase::Installed => "installed",
            Phase::Failed => "error",
        };
        let size = package::download_bytes(self.android);
        json!({"status":kind,"supported":self.root.is_some(),
            "reason":if self.root.is_none(){Some(UNSUPPORTED)}else{None},
            "received":if p.phase == Phase::Installed{size}else{p.received},"total":size,
            "version":package::package_version(self.android),"error":p.error,"cancelling":p.cancelling})
    }
    /// For an automatic connection only consider an explicitly installed release.
    /// No snapshot poll or candidate enumeration initiates a download or rehash.
    pub async fn eligible_for_auto(&self) -> bool {
        let was_installed = self.shared.state().phase == Phase::Installed;
        was_installed && self.check_for_use().await.is_ok()
    }
    pub async fn check_for_use(&self) -> Result<()> {
        let dir = self.root.clone().ok_or(UNSUPPORTED)?;
        if self.shared.state().phase == Phase::Downloading {
            return Err("Дождитесь установки Concord.".into());
        }
        let android = self.android;
        let verify = self.driver.clone();
        let ok = tokio::task::spawn_blocking(move || verify.installed(&dir, android))
            .await
            .unwrap_or(false);
        let mut p = self.shared.state();
        // An install submitted while a verification was in flight owns progress;
        // never change its state. A launch still must verify and bind its own file.
        if p.phase != Phase::Downloading {
            if ok {
                p.phase = Phase::Installed;
                p.error = None;
            } else if p.phase == Phase::Installed {
                p.phase = Phase::Failed;
                p.error = Some(MISSING.into());
                p.received = 0;
            }
        }
        if ok {
            Ok(())
        } else {
            Err(MISSING.into())
        }
    }
    pub async fn start(&self) -> Result<()> {
        let dir = self.root.clone().ok_or(UNSUPPORTED)?;
        let mut job = self.shared.job.lock().await;
        if job.as_ref().is_some_and(|job| !job.handle.is_finished()) {
            return Ok(());
        }
        let previously_installed = self.shared.state().phase == Phase::Installed;
        if previously_installed && self.check_for_use().await.is_ok() {
            return Ok(());
        }
        let cancel = Arc::new(AtomicBool::new(false));
        let flag = cancel.clone();
        let shared = self.shared.clone();
        let android = self.android;
        let total = package::download_bytes(android);
        *shared.state() = Progress {
            phase: Phase::Downloading,
            ..Default::default()
        };
        let driver = self.driver.clone();
        let handle = tokio::spawn(async move {
            let result = driver
                .install(&dir, android, &flag, &|received, _total| {
                    let mut p = shared.state();
                    p.received = received.min(total);
                })
                .await;
            let mut p = shared.state();
            p.cancelling = false;
            match result {
                Ok(()) => {
                    p.phase = Phase::Installed;
                    p.error = None;
                    p.received = total;
                }
                Err(_) if flag.load(Ordering::Acquire) => {
                    *p = Progress::default();
                }
                Err(reason) => {
                    p.phase = Phase::Failed;
                    // Package layer returns fixed user-safe diagnostics; it never
                    // includes downloaded text, signed Location URLs or profile data.
                    p.error = Some(reason);
                }
            }
        });
        *job = Some(Job { cancel, handle });
        Ok(())
    }
    pub async fn cancel(&self) {
        let job = self.shared.job.lock().await;
        let mut p = self.shared.state();
        if let Some(job) = job.as_ref().filter(|_| p.phase == Phase::Downloading) {
            job.cancel.store(true, Ordering::Release);
            p.cancelling = true;
        }
    }
    pub async fn shutdown(&self) {
        self.cancel().await;
        if let Some(mut job) = self.shared.job.lock().await.take() {
            // Installer cooperatively cancels networking and uses private staging.
            // A stalled socket must not stall normal application shutdown.
            if tokio::time::timeout(std::time::Duration::from_secs(3), &mut job.handle)
                .await
                .is_err()
            {
                job.handle.abort();
            }
        }
    }
}
pub(super) async fn root(host: &dyn super::Host, directory: &Path) -> Option<PathBuf> {
    if host.android() {
        host.concord_mobile_directory().await
    } else {
        Some(directory.to_owned())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;
    use std::time::Duration;
    use tokio::sync::Notify;
    #[derive(Default)]
    struct Mock {
        valid: AtomicBool,
        failed: AtomicBool,
        calls: AtomicUsize,
        release: Notify,
    }
    #[async_trait::async_trait]
    impl Driver for Mock {
        fn installed(&self, _: &Path, _: bool) -> bool {
            self.valid.load(Ordering::Acquire)
        }
        async fn install(
            &self,
            _: &Path,
            _: bool,
            cancel: &AtomicBool,
            log: &Reporter<'_>,
        ) -> Result<()> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            log(12, 48);
            self.release.notified().await;
            if cancel.load(Ordering::Acquire) {
                return Err("cancelled".into());
            }
            if self.failed.load(Ordering::Acquire) {
                return Err("Не удалось проверить пакет.".into());
            }
            self.valid.store(true, Ordering::Release);
            Ok(())
        }
    }
    async fn until(mut predicate: impl FnMut() -> bool) {
        tokio::time::timeout(Duration::from_secs(3), async {
            while !predicate() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .unwrap()
    }
    #[tokio::test]
    async fn explicit_install_only_deduplicates_and_preserves_usable_copy() {
        let temp = tempfile::tempdir().unwrap();
        let m = Arc::new(Mock::default());
        let manager = OptionalCore::open_with(Some(temp.path().into()), false, m.clone()).await;
        for _ in 0..3 {
            assert_eq!(manager.snapshot()["status"], "not_installed");
            assert!(manager.check_for_use().await.is_err());
        }
        assert_eq!(m.calls.load(Ordering::SeqCst), 0);
        manager.start().await.unwrap();
        until(|| manager.snapshot()["received"] == 12).await;
        manager.start().await.unwrap();
        assert_eq!(m.calls.load(Ordering::SeqCst), 1);
        assert!(manager.check_for_use().await.is_err());
        m.release.notify_one();
        until(|| manager.snapshot()["status"] == "installed").await;
        manager.check_for_use().await.unwrap();
        manager.start().await.unwrap();
        assert_eq!(m.calls.load(Ordering::SeqCst), 1);
        let reopened = OptionalCore::open_with(Some(temp.path().into()), false, m.clone()).await;
        assert_eq!(reopened.snapshot()["status"], "installed");
        m.valid.store(false, Ordering::Release);
        assert!(reopened.check_for_use().await.is_err());
        assert_eq!(reopened.snapshot()["status"], "error");
        assert_eq!(m.calls.load(Ordering::SeqCst), 1);
    }
    #[tokio::test]
    async fn cancel_error_and_explicit_retry_never_report_installed_early() {
        let temp = tempfile::tempdir().unwrap();
        let m = Arc::new(Mock::default());
        let v = OptionalCore::open_with(Some(temp.path().into()), false, m.clone()).await;
        v.start().await.unwrap();
        until(|| v.snapshot()["received"] == 12).await;
        v.cancel().await;
        assert_eq!(v.snapshot()["cancelling"], true);
        v.start().await.unwrap();
        assert_eq!(m.calls.load(Ordering::SeqCst), 1);
        m.release.notify_one();
        until(|| v.snapshot()["status"] == "not_installed").await;
        assert_eq!(v.snapshot()["received"], 0);
        m.failed.store(true, Ordering::Release);
        v.start().await.unwrap();
        m.release.notify_one();
        until(|| v.snapshot()["status"] == "error").await;
        assert_eq!(v.snapshot()["error"], "Не удалось проверить пакет.");
        m.failed.store(false, Ordering::Release);
        v.start().await.unwrap();
        m.release.notify_one();
        until(|| v.snapshot()["status"] == "installed").await;
        assert_eq!(m.calls.load(Ordering::SeqCst), 3);
        v.shutdown().await;
    }
    #[tokio::test]
    async fn unsupported_platform_explains_why_and_never_starts_download() {
        let m = Arc::new(Mock::default());
        let v = OptionalCore::open_with(None, true, m.clone()).await;
        assert_eq!(v.snapshot()["supported"], false);
        assert!(v.start().await.is_err());
        assert!(v.check_for_use().await.is_err());
        assert_eq!(m.calls.load(Ordering::SeqCst), 0);
    }
}
