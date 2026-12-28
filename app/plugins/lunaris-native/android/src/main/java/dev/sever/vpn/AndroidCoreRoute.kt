package dev.sever.vpn

import org.json.JSONObject

/** All markers belong to one effective Rust configuration. They are never inferred from
 * manually saved UI transport preferences and never imply a fallback to a different engine. */
internal enum class AndroidCoreRoute(val process: String) {
    NATIVE("sing-box"), XRAY("sing-box"), QWDTT("sing-box"), BATCH("sing-box"), MIHOMO("mihomo"), CONCORD("concord")
}
internal fun androidCoreRoute(doc: JSONObject): AndroidCoreRoute {
    val alternatives = listOf(
        "sever_concord" to AndroidCoreRoute.CONCORD,
        "sever_mihomo" to AndroidCoreRoute.MIHOMO,
        "sever_xray" to AndroidCoreRoute.XRAY,
        "sever_qwdtt" to AndroidCoreRoute.QWDTT,
        "sever_probe_sidecars" to AndroidCoreRoute.BATCH,
    ).filter { doc.has(it.first) }
    require(alternatives.size <= 1) { "Конфигурация содержит несколько несовместимых ядер." }
    val chosen = alternatives.singleOrNull() ?: return AndroidCoreRoute.NATIVE
    if (chosen.second == AndroidCoreRoute.BATCH) doc.getJSONArray(chosen.first)
    else doc.getJSONObject(chosen.first)
    return chosen.second
}
internal fun coreProcessId(doc: JSONObject) = androidCoreRoute(doc).process

/** Prepare one generated, authenticated Xray sidecar for either CONNECT or an isolated probe.
 * A malformed requested sidecar is an error, not an instruction to start only libbox.
 * The remote outbound and all of its transport fields (TLS/fragment/MUX) are retained verbatim.
 * Only the two ends of the authenticated local SOCKS link receive the assigned port. */
internal fun bindXrayLoopback(doc: JSONObject, port: Int): JSONObject? {
    if (androidCoreRoute(doc) != AndroidCoreRoute.XRAY) return null
    require(port in 1..65535)
    val xray = doc.getJSONObject("sever_xray")
    val local = doc.getJSONArray("outbounds").getJSONObject(0)
    val inbounds = xray.getJSONArray("inbounds")
    val inbound = inbounds.getJSONObject(0)
    val auth = inbound.getJSONObject("settings")
    val accounts = auth.getJSONArray("accounts")
    val account = accounts.getJSONObject(0)
    val remote = xray.getJSONArray("outbounds").getJSONObject(0)
    check(inbounds.length() == 1 && inbound.getString("tag") == "sever-sidecar")
    check(local.getString("tag") == "proxy" && local.getString("type") == "socks" &&
        local.getString("server") == "127.0.0.1" && local.getString("version") == "5")
    check(inbound.getString("listen") == "127.0.0.1" && inbound.getString("protocol") == "socks")
    check(auth.getString("auth") == "password" && accounts.length() == 1 &&
        local.getString("username") == account.getString("user") &&
        local.getString("password").isNotEmpty() && local.getString("password") == account.getString("pass"))
    check(remote.getString("tag") == "proxy" && remote.getString("protocol") in setOf("vless", "trojan"))
    inbound.put("port", port)
    local.put("server_port", port)
    doc.remove("sever_xray")
    return xray
}
