package dev.sever.vpn

/** Offline test of the foreground notification copy, including dismissal/restoration. */
fun main() {
    var count = 0
    fun verify(ok: Boolean) { count++; check(ok) { "Notification check #$count" } }
    val server = "🇫🇮 Хельсинки"
    val speed = "↑ 3 КиБ/с   ↓ 28 КиБ/с"
    val app = "Lunaris client"
    val first = vpnNoticeContent(server)
    val tick = vpnNoticeContent(server, rates = speed)
    verify(first == VpnNoticeContent(server, null))
    verify(tick == VpnNoticeContent(server, speed))
    verify(tick.title == first.title)
    verify(vpnNoticeContent("") == VpnNoticeContent(app, null))
    verify(vpnNoticeContent(" ", rates = speed) == VpnNoticeContent(app, speed))
    verify(vpnNoticeContent(server, "Подключается…") == VpnNoticeContent(app, "Подключается…: $server"))
    verify(vpnNoticeContent("", "Подключается…") == VpnNoticeContent(app, "Подключается…"))
    verify(vpnNoticeContent(server, "Трафик заблокирован", speed) ==
        VpnNoticeContent(app, "Трафик заблокирован: $server"))
    val posted = mutableListOf<VpnNoticeContent>()
    val notices = VpnNotificationKeeper<VpnNoticeContent>({ posted.add(it) }, { false }, { 0L })
    notices.start()
    notices.update(first)
    notices.update(tick)
    notices.restore()
    verify(posted == listOf(first, tick, tick))
    notices.update(first)
    notices.checkVisibility()
    verify(posted.takeLast(2) == listOf(first, first))
    notices.stop()
    notices.restore()
    verify(posted.size == 5)
    println("VPN notification checks passed: $count")
}
