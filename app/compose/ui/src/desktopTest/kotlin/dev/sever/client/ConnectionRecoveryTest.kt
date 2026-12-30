package dev.sever.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ConnectionRecoveryTest {
    private val now = 100_000L
    private fun state(code: String = "timeout", status: String = "error", automatic: Boolean = false,
                      source: String = "all", selectedSource: String = "s1", expire: Long = 95,
                      platform: String = "android") = buildJsonObject {
        put("status", status); put("connection_error_code", code)
        put("version", "1.2.0"); put("platform", platform); put("server_source", source)
        put("selected", "p1"); put("error", "https://private.example/secret")
        put("automatic_core", automatic)
        putJsonObject("settings") {
            put("mode", "tun"); put("core", "sing-box-only"); put("auto_server", automatic)
            put("api_port", 8962); put("core_path", "C:/username/private")
        }
        putJsonObject("cores") { put("sing-box", "1.14.10"); put("mihomo", "1.19.36"); put("xray", "26.12.22") }
        putJsonArray("profiles") { add(buildJsonObject {
            put("key", "p1"); put("source_id", selectedSource); put("name", "private-profile")
        }) }
        putJsonArray("subscriptions") { add(buildJsonObject {
            put("id", "s1"); put("kind", "http"); putJsonObject("userinfo") { put("expire", expire) }
            put("name", "private-subscription")
        }) }
        putJsonArray("logs") { add("a-private-log") }
    }

    @Test fun connectionErrorsExplainTheNextStepInBothModes() {
        for ((code, step) in mapOf("https_failed" to RecoveryStep.Servers,
            "device_settings" to RecoveryStep.Retry, "system_proxy" to RecoveryStep.Retry, "port_busy" to RecoveryStep.Settings)) {
            val recovery = assertNotNull(connectionRecovery(state(code), now))
            assertEquals(step, recovery.step)
            assertEquals(liteConnectionFailure(code), recovery.message)
            assertNotEquals(liteConnectionFailure(null), recovery.message)
        }
    }

    @Test fun actionsAreSpecificAndDoNotInventExpiryOrOverrideProtection() {
        assertNull(connectionRecovery(state(status = "connected"), now))
        assertEquals(RecoveryStep.UpdateSubscription, connectionRecovery(state(), now)?.step)
        assertEquals("s1", connectionRecovery(state(), now)?.updateSource)
        assertEquals(RecoveryStep.Retry, connectionRecovery(state(automatic = true), now)?.step)
        assertEquals("s1", connectionRecovery(state(automatic = true, source = "s1"), now)?.updateSource)
        val ambiguous = connectionRecovery(state(automatic = true, source = "all"), now)
        assertNull(ambiguous?.updateSource); assertFalse(ambiguous!!.message.contains("истёк"))
        assertNull(connectionRecovery(state(selectedSource = "manual"), now)?.updateSource)
        val local = JsonObject(state(source = "s1") + ("profiles" to buildJsonArray {
            add(buildJsonObject { put("key", "p1"); put("source_id", JsonNull) })
        }))
        assertNull(connectionRecovery(local, now)?.updateSource)
        assertNull(connectionRecovery(state(expire = 0), now)?.updateSource)
        assertNull(connectionRecovery(state(expire = 110), now)?.updateSource)
        val permission = connectionRecovery(state("permission_denied"), now)!!
        assertEquals(RecoveryStep.Permission, permission.step); assertNull(permission.updateSource)
        assertEquals(RecoveryStep.Service, connectionRecovery(state("service_incompatible", platform = "windows"), now)?.step)
        assertEquals(RecoveryStep.Retry, connectionRecovery(state("traffic_blocked"), now)?.step)
        assertNull(connectionRecovery(state("traffic_blocked"), now)?.updateSource)
        assertEquals(RecoveryStep.Settings, connectionRecovery(state("requires_hybrid"), now)?.step)
        assertEquals(RecoveryStep.Servers, connectionRecovery(state("all_cores_failed", expire = 110), now)?.step)
        val empty = buildJsonObject { put("status", "error"); put("connection_error_code", "no_servers") }
        assertEquals(RecoveryStep.Import, connectionRecovery(empty, now)?.step)
        assertEquals(RecoveryStep.Retry, connectionRecovery(state("unknown", expire = 110), now)?.step)
    }

    @Test fun reportTracksOnlyObservedAllowlistedStagesAndKeepsLastAttempt() {
        val tracker = ConnectionAttemptTracker()
        val disconnected = state(status = "disconnected")
        tracker.observe(null, disconnected)
        assertNull(tracker.last)
        tracker.begin(disconnected)
        val connecting = JsonObject(state(status = "connecting", automatic = true) + mapOf(
            "core_selecting" to JsonPrimitive(true), "automatic_core_stage" to JsonPrimitive("Проверяем sing-box…")))
        val second = JsonObject(connecting + ("automatic_core_stage" to JsonPrimitive("Проверяем Mihomo с MUX…")))
        tracker.observe(disconnected, connecting); tracker.observe(connecting, connecting); tracker.observe(connecting, second)
        val attack = JsonObject(second + ("automatic_core_stage" to JsonPrimitive("secret-stage: http://private.example")))
        tracker.observe(second, attack)
        val failure = state(code = "permission_denied", automatic = true)
        tracker.observe(attack, failure)
        val report = tracker.last!!.text()
        assertTrue(report.contains("Подбор ядра: sing-box")); assertTrue(report.contains("Подбор ядра: Mihomo + MUX"))
        assertEquals(1, Regex("Подбор ядра: sing-box").findAll(report).count())
        assertTrue(report.contains("permission_denied")); assertTrue(report.contains("1.14.10"))
        listOf("private.example", "private-profile", "private-subscription", "username", "a-private-log", "secret-stage", "8962").forEach {
            assertFalse(report.contains(it), it)
        }
        tracker.observe(failure, JsonObject(failure + ("settings" to buildJsonObject { put("mode", "proxy") })))
        assertEquals(report, tracker.last!!.text()) // settings changes do not rewrite history
    }

    @Test fun rejectUnexpectedVersionsCodesAndFields() {
        val tracker = ConnectionAttemptTracker()
        tracker.observe(null, JsonObject(state("vless://secret-id", platform = "evil-os") + mapOf(
            "version" to JsonPrimitive("version/secret"), "cores" to buildJsonObject { put("sing-box", "address.example") }
        )))
        val report = tracker.last!!.text()
        assertTrue(report.contains("unknown"))
        listOf("vless:", "secret-id", "evil-os", "version/secret", "address.example").forEach { assertFalse(it in report) }
    }

    @Test fun retryWithChangedStateDoesNotToggleOrRepeatUntilUserClicks() = runBlocking {
        var current = state("permission_denied")
        val commands = mutableListOf<String>()
        val fake = object : Client {
            override suspend fun start() = current
            override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
                "snapshot" -> current
                "connect", "disconnect", "toggle" -> { commands += method; current }
                else -> JsonNull
            }
        }
        val model = LunarisModel(fake, this)
        val polling = launch(start = CoroutineStart.UNDISPATCHED) { model.poll { now } }
        try {
            withTimeout(3_000) {
                while (model.snapshot == null) yield()
                current = state(status = "connected")
                model.retryConnection("permission_denied")
                while (model.togglePending) yield()
                assertEquals(emptyList(), commands)
                current = state("timeout")
                while (model.snapshot?.text("status") != "error") delay(50)
                model.retryConnection("timeout")
                while (model.togglePending) yield()
                assertEquals(listOf("connect"), commands)
                delay(500)
                assertEquals(listOf("connect"), commands)
            }
        } finally { polling.cancelAndJoin() }
    }
}
