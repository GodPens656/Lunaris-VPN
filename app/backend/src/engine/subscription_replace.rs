//! Two explicit steps. Testing a new provider must never publish an unconfirmed
//! address or replace a working set of servers. At most one bounded preview is held.
use super::*;
use url::Url;

const EXPIRED: &str = "Проверка устарела. Проверьте ссылку ещё раз.";
const INVALID: &str = "Нужна ссылка на обычную подписку HTTP или HTTPS.";
const MISSING: &str = "Подписка уже удалена.";
const DUPLICATE: &str = "Эту ссылку уже использует другая подписка.";
const SAME: &str = "Это уже текущая ссылка подписки.";
const NO_SERVERS: &str = "По новой ссылке нет поддерживаемых серверов.";
const DOWNLOAD: &str = "Не удалось загрузить список. Проверьте ссылку и интернет.";
const DEVICE: &str = "Провайдер отклонил это устройство. Проверьте доступ к подписке.";
const ACTIVE: &str = "Замена затрагивает текущее подключение. Отключите VPN и попробуйте ещё раз.";
const SWITCHING: &str = "Дождитесь окончания подключения или отключения VPN.";
const SAVE: &str = "Не удалось сохранить новую ссылку. Старая подписка не изменена.";

pub(super) struct Preview {
    ticket: String,
    id: String,
    old_url: String,
    last_success: Option<f64>,
    before: Vec<String>,
    url: String,
    original_link: Option<String>,
    report: ImportReport,
    userinfo: Value,
    title: Option<String>,
    description: Option<String>,
    ready_at: Instant,
}

fn address(raw: &str) -> Result<(Url, String, Option<String>)> {
    let candidate = raw.trim();
    let (url, original) = if candidate
        .get(..8)
        .is_some_and(|s| s.eq_ignore_ascii_case("lunaris:"))
    {
        (
            subscriptions::subscription_url(candidate).map_err(|_| INVALID.to_owned())?,
            Some(candidate.to_owned()),
        )
    } else {
        (candidate.to_owned(), None)
    };
    let parsed = subscriptions::validate_url(&url).map_err(|_| INVALID.to_owned())?;
    Ok((parsed, url, original))
}

fn source<'a>(s: &'a State, id: &str, address: &Url) -> Result<&'a Subscription> {
    let old = s
        .subscriptions
        .iter()
        .find(|sub| sub.id == id)
        .ok_or(MISSING)?;
    if old.kind != SubscriptionKind::Http {
        return Err(INVALID.into());
    }
    for sub in &s.subscriptions {
        if sub.kind == SubscriptionKind::Http && Url::parse(&sub.url).ok().as_ref() == Some(address)
        {
            return Err(if sub.id == id { SAME } else { DUPLICATE }.into());
        }
    }
    Ok(old)
}

fn keys(s: &State, id: &str) -> Vec<String> {
    s.profiles
        .iter()
        .filter(|p| p.source_id.as_deref() == Some(id))
        .map(Profile::key)
        .collect()
}

impl Engine {
    pub(super) async fn replace_url_command(
        self: &Arc<Self>,
        method: &str,
        args: &Value,
    ) -> Result<Value> {
        let id = args["id"].as_str().ok_or(MISSING)?;
        match method {
            "preview_subscription_url" => {
                let (address, url, original_link) = address(args["url"].as_str().ok_or(INVALID)?)?;
                // Same policy and same lock order as an ordinary refresh. Relinquish
                // the state lock during network I/O; manual connection commands still work.
                let _serial = self.subscription_gate.lock().await;
                let (old_url, last_success, before, mut hwid) = {
                    let mut i = self.inner.lock().await;
                    let old = source(&i.repo.state, id, &address)?;
                    let basis = (old.url.clone(), old.last_success, keys(&i.repo.state, id));
                    let hwid = i
                        .repo
                        .subscription_hwid(&url)
                        .await
                        .map_err(|_| SAVE.to_owned())?;
                    (basis.0, basis.1, basis.2, hwid)
                };
                let model = if hwid.is_some() {
                    let fallback = if self.host.android() {
                        "Android"
                    } else {
                        "Windows PC"
                    };
                    let value = tokio::time::timeout(
                        Duration::from_secs(2),
                        self.host.subscription_device_model(),
                    )
                    .await
                    .unwrap_or_else(|_| fallback.into());
                    if !self.inner.lock().await.repo.state.settings.send_hwid {
                        hwid = None;
                    }
                    hwid.as_ref().map(|_| value)
                } else {
                    None
                };
                let result =
                    subscriptions::fetch_with_hwid(&url, hwid.as_deref(), model.as_deref())
                        .await
                        .map_err(|e| {
                            if e.contains("устройств")
                                || e.contains("HWID")
                                || e.contains("Устройство")
                            {
                                DEVICE.to_owned()
                            } else {
                                DOWNLOAD.to_owned()
                            }
                        })?;
                let subscriptions::FetchedSubscription {
                    body,
                    userinfo,
                    title,
                    description,
                } = result;
                let source_id = id.to_owned();
                let report = tokio::task::spawn_blocking(move || {
                    parser::parse_subscription(&body, Some(&source_id))
                })
                .await
                .map_err(|_| NO_SERVERS.to_owned())?
                .map_err(|_| NO_SERVERS.to_owned())?;
                if report.profiles.is_empty() {
                    return Err(NO_SERVERS.into());
                }
                let retained = {
                    let i = self.inner.lock().await;
                    let current = source(&i.repo.state, id, &address)?;
                    if self.closed.load(Ordering::SeqCst)
                        || current.url != old_url
                        || current.last_success != last_success
                        || keys(&i.repo.state, id) != before
                    {
                        return Err(EXPIRED.into());
                    }
                    subscriptions::retained_by_candidate(&i.repo.state, id, &report.profiles)
                };
                let ticket = uuid::Uuid::new_v4().to_string();
                let response = json!({"ticket":ticket,"before":before.len(),"after":report.profiles.len(),
                    "retained":retained,"removed":before.len()-retained,"added":report.profiles.len()-retained,
                    "rejected":report.rejected.len(),"duplicates":report.duplicates});
                *self.replacement_preview.lock().await = Some(Preview {
                    ticket,
                    id: id.into(),
                    old_url,
                    last_success,
                    before,
                    url,
                    original_link,
                    report,
                    userinfo,
                    title,
                    description,
                    ready_at: Instant::now(),
                });
                let weak = Arc::downgrade(self);
                let nonce = response["ticket"].as_str().unwrap_or_default().to_owned();
                tokio::spawn(async move {
                    tokio::time::sleep(Duration::from_secs(300)).await;
                    if let Some(engine) = weak.upgrade() {
                        let mut saved = engine.replacement_preview.lock().await;
                        if saved.as_ref().is_some_and(|p| p.ticket == nonce) {
                            *saved = None;
                        }
                    }
                });
                Ok(response)
            }
            "apply_subscription_url" | "discard_subscription_url" => {
                let ticket = args["ticket"].as_str().ok_or(EXPIRED)?;
                // Otherwise an ordinary refresh that is still downloading the old URL could
                // overwrite the just-confirmed profiles after the new address was committed.
                let _serial = if method == "apply_subscription_url" {
                    Some(self.subscription_gate.lock().await)
                } else {
                    None
                };
                let _gate = self.gate.lock().await;
                if self.closed.load(Ordering::SeqCst) {
                    return Err(EXPIRED.into());
                }
                let mut slot = self.replacement_preview.lock().await;
                if slot
                    .as_ref()
                    .is_none_or(|p| p.ticket != ticket || p.id != id)
                {
                    return if method == "discard_subscription_url" {
                        Ok(Value::Null)
                    } else {
                        Err(EXPIRED.into())
                    };
                }
                let p = slot.take().ok_or(EXPIRED)?;
                drop(slot);
                if method == "discard_subscription_url" {
                    return Ok(Value::Null);
                }
                if p.ready_at.elapsed() >= Duration::from_secs(300) {
                    return Err(EXPIRED.into());
                }
                let mut i = self.inner.lock().await;
                let parsed = subscriptions::validate_url(&p.url).map_err(|_| INVALID.to_owned())?;
                let old = source(&i.repo.state, id, &parsed)?;
                if old.url != p.old_url
                    || old.last_success != p.last_success
                    || keys(&i.repo.state, id) != p.before
                {
                    return Err(EXPIRED.into());
                }
                if i.auto_selecting
                    || i.core_selecting
                    || matches!(i.core.status.as_str(), "connecting" | "disconnecting")
                {
                    return Err(SWITCHING.into());
                }
                // Never restart, stop or silently rename the live connection to a different
                // credential. Other subscriptions and exact live matches can be edited in place.
                if i.core.status == "connected"
                    && i.active.as_ref().is_none_or(|active| {
                        p.before.contains(active)
                            && !p.report.profiles.iter().any(|next| &next.key() == active)
                    })
                {
                    return Err(ACTIVE.into());
                }
                let mut state = i.repo.state.clone();
                let report = p.report;
                let count = report.profiles.len();
                subscriptions::replace_verified_profiles(&mut state, id, report.profiles);
                let sub = state
                    .subscriptions
                    .iter_mut()
                    .find(|s| s.id == id)
                    .ok_or(MISSING)?;
                if sub.auto_name {
                    if let Some(title) = p.title {
                        sub.name = title;
                    }
                }
                sub.url = p.url;
                sub.original_link = p.original_link;
                sub.last_success = Some(timestamp());
                sub.error = None;
                sub.userinfo = p.userinfo;
                sub.description = p.description;
                sub.rejected = report.rejected;
                sub.duplicates = report.duplicates;
                i.repo.commit(state).await.map_err(|_| SAVE.to_owned())?;
                i.prune_ping_profiles();
                drop(i);
                Ok(json!({"saved":true,"count":count,"snapshot":self.snapshot().await}))
            }
            _ => Err(EXPIRED.into()),
        }
    }
}
