//! Per-profile client transport preferences. Never mutate the imported profile, its identity,
//! DNS, inbound, or certificate/REALITY verification. These flags describe the *remote* dialer.
use std::collections::BTreeMap;

use crate::{
    config,
    models::{Profile, Settings},
    Result,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

pub type ProfileTransports = BTreeMap<String, TransportPreferences>;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct TransportPreferences {
    pub fragment: bool,
    pub size: String,
    pub delay: String,
    pub mux: String,
    pub streams: u16,
    pub padding: bool,
}

impl Default for TransportPreferences {
    fn default() -> Self {
        Self {
            fragment: false,
            size: "10-30".into(),
            delay: "2-8".into(),
            mux: "off".into(),
            streams: 8,
            padding: false,
        }
    }
}

fn range(text: &str, low: u16, high: u16) -> bool {
    if text.is_empty() || text.len() > 13 {
        return false;
    }
    let (a, b) = text.split_once('-').unwrap_or((text, text));
    let parse = |v: &str| {
        if v.is_empty() || !v.bytes().all(|c| c.is_ascii_digit()) {
            None
        } else {
            v.parse::<u16>().ok()
        }
    };
    matches!((parse(a),parse(b)), (Some(a),Some(b)) if a >= low && a <= b && b <= high)
}

pub(crate) fn validate(prefs: &ProfileTransports) -> Result<()> {
    if prefs.len() > 4096 {
        return Err("Слишком много сохранённых настроек транспорта.".into());
    }
    for (key, t) in prefs {
        if key.len() > 384
            || !key.rsplit_once(':').is_some_and(|(source, id)| {
                !source.is_empty() && id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit())
            })
        {
            return Err("Некорректный ключ сервера в настройках транспорта.".into());
        }
        if !matches!(t.mux.as_str(), "off" | "h2mux" | "smux" | "yamux" | "xray") {
            return Err("Неизвестный протокол мультиплексирования.".into());
        }
        if !(1..=128).contains(&t.streams) {
            return Err("Для MUX укажите от 1 до 128 потоков.".into());
        }
        if !range(&t.size, 1, 16384) || !range(&t.delay, 0, 1000) {
            return Err(
                "Фрагмент: 1–16384 байта; пауза: 0–1000 мс. Пример диапазона: 10-30.".into(),
            );
        }
    }
    Ok(())
}

pub(crate) fn preferences<'a>(s: &'a Settings, p: &Profile) -> Option<&'a TransportPreferences> {
    if s.profile_transports.is_empty() {
        return None;
    }
    s.profile_transports
        .get(&p.key())
        .filter(|t| t.fragment || t.mux != "off")
}

fn sing_mux(name: &str) -> bool {
    matches!(name, "h2mux" | "smux" | "yamux")
}

struct Caps {
    sing_mux: bool,
    xray_mux: bool,
    native_fragment: bool,
    xray_fragment: bool,
    remote_native: bool,
    mux_note: &'static str,
    frag_note: &'static str,
}

/// These are security requirements, not optional transport tuning. The native
/// sing-box binaries do not implement them, so use the authenticated Xray
/// remote sidecar even when sing-box provides the local transport.
pub(crate) fn secure_xray_extension(p: &Profile) -> bool {
    p.has_vless_encryption()
        || p.options["pqv"].as_str().is_some_and(|v| !v.is_empty())
}

fn caps(p: &Profile, s: &Settings) -> Caps {
    let o = &p.outbound;
    let proto = p.protocol();
    let net = o["transport"]["type"].as_str().unwrap_or("tcp");
    let tls = o["tls"]["enabled"].as_bool().unwrap_or(false);
    let tcp_family = matches!(net, "tcp" | "ws" | "httpupgrade" | "http" | "grpc");
    let standard = matches!(proto, "vless" | "trojan");
    let has_flow = o["flow"].as_str().is_some_and(|v| !v.is_empty());
    let plain = standard && !has_flow && matches!(net, "tcp" | "ws" | "httpupgrade");
    let mihomo = matches!(s.core.as_str(), "mihomo" | "concord") && !p.xray_grpc();
    let sing_only = s.core == "sing-box-only";
    let security_bridge = secure_xray_extension(p) && !mihomo;
    let native = if security_bridge {
        false
    } else if sing_only {
        p.sing_box_incompatibility().is_none()
    } else {
        !mihomo && !p.requires_xray()
    };
    let bridge = standard && !mihomo && config::xray_base(p, 0, "", s, None).is_ok();
    let native_tls = standard && native
        && tls
        && tcp_family
        && matches!(o["tls"]["engine"].as_str(), None | Some("" | "go"))
        && o["tls"]["reality"]["enabled"] != true;
    let reason = if proto == "hysteria2" {
        "Hysteria2 уже использует потоки QUIC; дополнительный MUX не нужен."
    } else if !standard {
        "Эти параметры недоступны для протокола этого сервера."
    } else if has_flow {
        "Для профилей с Flow (в том числе Vision) внешний MUX отключён."
    } else if !plain {
        "Для этого транспорта дополнительный MUX не применяется."
    } else if security_bridge {
        "Для обязательных параметров шифрования используется Xray. MUX доступен только в поддерживаемом Xray-режиме."
    } else if sing_only && bridge {
        "Mux.Cool запускает Xray для этого сервера. Для работы через sing-box выберите h2mux, smux или yamux, если сервер их поддерживает."
    } else {
        "Протокол MUX должен поддерживаться на сервере. Mux.Cool и семейство sing-mux несовместимы между собой."
    };
    let sing_mux = plain && (native || mihomo);
    let xray_mux = plain && bridge;
    let xray_fragment = bridge && tls && tcp_family;
    let frag_note = if mihomo {
        "У этого ядра нет поддерживаемой настройки фрагментации TLS для данного профиля."
    } else if !tls || !standard {
        "Нужен профиль VLESS или Trojan с TLS поверх TCP."
    } else if !tcp_family {
        "Фрагментация TLS не применяется к данному транспорту."
    } else {
        "Этот TLS-режим не поддерживает фрагментацию текущим ядром."
    };
    Caps {
        sing_mux,
        xray_mux,
        native_fragment: native_tls,
        xray_fragment,
        remote_native: !security_bridge && (sing_only || (native && !bridge)),
        mux_note: reason,
        frag_note,
    }
}

/// Only the selected profile needs this small, non-secret description.
pub(crate) fn describe(p: &Profile, s: &Settings) -> Value {
    let c = caps(p, s);
    json!({ "sing_mux":c.sing_mux, "xray_mux":c.xray_mux,
        "native_fragment":c.native_fragment, "xray_fragment":c.xray_fragment,
        "native_only":c.remote_native, "mux_note":c.mux_note, "fragment_note":c.frag_note })
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub(crate) enum Wire {
    Sing,
    Xray,
    Mihomo,
}
#[derive(Copy, Clone, Eq, PartialEq, Debug)]
enum Frag {
    Off,
    SingRecord,
    XrayHello,
}
struct Plan {
    wire: Wire,
    frag: Frag,
}

fn policy(p: &Profile, s: &Settings, t: &TransportPreferences) -> Result<Plan> {
    let c = caps(p, s);
    if (sing_mux(&t.mux) && !c.sing_mux) || (t.mux == "xray" && !c.xray_mux) {
        return Err(format!("Выбранный MUX не поддерживается для текущего ядра и сервера. {} Отключите его в настройках транспорта сервера.",c.mux_note).into());
    }
    let wire = if matches!(s.core.as_str(), "mihomo" | "concord") && !p.xray_grpc() {
        Wire::Mihomo
    } else if sing_mux(&t.mux) || (t.mux == "off" && c.remote_native) {
        Wire::Sing
    } else {
        Wire::Xray
    };
    let frag = if !t.fragment {
        Frag::Off
    } else if wire == Wire::Xray && c.xray_fragment {
        Frag::XrayHello
    } else if wire == Wire::Sing && c.native_fragment {
        Frag::SingRecord
    } else {
        return Err(format!("Фрагментация TLS недоступна с этим профилем, ядром или MUX. {} Отключите её в настройках транспорта сервера.",c.frag_note).into());
    };
    Ok(Plan { wire, frag })
}

pub(crate) fn choose_wire(p: &Profile, s: &Settings) -> Result<Option<Wire>> {
    if let Some(t) = preferences(s, p) {
        return policy(p, s, t).map(|cfg| Some(cfg.wire));
    }
    if s.core == "sing-box-only" && secure_xray_extension(p) {
        // Preserve VLESS encryption/required extra REALITY authentication.
        // Never attempt an unencrypted native outbound as a fallback.
        return config::xray_base(p, 0, "plan", s, None).map(|_| Some(Wire::Xray));
    }
    Ok(None)
}

pub(crate) fn apply(p: &Profile, s: &Settings, wire: Wire, remote: &mut Value) -> Result<()> {
    let Some(t) = preferences(s, p) else {
        return Ok(());
    };
    let plan = policy(p, s, t)?;
    if wire != plan.wire {
        return Err(
            "Настройку транспорта нельзя применить к этому ядру для выбранного сервера.".into(),
        );
    }
    match plan.frag {
        Frag::Off => {}
        Frag::SingRecord => {
            remote["tls"]["record_fragment"] = json!(true);
        }
        Frag::XrayHello => {
            remote["streamSettings"]["finalmask"]["tcp"] = json!([{
                "type":"fragment","settings":{"packets":"tlshello","length":t.size,"delay":t.delay}
            }]);
        }
    }
    if sing_mux(&t.mux) {
        match wire {
            Wire::Sing => {
                remote["multiplex"] = json!({"enabled":true,"protocol":t.mux,"max_streams":t.streams,"padding":t.padding})
            }
            Wire::Mihomo => {
                remote["smux"] = json!({"enabled":true,"protocol":t.mux,"max-streams":t.streams,"padding":t.padding})
            }
            _ => unreachable!(),
        }
    } else if t.mux == "xray" {
        // Do not change UDP/443 availability just because TCP multiplexing is enabled.
        remote["mux"] = json!({"enabled":true,"concurrency":t.streams,"xudpConcurrency":-1,"xudpProxyUDP443":"skip"});
    }
    Ok(())
}
