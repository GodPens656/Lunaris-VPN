use crate::{
    models::{Profile, Settings},
    Result,
};
use serde_json::{json, Value};
pub const RUSSIAN_SUFFIXES: [&str; 3] = ["xn--p1ai", "su", "ru"];
fn direct_domains(settings: &Settings) -> Result<Vec<String>> {
    let mut domains: Vec<String> = if settings.bypass_russian_domains {
        RUSSIAN_SUFFIXES.iter().map(|s| s.to_string()).collect()
    } else {
        Vec::new()
    };
    for domain in settings.normalized_bypass_domains()? {
        if !domains.contains(&domain) {
            domains.push(domain);
        }
    }
    Ok(domains)
}
fn s<'a>(v: &'a Value, k: &str, default: &'a str) -> &'a str {
    v.get(k).and_then(Value::as_str).unwrap_or(default)
}
/// Revalidate security parameters when reading a previously persisted profile.
/// An invalid/missing typed field must never degrade to an ordinary protocol.
fn protected_options(p: &Profile) -> Result<()> {
    if p.options.get("support-x25519mlkem768").is_some_and(|v| !v.is_boolean()) {
        return Err("Некорректный параметр поддерживаемого обмена ключами REALITY.".into());
    }
    if let Some(value) = p.options.get("encryption") {
        if p.protocol() != "vless" { return Err("Поле VLESS encryption допустимо только для VLESS.".into()); }
        crate::parser::encryption(value.as_str().ok_or("Некорректный VLESS encryption.")?)?;
    }
    if let Some(value) = p.options.get("pqv") {
        let pqv=value.as_str().ok_or("Некорректная дополнительная проверка REALITY (pqv).")?;
        crate::parser::validate_reality_pqv(pqv)?;
        if !pqv.is_empty() && p.outbound["tls"]["reality"]["enabled"] != true {
            return Err("Дополнительная проверка pqv требует корректный профиль REALITY.".into());
        }
    }
    Ok(())
}

pub fn sidecar(port: u16, password: &str) -> Value {
    json!({"type":"socks","server":"127.0.0.1","server_port":port,"version":"5","username":"sever","password":password})
}
pub fn sing_box(
    p: &Profile,
    settings: &Settings,
    secret: &str,
    android: bool,
    sidecar: Option<Value>,
    hosts: Option<&Value>,
) -> Result<Value> {
    if android && settings.mode != "tun" {
        settings.validate()?;
        let mut settings = settings.clone();
        settings.mode = "tun".into();
        return sing_box_config(p, &settings, secret, android, sidecar, hosts);
    }
    sing_box_config(p, settings, secret, android, sidecar, hosts)
}

fn sing_box_config(
    p: &Profile,
    settings: &Settings,
    secret: &str,
    android: bool,
    sidecar: Option<Value>,
    hosts: Option<&Value>,
) -> Result<Value> {
    settings.validate()?;
    protected_options(p)?;
    if settings.core == "sing-box-only" && p.protocol() != "qwdtt" {
        if sidecar.is_some() {
            if crate::transport_preferences::choose_wire(p, settings)?
                != Some(crate::transport_preferences::Wire::Xray)
            {
                return Err("Для запуска Xray выберите Mux.Cool или режим «sing-box / Xray».".into());
            }
        } else if let Some(feature) = p.sing_box_incompatibility() {
            return Err(format!("sing-box не поддерживает {feature}. Выберите «sing-box / Xray»."));
        }
    } else if p.requires_xray() && sidecar.is_none() {
        return Err("Для этого профиля требуется запуск Xray вместе с sing-box.".into());
    }
    if p.protocol() == "qwdtt" && sidecar.is_none() {
        return Err("Для этого профиля требуется запуск ядра qWDTT.".into());
    }
    let local = sidecar.is_some();
    let mut proxy = sidecar.unwrap_or_else(|| p.outbound.clone());
    if !local {
        crate::transport_preferences::apply(p, settings, crate::transport_preferences::Wire::Sing, &mut proxy)?;
    }
    proxy["tag"] = json!("proxy");
    if android && local {
        proxy["inet4_bind_address"] = json!("127.0.0.1");
    }
    let mut remote = json!({"type":settings.dns_kind,"tag":"remote","server":settings.dns_server,"detour":"proxy"});
    if settings.dns_kind != "udp" {
        remote["tls"] = json!({"enabled":true,"server_name":settings.dns_tls_name});
    }
    if settings.dns_kind == "https" {
        remote["path"] = json!("/dns-query");
    }
    let mut inbounds = vec![
        json!({"type":"mixed","tag":"local-proxy","listen":"127.0.0.1","listen_port":settings.mixed_port}),
    ];
    if settings.mode == "tun" {
        let mut addresses = vec!["172.19.0.1/30"];
        if settings.ipv6 {
            addresses.push("fdfe:dcba:9876::1/126");
        }
        let mut tun = json!({"type":"tun","tag":"tun-in","interface_name":"LunarisVPN","address":addresses,"mtu":1500,"auto_route":true,"strict_route":true,"stack":if android{"gvisor"}else{"mixed"}});
        if android {
            tun["dns_mode"] = json!("hijack");
            tun["dns_address"] = json!(["172.19.0.2"]);
        }
        inbounds.push(tun);
    }
    let mut rules = vec![
        json!({"action":"sniff"}),
        json!({"protocol":"dns","action":"hijack-dns"}),
    ];
    let mut direct = json!({"type":"direct","tag":"direct"});
    let domains = direct_domains(settings)?;
    if !domains.is_empty() {
        rules.push(json!({"domain_suffix":domains,"action":"route","outbound":"direct"}));
        direct["domain_resolver"] = json!("remote");
    }
    if local && !android {
        let core = if p.protocol() == "qwdtt" {
            crate::qwdtt::WINDOWS_CORE
        } else {
            "xray.exe"
        };
        rules.insert(
            0,
            json!({"process_name":[core],"action":"route","outbound":"direct"}),
        );
    }
    let bootstrap = hosts
        .map(|h| json!({"type":"hosts","tag":"bootstrap","predefined":h}))
        .unwrap_or_else(|| json!({"type":"udp","tag":"bootstrap","server":settings.bootstrap_dns}));
    Ok(
        json!({"log":{"level":"info","timestamp":false},"dns":{"servers":[bootstrap,remote],"final":"remote","strategy":if settings.ipv6 && p.protocol() != "qwdtt" {"prefer_ipv4"}else{"ipv4_only"}},"inbounds":inbounds,"outbounds":[proxy,direct],"route":{"auto_detect_interface":settings.mode=="tun","default_domain_resolver":"bootstrap","final":"proxy","rules":rules},"experimental":{"clash_api":{"external_controller":format!("127.0.0.1:{}",settings.api_port),"secret":secret}}}),
    )
}
pub fn xray(
    p: &Profile,
    port: u16,
    password: &str,
    settings: &Settings,
    hosts: Option<&Value>,
) -> Result<Value> {
    let mut doc = xray_base(p, port, password, settings, hosts)?;
    crate::transport_preferences::apply(p, settings, crate::transport_preferences::Wire::Xray, &mut doc["outbounds"][0])?;
    Ok(doc)
}

pub(crate) fn xray_base(
    p: &Profile,
    port: u16,
    password: &str,
    settings: &Settings,
    hosts: Option<&Value>,
) -> Result<Value> {
    settings.validate()?;
    protected_options(p)?;
    let o = &p.outbound;
    let tls = &o["tls"];
    let mut tr = o.get("transport").cloned().unwrap_or(json!({"type":"tcp"}));
    let kind = s(&tr, "type", "tcp").to_string();
    tr.as_object_mut()
        .ok_or("Некорректный транспорт.")?
        .remove("type");
    if !["tcp", "xhttp", "ws", "grpc", "httpupgrade"].contains(&kind.as_str()) {
        return Err("Мост Xray поддерживает TCP, XHTTP, WS, gRPC и HTTPUpgrade.".into());
    }
    let mut stream = json!({"network":if kind=="tcp"{"raw"}else{&kind},"security":if tls.get("reality").is_some(){"reality"}else if tls.is_object(){"tls"}else{"none"},"sockopt":{"domainStrategy":if settings.ipv6{"UseIP"}else{"UseIPv4"}}});
    match kind.as_str() {
        "xhttp" => stream["xhttpSettings"] = tr.clone(),
        "ws" => {
            if tr["max_early_data"].as_u64().unwrap_or(0) > 0 {
                return Err("WebSocket early data через мост Xray пока не поддерживается.".into());
            }
            stream["wsSettings"] = json!({"path":s(&tr,"path","/"),"headers":tr.get("headers").cloned().unwrap_or(json!({}))});
        }
        "grpc" => {
            let mut g = json!({"serviceName":s(&tr,"service_name","")});
            if p.options["grpc_mode"] == "multi" {
                g["multiMode"] = json!(true);
            }
            if let Some(a) = p.options.get("grpc_authority") {
                g["authority"] = a.clone();
            }
            stream["grpcSettings"] = g;
        }
        "httpupgrade" => {
            stream["httpupgradeSettings"] =
                json!({"path":s(&tr,"path","/"),"host":s(&tr,"host","")})
        }
        _ => {}
    }
    let common = json!({"serverName":s(tls,"server_name",""),"fingerprint":s(&tls["utls"],"fingerprint","chrome")});
    if let Some(r) = tls.get("reality") {
        if tls.get("alpn").is_some() {
            return Err("Reality в Xray использует ALPN выбранного fingerprint; отдельный alpn не поддерживается.".into());
        }
        let mut rsettings = common;
        rsettings["publicKey"] = r["public_key"].clone();
        rsettings["shortId"] = r["short_id"].clone();
        rsettings["spiderX"] = json!(s(&p.options, "spx", "/"));
        if let Some(pqv) = p.options["pqv"].as_str().filter(|v| !v.is_empty()) {
            // Extra ML-DSA-65 server authentication remains required; no
            // conversion to a plain REALITY connection is allowed.
            rsettings["mldsa65Verify"] = json!(pqv);
        }
        stream["realitySettings"] = rsettings;
    } else if tls.is_object() {
        if tls["insecure"] == true {
            return Err(format!(
                "Xray {} требует проверку TLS-сертификата; allowInsecure для этого профиля не поддерживается.",
                crate::XRAY
            ));
        }
        let mut t = common;
        t["allowInsecure"] = json!(false);
        if let Some(a) = tls.get("alpn") {
            t["alpn"] = a.clone();
        }
        if let Some(e) = tls.get("ech") {
            let a = e["config"]
                .as_array()
                .filter(|a| a.len() == 1)
                .ok_or("Xray требует один ECHConfigList.")?;
            let text = a[0].as_str().ok_or("Некорректный ECHConfigList.")?;
            let lines: Vec<_> = text.lines().collect();
            if e["enabled"] != true
                || lines.len() < 3
                || lines[0] != "-----BEGIN ECH CONFIGS-----"
                || lines.last() != Some(&"-----END ECH CONFIGS-----")
            {
                return Err("Некорректный ECHConfigList.".into());
            }
            let encoded = lines[1..lines.len() - 1].join("");
            crate::parser::ech(&encoded)?;
            t["echConfigList"] = json!(encoded);
            t["echForceQuery"] = json!("full");
        }
        stream["tlsSettings"] = t;
    }
    let proxy = if p.protocol() == "vless" {
        if o["packet_encoding"] == "packetaddr" {
            return Err("Xray не поддерживает packetEncoding=packetaddr для этого профиля.".into());
        }
        let encryption = match p.options.get("encryption") {
            Some(value) => value.as_str().ok_or("Некорректный VLESS encryption.")?,
            None => "none",
        };
        let mut settings = json!({
            "address": o["server"], "port": o["server_port"], "id": o["uuid"],
            "encryption": encryption
        });
        if let Some(f) = o.get("flow") {
            settings["flow"] = f.clone();
        }
        settings
    } else if p.protocol() == "trojan" {
        json!({"address":o["server"],"port":o["server_port"],"password":o["password"]})
    } else {
        return Err(
            "Xray поддерживает профили VLESS и Trojan. Для Hysteria2 выберите sing-box или Mihomo."
                .into(),
        );
    };
    let bootstrap = if settings.bootstrap_dns.contains(':') {
        format!("[{}]", settings.bootstrap_dns)
    } else {
        settings.bootstrap_dns.clone()
    };
    let mut dns = json!({"servers":[format!("tcp+local://{bootstrap}")],"queryStrategy":if settings.ipv6{"UseIP"}else{"UseIPv4"}});
    if let Some(h) = hosts {
        dns["hosts"] = h.clone();
        dns["servers"] = json!([]);
    }
    Ok(
        json!({"log":{"loglevel":"warning"},"dns":dns,"inbounds":[{"tag":"sever-sidecar","listen":"127.0.0.1","port":port,"protocol":"socks","settings":{"auth":"password","accounts":[{"user":"sever","pass":password}],"udp":true,"ip":"127.0.0.1"}}],"outbounds":[{"tag":"proxy","protocol":p.protocol(),"settings":proxy,"streamSettings":stream}]}),
    )
}

pub(crate) fn xray_for_sing_box(
    profile: &Profile,
    password: &str,
    settings: &Settings,
    hosts: Option<&Value>,
) -> Result<Option<Value>> {
    if settings.automatic_strict_hybrid {
        // Auto mode can never certify a native fallback as successful Xray.
        if !matches!(profile.protocol(), "vless" | "trojan") {
            return Err("Для этого профиля нет совместимого Xray.".into());
        }
        let wire=crate::transport_preferences::choose_wire(profile,settings)?;
        if wire.is_some_and(|wire|wire!=crate::transport_preferences::Wire::Xray){
            return Err("Этот транспорт нельзя запустить через Xray.".into());
        }
        return xray(profile,0,password,settings,hosts).map(Some);
    }
    if !matches!(profile.protocol(), "vless" | "trojan") {
        return Ok(None);
    }
    match crate::transport_preferences::choose_wire(profile, settings)? {
        Some(crate::transport_preferences::Wire::Sing) => return Ok(None),
        Some(crate::transport_preferences::Wire::Xray) => return xray(profile, 0, password, settings, hosts).map(Some),
        Some(crate::transport_preferences::Wire::Mihomo) => return Err("Для этого профиля выбран Mihomo.".into()),
        None if settings.core == "sing-box-only" => return Ok(None),
        None => (),
    }
    match xray(profile, 0, password, settings, hosts) {
        Ok(config) => Ok(Some(config)),
        Err(error) if profile.requires_xray() => Err(error),
        Err(_) => Ok(None),
    }
}

pub fn xray_desktop(
    p: &Profile,
    settings: &Settings,
    hosts: Option<&Value>,
    probe_port: Option<u16>,
) -> Result<Value> {
    let mut c = xray(p, settings.mixed_port, "", settings, hosts)?;
    let ip_strategy = if settings.ipv6 { "UseIP" } else { "UseIPv4" };
    let dns = match settings.dns_kind.as_str() {
        "udp" => json!(settings.dns_server),
        "https" => json!(format!("https://{}/dns-query", settings.dns_tls_name)),
        _ => return Err("В режиме Xray выберите DNS через HTTPS или UDP.".into()),
    };
    let mut dns_hosts = hosts.cloned().unwrap_or_else(|| json!({}));
    if settings.dns_kind == "https" {
        let name = &settings.dns_tls_name;
        if dns_hosts.get(name).is_some_and(|ips| {
            !ips.as_array()
                .is_some_and(|ips| ips.contains(&json!(settings.dns_server)))
        }) {
            return Err("TLS-имя DNS совпадает с адресом VPN-сервера, но IP различаются.".into());
        }
        dns_hosts[name] = json!(settings.dns_server);
    }
    let mut servers = vec![json!({"address": dns, "tag": "dns-remote"})];
    let server = p.outbound["server"]
        .as_str()
        .ok_or("Не указан адрес VPN-сервера.")?;
    if server.parse::<std::net::IpAddr>().is_err() && dns_hosts.get(server).is_none() {
        let bootstrap = settings
            .bootstrap_dns
            .parse::<std::net::IpAddr>()
            .map_err(|_| "Для bootstrap DNS нужен IP-адрес.")?;
        servers.push(json!({
            "address": format!("tcp+local://{}", std::net::SocketAddr::new(bootstrap, 53)),
            "domains": [format!("full:{server}")], "skipFallback": true, "finalQuery": true
        }));
    }
    c["dns"] = json!({
        "hosts": dns_hosts, "servers": servers,
        "queryStrategy": ip_strategy, "disableFallbackIfMatch": true
    });
    let sniff = json!({"enabled":true,"destOverride":["http","tls","quic"],"routeOnly":true});
    let mut inbounds = Vec::new();
    if settings.mode == "tun" {
        let mut addresses = vec!["172.19.0.1/30"];
        let mut routes = vec!["0.0.0.0/0"];
        if settings.ipv6 {
            addresses.push("fdfe:dcba:9876::1/126");
            routes.push("::/0");
        }
        inbounds.push(json!({
            "tag":"tun-in","protocol":"tun","sniffing":sniff,
            "settings":{"name":"LunarisXray","mtu":1500,"gateway":addresses,
                "dns":["172.19.0.2"], "autoSystemRoutingTable":routes,
                "autoOutboundsInterface":"auto","autoSystemWfpBlockLeak":["dns","misconfigtun"]}
        }));
    }
    inbounds.push(json!({
        "tag":"local-proxy","listen":"127.0.0.1","port":settings.mixed_port,
        "protocol":"socks","settings":{"auth":"noauth","udp":true,"ip":"127.0.0.1"},
        "sniffing":sniff
    }));
    if let Some(port) = probe_port {
        inbounds.push(json!({"tag":"verify","listen":"127.0.0.1","port":port,"protocol":"http"}));
    }
    c["inbounds"] = json!(inbounds);
    let proxy = c["outbounds"][0].clone();
    let mut outbounds = vec![
        proxy,
        json!({"tag":"direct","protocol":"freedom","streamSettings":{"sockopt":{"domainStrategy":ip_strategy}}}),
        json!({"tag":"dns-in","protocol":"dns"}),
    ];
    let mut rules = Vec::new();
    if probe_port.is_some() {
        rules.push(json!({"type":"field","inboundTag":["verify"],"outboundTag":"proxy"}));
    }
    if settings.dns_kind == "https" {
        let ip = settings
            .dns_server
            .parse::<std::net::IpAddr>()
            .map_err(|_| "Для DNS нужен IP-адрес.")?;
        outbounds.push(json!({
            "tag":"dns-transport","protocol":"freedom",
            "settings":{"redirect":std::net::SocketAddr::new(ip, 443).to_string()},
            "streamSettings":{"sockopt":{"dialerProxy":"proxy"}}
        }));
        rules.push(
            json!({"type":"field","inboundTag":["dns-remote"],"outboundTag":"dns-transport"}),
        );
    } else {
        rules.push(json!({"type":"field","inboundTag":["dns-remote"],"outboundTag":"proxy"}));
    }
    rules.push(json!({"type":"field","inboundTag":["tun-in"],"port":53,"outboundTag":"dns-in"}));
    let domains: Vec<_> = direct_domains(settings)?
        .iter()
        .map(|domain| format!("domain:{domain}"))
        .collect();
    if !domains.is_empty() {
        rules.push(json!({"type":"field","domain":domains,"outboundTag":"direct"}));
    }
    c["outbounds"] = json!(outbounds);
    c["routing"] = json!({"domainStrategy":"AsIs","rules":rules});
    c["stats"] = json!({});
    c["api"] = json!({
        "tag":"local-stats","listen":format!("127.0.0.1:{}", settings.api_port),
        "services":["StatsService"],
    });
    c["policy"] = json!({"system":{"statsInboundUplink":true,"statsInboundDownlink":true}});
    Ok(c)
}
pub fn mihomo_proxy(p: &Profile) -> Result<Value> {
    protected_options(p)?;
    if p.options.get("pqv").is_some_and(|v| v.as_str().is_none_or(|v| !v.is_empty())) {
        return Err("Для дополнительной проверки REALITY (pqv) выберите «sing-box / Xray».".into());
    }
    if p.xray_grpc() {
        return Err("gRPC mode=multi и authority требуют sing-box / Xray.".into());
    }
    let o = &p.outbound;
    let kind = p.protocol();
    if !["vless", "trojan", "hysteria2"].contains(&kind) {
        return Err("Mihomo поддерживает VLESS, Trojan и Hysteria2.".into());
    }
    let mut proxy =
        json!({"name":"proxy","type":kind,"server":o["server"],"port":o["server_port"],"udp":true});
    if kind == "vless" {
        proxy["uuid"] = o["uuid"].clone();
        if p.options.get("encryption").is_some() {
            proxy["encryption"] = p.options["encryption"].clone();
        }
        if let Some(f) = o.get("flow") {
            proxy["flow"] = f.clone();
        }
        proxy["packet-encoding"] = json!(s(o, "packet_encoding", "xudp"));
    } else {
        proxy["password"] = o["password"].clone();
    }
    if let Some(tls) = o.get("tls") {
        if kind == "vless" {
            proxy["tls"] = tls.get("enabled").cloned().unwrap_or(json!(true));
        }
        proxy[if kind == "vless" { "servername" } else { "sni" }] =
            json!(s(tls, "server_name", s(o, "server", "")));
        proxy["skip-cert-verify"] = tls.get("insecure").cloned().unwrap_or(json!(false));
        if let Some(a) = tls.get("alpn") {
            proxy["alpn"] = a.clone();
        }
        if tls.get("utls").is_some() {
            let fingerprint = &tls["utls"]["fingerprint"];
            // The pinned uTLS Firefox 148 and Chrome 133 templates both offer X25519MLKEM768.
            proxy["client-fingerprint"] = if tls.get("reality").is_some()
                && p.options["support-x25519mlkem768"] == true
                && fingerprint != "firefox"
            {
                json!("chrome")
            } else {
                fingerprint.clone()
            };
        }
        if let Some(r) = tls.get("reality") {
            let mut r = json!({"public-key":r["public_key"],"short-id":r["short_id"]});
            if let Some(v) = p.options.get("support-x25519mlkem768") {
                r["support-x25519mlkem768"] = v.clone();
            }
            proxy["reality-opts"] = r;
        }
        if let Some(e) = tls.get("ech") {
            let a = e["config"]
                .as_array()
                .filter(|a| a.len() == 1)
                .ok_or("Mihomo требует один ECHConfigList.")?;
            let lines: Vec<_> = a[0]
                .as_str()
                .ok_or("Некорректный ECHConfigList.")?
                .lines()
                .collect();
            if lines.len() < 3 {
                return Err("Некорректный ECHConfigList.".into());
            }
            proxy["ech-opts"] = json!({"enable":true,"config":lines[1..lines.len()-1].join("")});
        }
    }
    if let Some(o) = o.get("obfs") {
        proxy["obfs"] = o["type"].clone();
        proxy["obfs-password"] = o["password"].clone();
    }
    let tr = &o["transport"];
    let network = s(tr, "type", "tcp");
    let tls = o.get("tls").is_some();
    if kind == "trojan" && !["tcp", "ws", "httpupgrade", "grpc"].contains(&network) {
        return Err("Mihomo поддерживает Trojan с TCP, WS, HTTPUpgrade и gRPC.".into());
    }
    match network {
        "ws" | "httpupgrade" => {
            proxy["network"] = json!("ws");
            let mut w = json!({"path":s(tr,"path","/")});
            if network == "httpupgrade" {
                w["v2ray-http-upgrade"] = json!(true);
                if tr.get("host").is_some() {
                    w["headers"] = json!({"Host":tr["host"]});
                }
            } else {
                for (a, b) in [
                    ("headers", "headers"),
                    ("max_early_data", "max-early-data"),
                    ("early_data_header_name", "early-data-header-name"),
                ] {
                    if let Some(v) = tr.get(a) {
                        w[b] = v.clone();
                    }
                }
            }
            proxy["ws-opts"] = w;
        }
        "grpc" => {
            proxy["network"] = json!("grpc");
            proxy["grpc-opts"] = json!({"grpc-service-name":s(tr,"service_name","")});
        }
        "http" => {
            let hosts = tr.get("host").cloned().unwrap_or(json!([o["server"]]));
            if tls {
                proxy["network"] = json!("h2");
                proxy["h2-opts"] = json!({"path":s(tr,"path","/"),"host":hosts});
            } else {
                proxy["network"] = json!("http");
                proxy["http-opts"] = json!({"path":[s(tr,"path","/")],"headers":{"Host":hosts}});
            }
        }
        "xhttp" => {
            proxy["network"] = json!("xhttp");
            let mut x =
                json!({"path":s(tr,"path","/"),"host":s(tr,"host",""),"mode":s(tr,"mode","auto")});
            if let Some(v) = tr["extra"].get("xPaddingBytes") {
                x["x-padding-bytes"] = v.clone();
            }
            proxy["xhttp-opts"] = x;
        }
        "tcp" => {}
        _ => return Err("Транспорт этого сервера не поддерживается Mihomo.".into()),
    }
    Ok(proxy)
}
pub fn mihomo(
    p: &Profile,
    settings: &Settings,
    secret: &str,
    hosts: Option<&Value>,
) -> Result<Value> {
    settings.validate()?;
    let mut remote_proxy = mihomo_proxy(p)?;
    crate::transport_preferences::apply(p, settings, crate::transport_preferences::Wire::Mihomo, &mut remote_proxy)?;
    let mut proxies = vec![remote_proxy];
    let mut hosts = hosts.cloned().unwrap_or(json!({}));
    let remote = if settings.dns_kind == "udp" {
        let ip = if settings.dns_server.contains(':') {
            format!("[{}]", settings.dns_server)
        } else {
            settings.dns_server.clone()
        };
        format!("udp://{ip}:53#proxy")
    } else {
        let name = &settings.dns_tls_name;
        if hosts.get(name).is_some_and(|v| {
            !v.as_array()
                .is_some_and(|a| a.contains(&json!(settings.dns_server)))
        }) {
            return Err("TLS-имя DNS совпадает с адресом VPN-сервера, но IP различаются.".into());
        }
        hosts[name] = json!([settings.dns_server]);
        proxies.push(json!({"name":"dns-via-proxy","type":"direct","dialer-proxy":"proxy"}));
        if settings.dns_kind == "https" {
            format!("https://{name}/dns-query#dns-via-proxy")
        } else {
            format!("tls://{name}:853#dns-via-proxy")
        }
    };
    let bootstrap = if settings.bootstrap_dns.contains(':') {
        format!("[{}]", settings.bootstrap_dns)
    } else {
        settings.bootstrap_dns.clone()
    };
    let mut c = json!({"mixed-port":settings.mixed_port,"bind-address":"127.0.0.1","allow-lan":false,"mode":"rule","log-level":"info","ipv6":settings.ipv6,"external-controller":format!("127.0.0.1:{}",settings.api_port),"secret":secret,"profile":{"store-selected":false,"store-fake-ip":false},"hosts":hosts,"proxies":proxies,"rules":["MATCH,proxy"],"dns":{"enable":true,"ipv6":settings.ipv6,"enhanced-mode":"redir-host","use-hosts":true,"use-system-hosts":false,"default-nameserver":[format!("udp://{bootstrap}:53")],"proxy-server-nameserver":[format!("udp://{bootstrap}:53")],"nameserver":[remote]},"tun":{"enable":settings.mode=="tun","device":"LunarisVPN","stack":"mixed","auto-route":true,"auto-detect-interface":true,"strict-route":true,"mtu":1500,"dns-hijack":["any:53","tcp://any:53"]}});
    if settings.ipv6 {
        c["tun"]["inet6-address"] = json!(["fdfe:dcba:9876::1/126"]);
    }
    let domains = direct_domains(settings)?;
    if !domains.is_empty() {
        let mut rules = domains
            .iter()
            .map(|s| format!("DOMAIN-SUFFIX,{s},DIRECT"))
            .collect::<Vec<_>>();
        rules.push("MATCH,proxy".into());
        c["rules"] = json!(rules);
        c["sniffer"] = json!({"enable":true,"force-dns-mapping":true,"parse-pure-ip":true,"override-destination":false,"sniff":{"HTTP":{"ports":["1-65535"]},"TLS":{"ports":["1-65535"]},"QUIC":{"ports":["1-65535"]}}});
    }
    Ok(c)
}
/// Only compose a fixed, ordinary outbound from an imported Lunaris profile.
/// No raw YAML, provider hooks, remote scripts or executable paths are accepted.
pub fn concord(p: &Profile, settings: &Settings, secret: &str, hosts: Option<&Value>) -> Result<Value> {
    if !matches!(p.protocol(), "vless" | "trojan" | "hysteria2") {
        return Err("Для Concord выберите сервер VLESS, Trojan или Hysteria2.".into());
    }
    if p.xray_grpc() {
        return Err("Этот вариант gRPC требует sing-box / Xray. Выберите другое ядро.".into());
    }
    // Both currently pinned Concord builds implement reality-opts with
    // public-key / short-id / support-x25519mlkem768 only. An explicit PQV
    // (ML-DSA-65 public verification key) must never be dropped.
    if p.options.get("pqv").is_some_and(|value| value.as_str() != Some("")) {
        return Err("Эта версия Concord не поддерживает проверку REALITY ML-DSA-65 (pqv). Выберите sing-box / Xray.".into());
    }
    // A provider field translated by the hybrid/Xray adapter is not necessarily
    // representable in this Clash dialect. Reject it instead of silently changing
    // what the user imported. New option types require an explicit mapping.
    if p.options.as_object().is_some_and(|options| options.keys().any(|key|
        !matches!(key.as_str(), "encryption" | "fp" | "grpc_mode" | "grpc_authority" | "spx" | "support-x25519mlkem768" | "pqv"))) {
        return Err("У этого профиля есть дополнительные параметры, которые Concord пока не поддерживает.".into());
    }
    // Xray's client uses spiderX only in the !Verified (rejected REALITY)
    // branch of transport/internet/reality/reality.go. It is not a server
    // path, routing rule, or input to an authenticated connection. Concord
    // terminates on failed authentication and cannot make the optional
    // spider request. Retain the original in Profile for Xray; do not emit
    // a fictitious unsupported Clash key, change authentication, or send a
    // separate HTTP request. The non-default case is disclosed in the UI.
    if let Some(spx) = p.options.get("spx") {
        if !matches!(spx.as_str(), Some("" | "/")) && !p.concord_spiderx_hint() {
            return Err("В профиле некорректно задан путь REALITY (spiderX).".into());
        }
    }
    if p.concord_spiderx_hint() && (p.protocol() != "vless"
        || !matches!(p.outbound["transport"]["type"].as_str(), None | Some("tcp"))) {
        return Err("Для этого транспорта с путём REALITY (spiderX) выберите sing-box / Xray.".into());
    }
    if p.protocol() == "hysteria2" && p.options.get("fp").is_some() {
        return Err("Concord не может применить отдельный TLS-отпечаток из этого профиля Hysteria2. Выберите другое ядро.".into());
    }
    if p.options["support-x25519mlkem768"] == true
        && p.outbound["tls"]["utls"]["fingerprint"].as_str().is_some_and(|fp| !matches!(fp, "chrome" | "firefox")) {
        return Err("Concord не может сохранить это сочетание TLS-отпечатка и параметров REALITY. Выберите другое ядро.".into());
    }
    let tr = &p.outbound["transport"];
    if p.outbound["tls"]["reality"].is_object()
        && matches!(tr["type"].as_str(), Some("ws" | "httpupgrade"))
    {
        // Upstream ignore_ws_reality in proxy/parse/tls.rs intentionally
        // strips REALITY from WS (including our HTTPUpgrade mapping). Our
        // importer promised REALITY, not an ordinary TLS fallback.
        return Err("Concord не поддерживает REALITY поверх WebSocket или HTTPUpgrade без замены защиты. Выберите совместимое ядро.".into());
    }
    if tr["type"] == "xhttp" && tr["extra"].as_object()
        .is_some_and(|options| options.keys().any(|key| key != "xPaddingBytes")) {
        return Err("Эти дополнительные параметры XHTTP не поддерживаются в адаптере Concord.".into());
    }
    let mut result = mihomo(p, settings, secret, hosts)
        .map_err(|message| message.replace("Mihomo", "Concord"))?;
    // Current Chrome and Firefox REALITY fingerprints in both pinned
    // Concord builds include X25519MLKEM768. However, the upstream REALITY
    // option defaults to false when omitted (unlike the native TLS offer).
    // Xray 26.12.22 rejected that inconsistent handshake in the loopback
    // interoperability test; enabling its advertised hybrid key share
    // alone fixed it. Preserve an explicit true/false and never rewrite the
    // fingerprint, server identity, verification, or imported profile.
    if p.outbound["tls"]["reality"].is_object()
        && p.options.get("support-x25519mlkem768").is_none()
        && matches!(result["proxies"][0]["client-fingerprint"].as_str(), Some("chrome" | "firefox"))
    {
        result["proxies"][0]["reality-opts"]["support-x25519mlkem768"] = json!(true);
    }
    // No OS interfaces or listeners are controlled by an imported profile.
    // The host (VpnService or the separately installed desktop TUN adapter)
    // exclusively owns the VPN interface; this core processes ordinary traffic.
    result["tun"] = json!({"enable": false});
    Ok(result)
}
pub fn android(p: &Profile, settings: &Settings, secret: &str, password: &str) -> Result<Value> {
    android_config(p, settings, secret, password, true)
}

pub fn android_proxy_probe(
    p: &Profile,
    settings: &Settings,
    secret: &str,
    password: &str,
) -> Result<Value> {
    let mut settings = settings.clone();
    settings.bypass_russian_domains = false;
    settings.bypass_domains.clear();
    let mut config = android_config(p, &settings, secret, password, false)?;
    if let Some(concord) = config.get_mut("sever_concord") {
        concord["authentication"] = json!([format!("lunaris:{password}")]);
    } else if let Some(mihomo) = config.get_mut("sever_mihomo") {
        mihomo["authentication"] = json!([format!("lunaris:{password}")]);
    } else {
        config["inbounds"][0]["users"] = json!([{"username":"lunaris","password":password}]);
    }
    Ok(config)
}

pub(crate) struct AndroidProbe {
    pub key: String,
    pub port: u16,
    pub username: String,
    pub sidecar: Option<(u16, bool)>,
}

pub(crate) struct AndroidProbeGroup {
    pub config: Value,
    pub password: String,
    pub probes: Vec<AndroidProbe>,
}

pub(crate) fn android_probe_batch(
    candidates: Vec<(String, Profile)>,
    settings: &Settings,
    results: &tokio::sync::mpsc::UnboundedSender<(String, crate::latency::Latency)>,
) -> (Option<AndroidProbeGroup>, Option<AndroidProbeGroup>) {
    let password = crate::engine::secret();
    let mut settings = settings.clone();
    let mut reserved = Vec::new();
    let mut port = || -> Result<u16> {
        let listener =
            std::net::TcpListener::bind(("127.0.0.1", 0)).map_err(|_| "Нет свободного порта")?;
        let port = listener
            .local_addr()
            .map_err(|_| "Нет свободного порта")?
            .port();
        reserved.push(listener);
        Ok(port)
    };
    let mut mihomo: Option<AndroidProbeGroup> = None;
    let mut sing_box = None;
    let api_port = port();
    let mixed_port = port();
    let api_secret = crate::engine::secret();
    for (index, (key, profile)) in candidates.into_iter().enumerate() {
        let added = (|| -> Result<()> {
            settings.api_port = *api_port.as_ref().map_err(Clone::clone)?;
            settings.mixed_port = *mixed_port.as_ref().map_err(Clone::clone)?;
            let mut config = android_proxy_probe(&profile, &settings, &api_secret, &password)?;
            let tag = format!("probe-{index}");
            let mut probe = AndroidProbe {
                key: key.clone(),
                port: settings.mixed_port,
                username: "lunaris".to_owned(),
                sidecar: None,
            };
            if let Some(mut doc) = config
                .as_object_mut()
                .and_then(|doc| doc.remove("sever_mihomo"))
            {
                probe.port = match &mihomo {
                    Some(group) => group.probes[0].port,
                    None => settings.mixed_port,
                };
                let mut proxy = doc["proxies"][0].clone();
                let group = mihomo.get_or_insert_with(|| {
                    doc["mixed-port"] = json!(probe.port);
                    doc["external-controller"] = json!("");
                    doc["authentication"] = json!([]);
                    doc["proxies"] = json!([]);
                    doc["dns"]["nameserver"] = doc["dns"]["proxy-server-nameserver"].clone();
                    doc["rules"] = json!([]);
                    AndroidProbeGroup {
                        config: json!({"sever_mihomo":doc}),
                        password: password.clone(),
                        probes: Vec::new(),
                    }
                });
                let doc = &mut group.config["sever_mihomo"];
                probe.username = tag.clone();
                proxy["name"] = json!(tag);
                doc["proxies"].as_array_mut().unwrap().push(proxy);
                doc["authentication"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!(format!("{tag}:{password}")));
                doc["rules"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!(format!("IN-USER,{tag},{tag}")));
                group.probes.push(probe);
            } else {
                let mut outbound = config["outbounds"][0].clone();
                let mut inbound = config["inbounds"][0].clone();
                probe.port = port()?;
                inbound["listen_port"] = json!(probe.port);
                let mut remote_dns = config["dns"]["servers"][1].clone();
                let sidecar =
                    if let Some(doc) = config.as_object_mut().unwrap().remove("sever_qwdtt") {
                        Some((doc, true))
                    } else {
                        config
                            .as_object_mut()
                            .unwrap()
                            .remove("sever_xray")
                            .map(|doc| (doc, false))
                    };
                let sidecar = if let Some((mut doc, qwdtt)) = sidecar {
                    let sidecar_port = port()?;
                    outbound["server_port"] = json!(sidecar_port);
                    if qwdtt {
                        doc["socks"] = json!(format!("127.0.0.1:{sidecar_port}"));
                    } else {
                        doc["inbounds"][0]["port"] = json!(sidecar_port);
                    }
                    probe.sidecar = Some((sidecar_port, qwdtt));
                    Some(json!({"qwdtt":qwdtt,"port":sidecar_port,"config":doc}))
                } else {
                    None
                };
                let group = sing_box.get_or_insert_with(|| {
                    config["inbounds"] = json!([]);
                    config["outbounds"] = json!([config["outbounds"][1]]);
                    config["route"]["final"] = json!("direct");
                    config["dns"]["servers"].as_array_mut().unwrap().truncate(1);
                    config["dns"]["final"] = json!("bootstrap");
                    config["dns"]["strategy"] = json!(if settings.ipv6 {
                        "prefer_ipv4"
                    } else {
                        "ipv4_only"
                    });
                    config["dns"]["rules"] = json!([]);
                    config["sever_probe_sidecars"] = json!([]);
                    AndroidProbeGroup {
                        config,
                        password: password.clone(),
                        probes: Vec::new(),
                    }
                });
                let in_tag = format!("{tag}-in");
                let dns_tag = format!("{tag}-dns");
                inbound["tag"] = json!(in_tag);
                outbound["tag"] = json!(tag);
                remote_dns["tag"] = json!(dns_tag);
                remote_dns["detour"] = json!(tag);
                let doc = &mut group.config;
                doc["inbounds"].as_array_mut().unwrap().push(inbound);
                doc["outbounds"].as_array_mut().unwrap().push(outbound);
                doc["dns"]["servers"]
                    .as_array_mut()
                    .unwrap()
                    .push(remote_dns);
                let mut dns_rule = json!({"inbound":[in_tag],"action":"route","server":dns_tag});
                if profile.protocol() == "qwdtt" {
                    dns_rule["strategy"] = json!("ipv4_only");
                }
                doc["dns"]["rules"].as_array_mut().unwrap().push(dns_rule);
                doc["route"]["rules"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!({"inbound":[in_tag],"action":"route","outbound":tag}));
                if let Some(sidecar) = sidecar {
                    doc["sever_probe_sidecars"]
                        .as_array_mut()
                        .unwrap()
                        .push(sidecar);
                }
                group.probes.push(probe);
            }
            Ok(())
        })();
        if let Err(error) = added {
            let _ = results.send((key, crate::latency::Latency::error(&error)));
        }
    }
    if let Some(group) = &mut mihomo {
        group.config["sever_mihomo"]["rules"]
            .as_array_mut()
            .unwrap()
            .push(json!("MATCH,REJECT"));
    }
    (mihomo, sing_box)
}

fn android_config(
    p: &Profile,
    settings: &Settings,
    secret: &str,
    password: &str,
    tun: bool,
) -> Result<Value> {
    if settings.core == "concord" && p.protocol() != "qwdtt" {
        return Ok(json!({"sever_concord": concord(p, settings, secret, None)?}));
    }
    if p.protocol() == "qwdtt" {
        let mut settings = settings.clone();
        settings.mode = if tun { "tun" } else { "proxy" }.into();
        settings.core = "sing-box".into();
        let mut config =
            sing_box_config(p, &settings, secret, true, Some(sidecar(0, password)), None)?;
        config["sever_qwdtt"] = crate::qwdtt::bridge(p, &settings, password)?;
        return Ok(config);
    }
    let mut settings = settings.clone();
    settings.mode = if tun { "tun" } else { "proxy" }.into();
    if settings.core == "mihomo" && p.xray_grpc() {
        settings.core = "sing-box".into();
    }
    if settings.core == "mihomo" {
        let mut config = mihomo(p, &settings, secret, None)?;
        config["tun"] = json!({"enable":false});
        return Ok(json!({"sever_mihomo": config}));
    }
    let xray_config = xray_for_sing_box(p, password, &settings, None)?;
    let mut c = sing_box_config(
        p,
        &settings,
        secret,
        true,
        xray_config.as_ref().map(|_| sidecar(0, password)),
        None,
    )?;
    if let Some(xray_config) = xray_config {
        c["sever_xray"] = xray_config;
    }
    // Only the ordinary Android sing-box runtime and its optional Xray child are covered.
    // libbox 1.14.10 scales experimental.debug.memory_limit by 1/1.5 in debug.go.
    if let Some(mib) = settings.core_memory.target_mib() {
        c["experimental"]["debug"]["memory_limit"] = json!(u64::from(mib) * 1024 * 1024 * 3 / 2);
        // Removed by the service before libbox sees the JSON; no secrets or inherited global env.
        c["lunaris_core_memory_mib"] = json!(mib);
    }
    Ok(c)
}
