//! Select the VPN server's route before the service installs its default route.
//! In particular a fresh QUIC socket must not re-enter the local SOCKS bridge.
use crate::models::Profile;
use serde_json::{json, Value};
use std::net::{IpAddr, SocketAddr};
use windows_sys::Win32::NetworkManagement::IpHelper::{
    ConvertInterfaceIndexToLuid, ConvertInterfaceLuidToAlias, GetBestInterfaceEx,
};

/// Distinguish different networks on one Wi-Fi adapter without reading the SSID.
/// Only keep an in-memory comparison token. Ignore VPN tunnels and offline adapters.
pub(super) fn network_id() -> Option<u64> {
    use std::hash::{DefaultHasher, Hash, Hasher};
    use windows_sys::Win32::{
        Foundation::ERROR_BUFFER_OVERFLOW,
        NetworkManagement::{IpHelper::*, Ndis::IfOperStatusUp},
    };

    let mut bytes = 15 * 1024u32;
    for _ in 0..3 {
        // The API returns a linked list inside this aligned, caller-owned buffer.
        let mut buffer = vec![0u64; (bytes as usize).div_ceil(8)];
        let mut current = buffer.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>();
        // SAFETY: the buffer lives through traversal and is never resized while in use.
        unsafe {
            match GetAdaptersAddresses(0, GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_DNS_SERVER,
                std::ptr::null(), current, &mut bytes) {
                ERROR_BUFFER_OVERFLOW => continue,
                0 => (),
                _ => return None,
            }
            let mut best = None;
            while let Some(adapter) = current.as_ref() {
                current = adapter.Next;
                if adapter.OperStatus != IfOperStatusUp || adapter.FirstGatewayAddress.is_null()
                    || !matches!(adapter.IfType, IF_TYPE_ETHERNET_CSMACD | IF_TYPE_IEEE80211 | IF_TYPE_WWANPP | IF_TYPE_WWANPP2)
                {
                    continue;
                }
                let guid = adapter.NetworkGuid;
                let mut id = DefaultHasher::new();
                (adapter.Luid.Value, guid.data1, guid.data2, guid.data3, guid.data4).hash(&mut id);
                let candidate = (adapter.Ipv4Metric.min(adapter.Ipv6Metric), id.finish());
                best = Some(best.map_or(candidate, |old| std::cmp::min(old, candidate)));
            }
            return best.map(|(_, id)| id);
        }
    }
    None
}

pub(super) fn interface_for(ip: IpAddr) -> Option<String> {
    let dst = socket2::SockAddr::from(SocketAddr::new(ip, 0));
    let mut index = 0;
    let mut alias = [0u16; 257];
    // SAFETY: SockAddr owns a correctly aligned IPv4 or IPv6 sockaddr. Windows
    // writes to the supplied buffers synchronously, with the alias size in WCHARs.
    unsafe {
        let mut luid = std::mem::zeroed();
        if GetBestInterfaceEx(dst.as_ptr().cast(), &mut index) != 0
            || ConvertInterfaceIndexToLuid(index, &mut luid) != 0
            || ConvertInterfaceLuidToAlias(&luid, alias.as_mut_ptr(), alias.len()) != 0
        {
            return None;
        }
    }
    let end = alias.iter().position(|&c| c == 0)?;
    String::from_utf16(&alias[..end]).ok()
}

fn select(
    server: &str,
    hosts: &Value,
    lookup: impl Fn(IpAddr) -> Option<String>,
) -> Option<String> {
    let literal = server.parse::<IpAddr>().ok();
    let resolved = hosts[server]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|v| v.as_str()?.parse().ok());
    let mut routes = literal
        .into_iter()
        .chain(resolved)
        .filter(|ip| !ip.is_loopback() && !ip.is_unspecified())
        .filter_map(lookup);
    let name = routes.next()?;
    // A single interface cannot describe split IPv4/IPv6 paths. Retain the
    // service's existing process routing in that case, or during TUN teardown.
    if name.is_empty() || name.eq_ignore_ascii_case("LunarisVPN") || !routes.all(|n| n == name) {
        return None;
    }
    Some(name)
}

// Only Windows TUN supplies the bootstrap map (empty for literal addresses).
// Never bind the local SOCKS leg, DNS rules or ordinary proxy sessions.
pub(super) fn bind(config: &mut Value, profile: &Profile, hosts: Option<&Value>) {
    let Some(hosts) = hosts else { return };
    let Some(server) = profile.outbound["server"].as_str() else {
        return;
    };
    let Some(interface) = select(server, hosts, interface_for) else {
        return;
    };
    bind_remote(config, &interface);
}

pub(super) fn bind_remote(config: &mut Value, interface: &str) {
    if config["proxies"][0]["name"] == "proxy" {
        config["proxies"][0]["interface-name"] = json!(interface);
    } else if config["outbounds"][0]["tag"] == "proxy" {
        let remote = &mut config["outbounds"][0];
        if remote["protocol"].is_string() {
            remote["streamSettings"]["sockopt"]["interface"] = json!(interface);
        } else if remote["type"] != "socks" {
            remote["bind_interface"] = json!(interface);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pre_tun_route_uses_bootstrap_answers_without_another_dns_query() {
        let hosts = json!({"vpn.test":["192.0.2.1","2001:db8::1"]});
        let ethernet = |_| Some("Ethernet 2".to_owned());
        assert_eq!(
            select("vpn.test", &hosts, ethernet).as_deref(),
            Some("Ethernet 2")
        );
        assert_eq!(
            select("192.0.2.1", &json!({}), ethernet).as_deref(),
            Some("Ethernet 2")
        );
        assert_eq!(select("127.0.0.1", &hosts, ethernet), None);
        assert_eq!(
            select("vpn.test", &hosts, |_| Some("LunarisVPN".into())),
            None
        );
        assert_eq!(
            select("vpn.test", &hosts, |ip| Some(ip.is_ipv4().to_string())),
            None
        );
        assert_eq!(select("missing.test", &hosts, ethernet), None);
    }

    #[test]
    fn only_the_remote_transport_is_bound() {
        let mut local = json!({"outbounds":[{"type":"socks","tag":"proxy","server":"127.0.0.1"}]});
        let before = local.clone();
        bind_remote(&mut local, "Ethernet");
        assert_eq!(local, before);
        let mut hy2 = json!({"outbounds":[{"type":"hysteria2","tag":"proxy"},{"type":"direct"}]});
        bind_remote(&mut hy2, "Ethernet");
        assert_eq!(hy2["outbounds"][0]["bind_interface"], "Ethernet");
        assert_eq!(hy2["outbounds"][1], json!({"type":"direct"}));
        let mut xray = json!({"outbounds":[{"protocol":"vless","tag":"proxy"}]});
        bind_remote(&mut xray, "Wi-Fi");
        assert_eq!(
            xray["outbounds"][0]["streamSettings"]["sockopt"]["interface"],
            "Wi-Fi"
        );
        let mut mihomo = json!({"proxies":[{"name":"proxy"}]});
        bind_remote(&mut mihomo, "Wi-Fi");
        assert_eq!(mihomo["proxies"][0]["interface-name"], "Wi-Fi");
    }
}
