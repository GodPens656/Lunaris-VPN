package dev.sever.vpn

import kotlin.math.max
import kotlin.math.roundToLong

/** Device-only controls; persisted separately from connection profiles. */
internal data class MobileSessionOptions(
    val showSpeed: Boolean = true,
    val holdWakeLock: Boolean = true,
    val bypassEnabled: Boolean = false,
    val packages: Set<String> = emptySet(),
    val guardOnFailure: Boolean = false,
) {
    fun bypassed(ownPackage: String, excludeOwn: Boolean): Set<String> = buildSet {
        if (bypassEnabled) addAll(normalizePackages(packages).filterNot { it == ownPackage })
        if (excludeOwn) add(ownPackage)
    }

    companion object {
        const val MAX_PACKAGES = 512
        private val appId = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")
        fun validPackage(value: String) = value.length <= 255 && appId.matches(value)
        fun normalizePackages(items: Iterable<String>): Set<String> =
            items.asSequence().map(String::trim).filter(::validPackage).distinct()
                .sorted().take(MAX_PACKAGES).toCollection(linkedSetOf())
    }
}

internal data class VpnRates(val up: Long, val down: Long) {
    fun label(): String = "↑ " + format(up) + "   ↓ " + format(down)
    private fun format(rate: Long): String {
        if (rate < 1024) return "$rate Б/с"
        val unit = when {
            rate < 1024L * 1024 -> 1024L to "КиБ/с"
            rate < 1024L * 1024 * 1024 -> 1024L * 1024 to "МиБ/с"
            else -> 1024L * 1024 * 1024 to "ГиБ/с"
        }
        val tenths = (rate.toDouble() * 10 / unit.first).roundToLong()
        return if (tenths < 100 && tenths % 10 != 0L)
            "${tenths / 10},${tenths % 10} ${unit.second}"
        else "${(rate.toDouble() / unit.first).roundToLong()} ${unit.second}"
    }
}

/** Only VPN-core byte counters are used, not total traffic on the phone. */
internal class MobileRateMeter {
    private var prevUp = 0L
    private var prevDown = 0L
    private var prevAt = -1L
    @Synchronized fun reset() { prevAt = -1L }
    @Synchronized fun sample(up: Long, down: Long, now: Long): VpnRates? {
        val deltaMs = now - prevAt
        val valid = prevAt >= 0 && deltaMs > 0 && up >= prevUp && down >= prevDown && up >= 0 && down >= 0
        val result = if (valid) VpnRates(((up - prevUp).toDouble() * 1000 / deltaMs).roundToLong(),
            ((down - prevDown).toDouble() * 1000 / deltaMs).roundToLong()) else null
        prevUp = up; prevDown = down; prevAt = max(now, -1L)
        return result
    }
}

/** Bounded, renewable partial wake lease. Stop gates any already queued heartbeat. */
internal class MobileWakeLease(
    private val now: () -> Long,
    private val held: () -> Boolean,
    private val acquire: (Long) -> Unit,
    private val release: () -> Unit,
) {
    private var enabled = false
    private var renewedAt = -1L
    @Synchronized fun start(requested: Boolean) {
        stop()
        enabled = requested
        tick()
    }
    @Synchronized fun tick() {
        if (!enabled) return
        val current = now()
        if (renewedAt < 0 || current - renewedAt >= 300_000L || !held()) {
            acquire(600_000L)
            renewedAt = current
        }
    }
    @Synchronized fun stop() {
        enabled = false
        renewedAt = -1L
        if (held()) release()
    }
}

internal fun shouldArmFailureGuard(enabled: Boolean, hasTunnel: Boolean, alreadyGuarded: Boolean,
                                   stopping: Boolean, probeOnly: Boolean): Boolean =
    enabled && !stopping && !probeOnly && (hasTunnel || alreadyGuarded)

/** The backend keeps normal connection errors for the user. An old guard error,
 * however, must never be shown as evidence of a current block after IPC loss,
 * service death, a manual release, or activity recreation. Retain the observation
 * in the UI process for exactly as long as that process's native engine. */
internal class MobileGuardStatus {
    private var sawGuard = false
    @Synchronized fun observed(next: Map<String, Any?>): Map<String, Any?> {
        val state = next["status"]
        if (next["failure_guard_active"] == true) sawGuard = true
        else if (state == "connected" || state == "connecting" || state == "error") sawGuard = false
        if (state == "disconnected" && sawGuard && next["error"] == null) {
            // A non-null neutral reason also clears the Rust UI's sticky connection error.
            return next + ("error" to "Аварийная блокировка больше не действует.")
        }
        return next
    }
    @Synchronized fun processGone(pendingStop: Boolean): Map<String, Any?>? = if (sawGuard)
        mapOf("status" to if (pendingStop) "disconnected" else "error",
            "error" to "Служба VPN остановлена. Аварийная блокировка больше не действует.",
            "failure_guard_active" to false, "site_proxy_port" to 0) else null
    @Synchronized fun timeout(previous: Map<String, Any?>): Map<String, Any?> = when {
        previous["failure_guard_active"] == true || (sawGuard && previous["status"] != "disconnected") ->
            mapOf("status" to "error", "error" to "Служба VPN не отвечает. Нельзя подтвердить, что трафик блокируется.",
                "site_proxy_port" to 0)
        previous["status"] == "error" -> previous
        else -> mapOf("status" to "error", "error" to "Служба VPN не отвечает. Не удалось проверить состояние подключения.",
            "site_proxy_port" to 0)
    }
}
