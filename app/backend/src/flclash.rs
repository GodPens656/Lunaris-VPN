//! Desktop transport for the FlClash v0.9.4 core.

use crate::{engine::Log, Result};
use futures_util::future::BoxFuture;
use serde_json::{json, Value};
use std::{os::windows::io::AsRawHandle, path::Path, time::Duration};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::windows::named_pipe::NamedPipeServer,
    time::timeout,
};
use windows_sys::Win32::System::Pipes::GetNamedPipeClientProcessId;

const MAX_FRAME: u32 = 64 * 1024 * 1024;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(15);

type Counters = (u64, u64);

// Keep a slow request intact between polls. Cancelling read_exact halfway through
// a frame would make the next poll interpret its payload as a new frame length.
pub(crate) enum Monitor {
    Ready(Core),
    Reading(BoxFuture<'static, (Core, Result<Counters>)>),
    Closed,
}

impl Monitor {
    pub(crate) async fn poll(&mut self) -> Result<Option<Counters>> {
        *self = match std::mem::replace(self, Self::Closed) {
            Self::Ready(mut core) => Self::Reading(Box::pin(async move {
                let result = core.traffic().await;
                (core, result)
            })),
            state => state,
        };
        let Self::Reading(request) = self else {
            return Err("Канал FlClashCore закрыт.".into());
        };
        // The request itself retains its original 15 s deadline.
        let Ok((core, result)) = timeout(Duration::from_millis(250), request).await else {
            return Ok(None);
        };
        *self = if result.is_ok() {
            Self::Ready(core)
        } else {
            Self::Closed
        };
        result.map(Some)
    }

    pub(crate) async fn stop(self) {
        // Closing the pipe also stops the child. Never reuse a partial frame.
        if let Self::Ready(mut core) = self {
            core.stop().await;
        }
    }
}

pub(crate) struct Core {
    pipe: NamedPipeServer,
    log: Log,
}

impl Core {
    pub(crate) async fn accept(pipe: NamedPipeServer, pid: u32, log: Log) -> Result<Self> {
        timeout(Duration::from_secs(10), pipe.connect())
            .await
            .map_err(|_| "FlClashCore не подключился к именованному каналу.")?
            .map_err(|_| "Не удалось принять соединение FlClashCore.")?;
        let mut peer = 0;
        let identity = unsafe { GetNamedPipeClientProcessId(pipe.as_raw_handle(), &mut peer) };
        if identity == 0 || peer != pid {
            return Err("К именованному каналу подключился неизвестный процесс.".into());
        }
        Ok(Self { pipe, log })
    }

    pub(crate) async fn start(&mut self, home: &Path, test_url: &str) -> Result<()> {
        self.request("core.init", json!({"home-dir": home, "version": 0}))
            .await?;
        self.request(
            "config.setup",
            json!({"selected-map": {}, "options": {"test-url": test_url}}),
        )
        .await?;
        self.request("listener.start", Value::Null).await?;
        Ok(())
    }

    pub(crate) async fn stop(&mut self) {
        let _ = timeout(
            Duration::from_secs(2),
            self.request("listener.stop", Value::Null),
        )
        .await;
    }

    pub(crate) async fn check(&mut self, url: &str) -> Result<()> {
        let result = self
            .request(
                "proxy.testDelay",
                json!({"proxy-name": "proxy", "test-url": url, "timeout": 10000}),
            )
            .await?;
        if result["value"].as_u64().is_none_or(|delay| delay == 0) {
            return Err("Сервер не прошёл проверку HTTPS через ядро.".into());
        }
        Ok(())
    }

    pub(crate) async fn traffic(&mut self) -> Result<(u64, u64)> {
        #[derive(serde::Deserialize)]
        struct Traffic {
            up: u64,
            down: u64,
        }
        let traffic: Traffic = serde_json::from_value(
            self.request("traffic.total", json!({"only-proxy": false}))
                .await?,
        )
        .map_err(|_| "Некорректная статистика FlClashCore.")?;
        Ok((traffic.up, traffic.down))
    }

    async fn request(&mut self, method: &str, arguments: Value) -> Result<Value> {
        let id = uuid::Uuid::new_v4().to_string();
        let frame = json!({"id": id, "method": method, "arguments": arguments}).to_string();
        let response = timeout(REQUEST_TIMEOUT, async {
            self.pipe.write_u32_le(frame.len() as u32).await?;
            self.pipe.write_all(frame.as_bytes()).await?;
            loop {
                let len = self.pipe.read_u32_le().await?;
                if len == 0 || len > MAX_FRAME {
                    return Err(std::io::Error::other("invalid FlClash frame length"));
                }
                let mut buffer = vec![0; len as usize];
                self.pipe.read_exact(&mut buffer).await?;
                let reply: Value = serde_json::from_slice(&buffer)?;
                if reply["id"] == id {
                    return Ok(reply);
                }
            }
        })
        .await
        .map_err(|_| format!("FlClashCore не ответил на {method}."))?
        .map_err(|_| "Потеряна связь с FlClashCore.")?;
        if !response["error"].is_null() {
            if let Some(message) = response["error"]["message"].as_str() {
                self.log
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .add(message);
            }
            return Err(format!(
                "FlClashCore отклонил {method}. Подробности доступны в журнале."
            ));
        }
        response
            .get("result")
            .cloned()
            .ok_or_else(|| "Некорректный ответ FlClashCore.".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::windows::named_pipe::{ClientOptions, NamedPipeClient, ServerOptions};

    async fn pair() -> (Monitor, NamedPipeClient) {
        let address = format!(r"\\.\pipe\LunarisTest-{}", uuid::Uuid::new_v4());
        let pipe = ServerOptions::new()
            .first_pipe_instance(true)
            .create(&address)
            .unwrap();
        let client = ClientOptions::new().open(&address).unwrap();
        let core = Core::accept(pipe, std::process::id(), Default::default())
            .await
            .unwrap();
        (Monitor::Ready(core), client)
    }

    async fn reply(client: &mut NamedPipeClient, up: u64) -> Vec<u8> {
        let mut bytes = vec![0; client.read_u32_le().await.unwrap() as usize];
        client.read_exact(&mut bytes).await.unwrap();
        let request: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "traffic.total");
        let payload = json!({"id":request["id"], "result":{"up":up, "down":42}});
        let bytes = serde_json::to_vec(&payload).unwrap();
        client.write_u32_le(bytes.len() as u32).await.unwrap();
        bytes
    }

    #[tokio::test]
    async fn slow_partial_frame_survives_polls_and_next_request() {
        let (mut monitor, mut client) = pair().await;
        let (first, rest) = tokio::join!(monitor.poll(), async {
            let bytes = reply(&mut client, 7).await;
            client.write_all(&bytes[..5]).await.unwrap();
            bytes[5..].to_vec()
        });
        assert_eq!(first.unwrap(), None);
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(3)).await;
        tokio::time::resume();
        client.write_all(&rest).await.unwrap();
        assert_eq!(monitor.poll().await.unwrap(), Some((7, 42)));
        let (next, ()) = tokio::join!(monitor.poll(), async {
            let bytes = reply(&mut client, 9).await;
            client.write_all(&bytes).await.unwrap();
        });
        assert_eq!(next.unwrap(), Some((9, 42)));
        drop(client);
        assert!(monitor.poll().await.is_err());
    }

    #[tokio::test]
    async fn stalled_request_keeps_its_original_deadline() {
        let (mut monitor, _client) = pair().await;
        assert_eq!(monitor.poll().await.unwrap(), None);
        tokio::time::pause();
        tokio::time::advance(REQUEST_TIMEOUT).await;
        assert!(monitor.poll().await.unwrap_err().contains("traffic.total"));
    }
}
