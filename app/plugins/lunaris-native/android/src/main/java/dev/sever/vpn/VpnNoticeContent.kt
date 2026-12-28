package dev.sever.vpn

internal data class VpnNoticeContent(val title: String, val body: String?)

/** The server is the title while connected, even before the first speed sample arrives. */
internal fun vpnNoticeContent(serverName: String, status: String? = null, rates: String? = null): VpnNoticeContent {
    val app = "Lunaris client"
    val server = serverName.takeIf { it.isNotBlank() }
    return if (status == null) VpnNoticeContent(server ?: app, rates)
    else VpnNoticeContent(app, if (server == null) status else "$status: $server")
}
