package dev.sever.vpn

/**
 * One logical connection generation in the UI process, shared across Activity recreation.
 * An accepted CONNECT is tagged by the service with that exact token. Never trust a cached
 * same-core connected snapshot from an earlier attempt (including a late Binder message).
 * This is only IPC correlation; token is random and carries no profile or device information.
 * No disk state is needed: a new UI process may observe an already-running VPN normally.
 */
internal class MobileConnectionAttempt(private val nowNanos: () -> Long = System::nanoTime) {
    private var expected: String? = null
    private var retired = false
    private var admitted = false
    private var sentAt = 0L

    @Synchronized fun begin(id: String, previous: Map<String, Any?>): Map<String, Any?> {
        require(id.isNotBlank())
        expected = id
        retired = false
        admitted = false
        sentAt = nowNanos()
        return buildMap {
            put("status", "connecting")
            put("site_proxy_port", 0)
            put("site_proxy_session", 0L)
            if (previous["failure_guard_active"] == true) put("failure_guard_active", true)
        }
    }

    @Synchronized fun accept(id: String?, status: String?): Boolean {
        val current = expected
        if (current == null) {
            // Reopening the UI while the foreground service is still running.
            if (id != null && status != "disconnected") {
                expected = id
                admitted = true
            }
            return true
        }
        // Once the attempt is retired, queued successes from that session must never revive it.
        // A newly rebound idle service has no token; its disconnected status is legitimate.
        if (retired) return status == "disconnected" && (id == null || id == current)
        // A live service retains its token even after STOP. Only a new service
        // instance can report idle without the token after an admitted start.
        // Before admission, binding can race delivery of the CONNECT intent.
        if (admitted && id == null && status == "disconnected") {
            retired = true
            return true
        }
        if (id != current) {
            // A service may die before it acknowledges CONNECT, or reject it
            // during cleanup. After the bind grace period allow an idle reply
            // so the user can retry. A delayed *matching* start is still valid.
            return !admitted && nowNanos() - sentAt >= 5_000_000_000L &&
                (status == "disconnected" || status == "error")
        }
        admitted = true
        if (status == "disconnected") retired = true
        return true
    }

    @Synchronized fun retire() { if (expected != null) retired = true }

    companion object { const val EXTRA = "lunaris_connection_attempt" }
}

/** Only a service reply can authorise a new CONNECT. A timeout is not idle. */
internal fun canStartVpn(state: Map<String, Any?>?): Boolean =
    state != null && (state["status"] == "disconnected" || state["status"] == "error") &&
        state["can_start"] == true

internal fun MobileGuardStatus.reconcile(
    previous: Map<String, Any?>, fresh: Map<String, Any?>, stopping: Boolean,
): Map<String, Any?> {
    val idleAfterRestart = fresh["status"] == "disconnected" && fresh[MobileConnectionAttempt.EXTRA] == null
    if (idleAfterRestart && !stopping && (previous["status"] == "connecting" || previous["status"] == "connected")) {
        return fresh + (processGone(false) ?: mapOf("status" to "error", "site_proxy_port" to 0,
            "error" to "Служба VPN остановлена. Подключитесь снова."))
    }
    return observed(fresh)
}
