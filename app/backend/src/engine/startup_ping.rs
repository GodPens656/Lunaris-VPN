//! An opt-out, low-priority measurement for the UI process lifetime; never auto-connects.
use super::*;
use std::sync::OnceLock;

const IMPORT_GRACE: Duration = Duration::from_secs(120);

pub(super) struct LaunchPing {
    pending: AtomicBool,
    refreshed: OnceLock<Instant>,
}

impl LaunchPing {
    pub(super) fn new(enabled: bool) -> Self {
        Self { pending: AtomicBool::new(enabled), refreshed: OnceLock::new() }
    }
    pub(super) fn ready(&self) { let _ = self.refreshed.set(Instant::now()); }
    pub(super) fn cancel(&self) { self.pending.store(false, Ordering::SeqCst); }
    fn waiting(&self) -> bool {
        if !self.pending.load(Ordering::SeqCst) { return false; }
        let Some(at) = self.refreshed.get() else { return false; };
        if at.elapsed() >= IMPORT_GRACE { self.cancel(); return false; }
        true
    }
}

impl Engine {
    pub(super) async fn try_launch_ping(self: &Arc<Self>) {
        if !self.launch_ping.waiting() || self.closed.load(Ordering::SeqCst) { return; }
        // A newly installed app may receive a deep link/first import moments after opening.
        // Before it does, never hit the network, start a process, or clear existing results.
        {
            let i = self.inner.lock().await;
            if !i.repo.state.profiles.iter().any(|p| ProxyTiming::Incy.allows(p.protocol())) {
                return;
            }
        }
        // The OS call is outside the command gate. Unknown/offline -> no probes, no red results.
        if !tokio::time::timeout(Duration::from_secs(2), self.host.startup_network_available())
            .await.unwrap_or(false) {
            self.launch_ping.cancel();
            return;
        }
        let Ok(_gate) = self.gate.try_lock() else { return; };
        if !self.launch_ping.waiting() || self.closed.load(Ordering::SeqCst) { return; }
        if self.measurement.lock().await.as_ref().is_some_and(|job| !job.is_finished()) {
            self.launch_ping.cancel();
            return;
        }
        let (profiles, settings, active) = {
            let mut i = self.inner.lock().await;
            if !i.repo.state.settings.ping_on_start || i.auto_selecting
                || matches!(i.core.status.as_str(), "connecting" | "disconnecting") {
                self.launch_ping.cancel();
                return;
            }
            // Never launch system-affecting local strategies or untested transports silently,
            // even if the user's preferred method is TCP/ICMP/raw GET rather than Incy.
            let method = i.repo.state.settings.latency_method.clone();
            let scope = ping_cache::Scope::new(&method, &i.repo.state.settings);
            let now = ping_cache::Now::get();
            let profiles: Vec<_> = i.repo.state.profiles.iter()
                .filter(|p| ProxyTiming::Incy.allows(p.protocol()))
                .filter_map(|p| {
                    let key = p.key();
                    let fresh = i.ping_cache.get(&method, &scope, &i.repo.state.settings, &key, now)
                        .is_some_and(|r| r.error.is_none() && r.milliseconds.is_some());
                    (!fresh).then(|| (key, p.clone()))
                }).collect();
            self.launch_ping.cancel(); // terminal even if all candidates already have fresh results
            if profiles.is_empty() { return; }
            i.begin_ping(&profiles, &method);
            (profiles, i.repo.state.settings.clone(),
             i.active.clone().filter(|_| i.core.status == "connected"))
        };
        let e = self.clone();
        *self.measurement.lock().await = Some(tokio::spawn(async move {
            let scope = ping_cache::Scope::new(&settings.latency_method, &settings);
            let mut profiles = profiles.into_iter();
            loop {
                // In particular, Windows proxy GET normally spawns a core per profile, and
                // Android's batch leases normally probe the entire batch in parallel.
                let chunk: Vec<_> = profiles.by_ref().take(settings.core_memory.launch_probe_width()).collect();
                if chunk.is_empty() { break; }
                let mut results = server_measurements(e.host.as_ref(), chunk, &settings,
                    &settings.latency_method, active.as_deref());
                while let Some((key, result)) = results.next().await {
                    e.inner.lock().await.accept_ping(&key, result, &settings.latency_method, &settings, &scope);
                }
            }
            e.flush_ping_cache().await;
        }));
    }
}
