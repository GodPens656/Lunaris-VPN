//! Regression at the boundary between asynchronous ordinary-core choice and actual connect.
use super::*;
use std::sync::atomic::AtomicUsize;
use tokio::sync::Notify;

#[derive(Default)]
struct PausedHost {
    probing: Notify,
    release: Notify,
    starts: AtomicUsize,
}

#[async_trait]
impl Host for PausedHost {
    async fn startup_network_available(&self) -> bool {
        false
    }
    async fn encrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        Ok(b.iter().map(|x| x ^ 0x18).collect())
    }
    async fn decrypt(&self, b: &[u8]) -> Result<Vec<u8>> {
        self.encrypt(b).await
    }
    async fn snapshot(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
    async fn disconnect(&self) -> Result<CoreState> {
        Ok(Default::default())
    }
    async fn connect(&self, _: &Profile, _: &Settings) -> Result<CoreState> {
        self.starts.fetch_add(1, Ordering::SeqCst);
        Ok(Default::default())
    }
    async fn probe(&self, _: &Profile, _: &Settings) -> Latency {
        self.probing.notify_one();
        self.release.notified().await;
        Latency::ok(10.)
    }
}

#[tokio::test]
async fn same_key_rename_during_delayed_core_trial_cannot_start_excluded_server() {
    let dir = tempfile::tempdir().unwrap();
    let host = Arc::new(PausedHost::default());
    let e = Engine::new_with_edition(dir.path().into(), host.clone(), Default::default(), true)
        .await
        .unwrap();
    let p = parser::parse_uri("trojan://fake@node.invalid:443#First", Some("sub")).unwrap();
    let (trial, baseline) = {
        let mut i = e.inner.lock().await;
        let mut state = i.repo.state.clone();
        state.profiles = vec![p.clone()];
        state.selected = Some(p.key());
        state.auto_server_result = Some(p.key());
        state.settings.ping_on_start = false;
        let baseline = state.settings.clone();
        i.repo.commit(state).await.unwrap();
        i.active = Some(p.key());
        (p.clone(), baseline)
    };
    let e2 = e.clone();
    let task = tokio::spawn(async move {
        let (_, settings) = e2
            .pick_core(&trial, &baseline, &baseline, None, 0, None)
            .await?;
        e2.connect_prepared(&trial, &settings).await
    });
    tokio::time::timeout(Duration::from_secs(2), host.probing.notified())
        .await
        .unwrap();
    {
        let mut i = e.inner.lock().await;
        let mut state = i.repo.state.clone();
        let mut changed = p;
        changed.name = "🇷🇺 Обновлённое имя".into();
        subscriptions::replace_profiles(&mut state, "sub", vec![changed]);
        i.repo.commit(state).await.unwrap();
    }
    host.release.notify_one();
    assert!(task.await.unwrap().is_err());
    assert_eq!(host.starts.load(Ordering::SeqCst), 0);
    e.shutdown().await.unwrap();
}
