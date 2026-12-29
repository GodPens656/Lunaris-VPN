use super::*;
use crate::{latency, models::CoreState, Result};
use async_trait::async_trait;
use serde_json::json;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Mutex,
};
use std::time::Duration;
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    net::TcpListener,
};

#[test]
fn persisted_default_repairs_only_missing_or_invalid_methods() {
    fn loaded(mut state: serde_json::Value) -> Settings {
        normalize_saved_method(&mut state);
        serde_json::from_value(state["settings"].clone()).unwrap()
    }
    assert_eq!(Settings::default().latency_method, "proxy");
    assert_eq!(loaded(json!({"settings":{}})).latency_method, "proxy");
    for method in ["proxy", "tcp", "icmp", "incy"] {
        assert_eq!(
            loaded(json!({"settings":{"latency_method":method}})).latency_method,
            method
        );
    }
    for value in [
        json!("obsolete"),
        json!(""),
        json!(null),
        json!(false),
        json!([]),
    ] {
        let mut state = json!({"settings":{"latency_method":value, "mixed_port":6789}, "other":17});
        normalize_saved_method(&mut state);
        assert_eq!(
            state,
            json!({"settings":{"latency_method":"proxy", "mixed_port":6789},"other":17})
        );
    }
}

#[test]
fn estimates_only_valid_successful_gets() {
    assert!(
        valid_method("incy")
            && valid_method("proxy")
            && valid_method("icmp")
            && valid_method("tcp")
    );
    assert!(!valid_method("unknown"));
    let estimate = ProxyTiming::Incy.result(Latency::ok(330.0));
    assert_eq!(estimate.milliseconds, Some(100.0));
    assert_eq!(estimate.label, "≈ 100.0 мс");
    assert_eq!(
        ProxyTiming::Incy.result(Latency::ok(0.1)).milliseconds,
        Some(1.0)
    );
    assert_eq!(
        ProxyTiming::Incy.result(Latency::ok(0.0)).milliseconds,
        Some(0.0)
    );
    assert_eq!(
        ProxyTiming::Raw.result(Latency::ok(330.0)).label,
        "330.0 мс"
    );
    for invalid in [-1.0, f64::NAN, f64::INFINITY] {
        assert!(ProxyTiming::Incy
            .result(Latency::ok(invalid))
            .milliseconds
            .is_none());
    }
    let fail = ProxyTiming::Incy.result(Latency::error("Тайм-аут"));
    assert_eq!(fail.label, "Тайм-аут");
    assert_eq!(fail.error.as_deref(), Some("Тайм-аут"));
    assert!(fail.milliseconds.is_none());
}

#[derive(Default)]
struct Fixture {
    active: Mutex<Vec<(bool, String)>>,
    others: Mutex<Vec<String>>,
    block: bool,
    dropped: AtomicBool,
}
struct DropFlag<'a>(&'a AtomicBool);
impl Drop for DropFlag<'_> {
    fn drop(&mut self) {
        self.0.store(true, Ordering::SeqCst);
    }
}
#[async_trait]
impl Host for Fixture {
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
    async fn probe_active(&self, s: &Settings, strict: bool) -> Latency {
        self.active
            .lock()
            .unwrap()
            .push((strict, s.probe_url.clone()));
        Latency::ok(330.0)
    }
    async fn probe(&self, p: &Profile, _: &Settings) -> Latency {
        self.others.lock().unwrap().push(p.name.clone());
        let _dropped = DropFlag(&self.dropped);
        if self.block {
            std::future::pending::<()>().await;
        }
        if p.name == "error" {
            return Latency::error("HTTP 503");
        }
        Latency::ok(660.0)
    }
}
fn profile(name: &str, protocol: &str) -> (String, Profile) {
    (
        name.to_owned(),
        Profile {
            name: name.to_owned(),
            outbound: json!({"type":protocol}),
            source_id: None,
            options: json!({}),
        },
    )
}

#[tokio::test]
async fn uses_selected_proxy_and_refuses_unsupported_profiles_before_host_dispatch() {
    let host = Fixture::default();
    let s = Settings {
        probe_url: "http://127.0.0.1/example".into(),
        ..Settings::default()
    };
    let choices = vec![
        profile("on", "vless"),
        profile("off", "trojan"),
        profile("error", "hysteria2"),
        profile("other", "unknown"),
    ];
    let all: std::collections::BTreeMap<_, _> =
        measurements(ProxyTiming::Incy, &host, choices, &s, Some("on"))
            .collect()
            .await;
    assert_eq!(
        host.active.lock().unwrap().as_slice(),
        &[(true, s.probe_url.clone())]
    );
    assert_eq!(all["on"].milliseconds, Some(100.0));
    assert_eq!(all["off"].milliseconds, Some(200.0));
    assert_eq!(all["error"].error.as_deref(), Some("HTTP 503"));
    assert!(all["other"].milliseconds.is_none());
    let mut dispatched = host.others.lock().unwrap().clone();
    dispatched.sort();
    assert_eq!(dispatched, ["error", "off"]);
    let denied: Vec<_> = measurements(
        ProxyTiming::Incy,
        &host,
        vec![profile("on", "future-type")],
        &s,
        Some("on"),
    )
    .collect()
    .await;
    assert!(denied[0].1.error.is_some());
    assert_eq!(host.active.lock().unwrap().len(), 1);
    let raw: Vec<_> = measurements(
        ProxyTiming::Raw,
        &host,
        vec![profile("on", "vless")],
        &s,
        Some("on"),
    )
    .collect()
    .await;
    assert_eq!(raw[0].1.milliseconds, Some(330.0));
    assert!(!host.active.lock().unwrap()[1].0);
}

#[tokio::test]
async fn cancellation_drops_pending_proxy_work() {
    let host = Fixture {
        block: true,
        ..Default::default()
    };
    let s = Settings::default();
    let mut result = measurements(
        ProxyTiming::Incy,
        &host,
        vec![profile("pending", "trojan")],
        &s,
        None,
    );
    assert!(
        tokio::time::timeout(Duration::from_millis(50), result.next())
            .await
            .is_err()
    );
    assert_eq!(host.others.lock().unwrap().as_slice(), &["pending"]);
    drop(result);
    assert!(host.dropped.load(Ordering::SeqCst));
}

#[tokio::test]
async fn get_reaches_only_the_explicit_loopback_proxy_and_keeps_http_errors() {
    let destination = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://{}/probe?fixture=1",
        destination.local_addr().unwrap()
    );
    for (status, expect_success) in [("204 No Content", true), ("503 Unavailable", false)] {
        let proxy = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let proxy_url = format!("http://{}", proxy.local_addr().unwrap());
        let expected = url.clone();
        let server = tokio::spawn(async move {
            let (socket, _) = proxy.accept().await.unwrap();
            let mut reader = BufReader::new(socket);
            let mut line = String::new();
            reader.read_line(&mut line).await.unwrap();
            assert_eq!(line.trim_end(), format!("GET {expected} HTTP/1.1"));
            loop {
                line.clear();
                if reader.read_line(&mut line).await.unwrap() == 0 || line == "\r\n" {
                    break;
                }
            }
            reader
                .get_mut()
                .write_all(
                    format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .as_bytes(),
                )
                .await
                .unwrap();
        });
        let value = ProxyTiming::Incy.result(latency::proxy_get(&url, &proxy_url, None, std::time::Duration::from_secs(5)).await);
        tokio::time::timeout(Duration::from_secs(2), server)
            .await
            .unwrap()
            .unwrap();
        if expect_success {
            assert!(value.milliseconds.unwrap() >= 1.0);
        } else {
            assert_eq!(value.error.as_deref(), Some("HTTP 503"));
            assert!(value.milliseconds.is_none());
        }
    }
    assert!(
        tokio::time::timeout(Duration::from_millis(40), destination.accept())
            .await
            .is_err()
    );
}

#[tokio::test]
async fn a_proxy_timeout_never_becomes_a_fast_ping_or_a_direct_retry() {
    let target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/timeout", target.local_addr().unwrap());
    let proxy = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let proxy_url = format!("http://{}", proxy.local_addr().unwrap());
    let hang = tokio::spawn(async move {
        let (socket, _) = proxy.accept().await.unwrap();
        // Keep the connection open with no response headers until the client times out.
        let _hold = socket;
        std::future::pending::<()>().await;
    });
    let measured = tokio::time::timeout(
        Duration::from_secs(3),
        latency::proxy_get(&url, &proxy_url, None, Duration::from_secs(1)),
    )
    .await
    .expect("the configured GET timeout must fire");
    hang.abort();
    let error = measured
        .error
        .clone()
        .expect("a timeout is not a successful GET");
    let estimate = ProxyTiming::Incy.result(measured);
    assert_eq!(estimate.error.as_deref(), Some(error.as_str()));
    assert!(estimate.milliseconds.is_none());
    assert!(
        tokio::time::timeout(Duration::from_millis(40), target.accept())
            .await
            .is_err()
    );
}
