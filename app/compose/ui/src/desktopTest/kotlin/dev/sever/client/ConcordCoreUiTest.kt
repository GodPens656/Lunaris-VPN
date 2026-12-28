package dev.sever.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Drives the public model commands with a memory-only host. No networking, app settings or VPN. */
class ConcordCoreUiTest {
    private class Native(var phase: String = "not_installed", var core: String = "mihomo", var automatic: Boolean = false) : Client {
        var supported = true
        var offer = true
        var malformedInstall = false
        var instant = false
        var starts = 0
        var cancels = 0
        val writes = mutableListOf<JsonObject>()
        fun data(): JsonObject = buildJsonObject {
            put("status", "disconnected")
            put("automatic_core", automatic)
            putJsonObject("settings") { put("mode", "proxy"); put("core", core) }
            if (offer) putJsonObject("concord_install") {
                put("status", phase)
                put("version", "0.1.1")
                put("supported", supported)
                put("received", if (phase == "downloading") 12 else 0)
                put("total", 100)
                if (phase == "error") put("error", "Проверка файла не прошла.")
                if (!supported) put("reason", "Эта архитектура не поддерживается.")
            }
        }
        override suspend fun start() = data()
        override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
            "snapshot" -> data()
            "install_concord" -> {
                assertTrue(args.isEmpty()); starts++
                if (malformedInstall) JsonNull else {
                    phase = if (instant) "installed" else "downloading"; data()
                }
            }
            "cancel_concord" -> { assertTrue(args.isEmpty()); cancels++; phase = "not_installed"; data() }
            "settings" -> {
                writes.add(args)
                args.text("core")?.let { check(it != "concord" || phase == "installed"); core = it; automatic = false }
                if ("automatic_core" in args) automatic = args.flag("automatic_core")
                data()
            }
            "toggle" -> error("Choosing a core must not start a VPN session")
            else -> JsonNull
        }
    }

    private fun fixture(native: Native = Native(), block: suspend (LunarisModel, Native) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val model = LunarisModel(native, scope)
        val polling = scope.launch(start = CoroutineStart.UNDISPATCHED) { model.poll { 88_000L } }
        try { withTimeout(12_000) { block(model, native) } } finally { polling.cancelAndJoin(); scope.cancel() }
    }

    private suspend fun until(predicate: () -> Boolean) = withTimeout(5_000) {
        while (!predicate()) delay(4)
    }
    private fun LunarisModel.phase() = snapshot!!.concordTransfer()?.phase

    @Test fun explicitChoiceInstallsOnceThenSelectsOnlyAVerifiedInstalledCore() = fixture { model, native ->
        assertEquals(ConcordPhase.Missing, model.phase()); assertEquals(0, native.starts)
        model.chooseConcord(); model.chooseConcord()
        until { model.phase() == ConcordPhase.Downloading }
        assertEquals("mihomo", model.settings.text("core")); assertEquals(1, native.starts)
        assertTrue(native.writes.isEmpty()); assertFalse(model.canResetSettings)
        native.phase = "installed"
        until { native.core == "concord" }
        assertEquals(listOf(arg("core", "concord")), native.writes)
        model.chooseConcord(); until { native.writes.size == 2 }
        assertEquals(1, native.starts)
    }

    @Test fun failedDownloadAndCancellationKeepTheOldCoreAndCanBeRetried() = fixture { model, native ->
        model.chooseConcord(); until { model.phase() == ConcordPhase.Downloading }
        native.phase = "error"; until { model.phase() == ConcordPhase.Failed }
        assertEquals("mihomo", model.settings.text("core")); assertTrue(native.writes.isEmpty())
        assertEquals("Проверка файла не прошла.", model.snapshot!!.concordTransfer()!!.message)
        model.chooseConcord(); until { model.phase() == ConcordPhase.Downloading }
        model.cancelConcord(); model.cancelConcord(); until { model.phase() == ConcordPhase.Missing }
        assertEquals(1, native.cancels); assertTrue(native.writes.isEmpty())
        // Even a native completion racing late with cancellation cannot pick the core.
        native.phase = "installed"; until { model.phase() == ConcordPhase.Installed }
        assertEquals("mihomo", native.core)
        native.phase = "not_installed"; until { model.phase() == ConcordPhase.Missing }
        model.chooseConcord(); until { model.phase() == ConcordPhase.Downloading }
        native.phase = "installed"; until { native.core == "concord" }
        assertEquals(3, native.starts)
    }

    @Test fun newerManualChoiceOrLeavingSettingsDisarmsLateCompletion() {
        for (manual in listOf(true, false)) fixture { model, native ->
            model.chooseConcord(); until { model.phase() == ConcordPhase.Downloading }
            if (manual) {
                model.save("automatic_core", JsonPrimitive(true))
                until { native.automatic }
            } else model.leaveConcordSettings()
            native.phase = "installed"; until { model.phase() == ConcordPhase.Installed }
            assertEquals("mihomo", native.core); assertEquals(manual, native.automatic)
            assertFalse(native.writes.any { it.text("core") == "concord" })
        }
    }

    @Test fun noImplicitInstallationOrSelectionOnStartAndOldBackendsFailClosed() {
        for (starting in listOf("not_installed", "installed", "downloading", "unknown")) {
            fixture(Native(starting, automatic = true)) { model, native ->
                yield()
                if (starting == "unknown") { model.chooseConcord(); yield() }
                assertEquals(0, native.starts); assertTrue(native.writes.isEmpty())
                assertEquals("mihomo", model.settings.text("core")); assertTrue(model.settings.flag("automatic_core"))
            }
        }
        for (offer in listOf(true, false)) fixture(Native().also { it.offer = offer; it.supported = false }) { model, native ->
            model.chooseConcord(); yield(); assertEquals(0, native.starts); assertTrue(native.writes.isEmpty())
            assertFalse(model.notice.isNullOrBlank())
        }
    }

    @Test fun malformedNativeResultDoesNotSelectAndInstantVerifiedInstallIsHandled() = fixture { model, native ->
        native.malformedInstall = true
        model.chooseConcord()
        until { model.concordRequestError != null }
        assertEquals("mihomo", native.core); assertTrue(native.writes.isEmpty())
        native.malformedInstall = false; native.instant = true
        model.chooseConcord(); until { native.core == "concord" }
        assertNull(model.concordRequestError); assertEquals(2, native.starts)
    }
}