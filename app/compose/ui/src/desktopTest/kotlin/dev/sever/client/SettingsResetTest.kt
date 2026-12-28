package dev.sever.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Only in-memory settings and a fake native client. Do not touch the user's live state. */
class SettingsResetTest {
    private fun state(status: String = "disconnected", cloudflare: Boolean = true) = buildJsonObject {
        put("status", status)
        putJsonObject("settings") { put("cloudflare_dns", cloudflare) }
        putJsonArray("profiles") { add("example-profile") }
        putJsonArray("subscriptions") { add("example-subscription") }
    }

    private class Mobile : MobileVpnControls {
        var current = MobileVpnSettings(false, false, true, setOf("com.test.local"), true)
        var writes = 0
        var fail = false
        override fun read() = current
        override fun save(value: MobileVpnSettings) {
            writes++
            if (fail) error("test write error")
            current = value
        }
        override fun releaseBlocker(): Unit = error("Reset must never release the Android guard")
        override suspend fun apps(): List<LaunchableVpnApp> = error("No app scan should occur")
    }

    private class Platform : AppPlatform {
        override val desktop = false
        override val mobileVpnControls = Mobile()
        var saved = Appearance(theme = "amoled", font = "serif", liteMode = !buildEditionIsLite).encode()
        var appearanceWrites = 0
        var failAppearance = false
        override fun readAppearance() = saved
        override fun saveAppearance(value: String) {
            appearanceWrites++
            if (!failAppearance) saved = value // simulate desktop best-effort I/O failure
        }
        override fun copySubscriptionLink(link: String) = Unit
        override fun dateTime(epochSeconds: Double) = ""
    }

    private inner class Native : Client {
        var current = state()
        val writes = mutableListOf<String>()
        val resetEntered = CompletableDeferred<Unit>()
        var returnReset: suspend () -> JsonElement = { state(cloudflare = false).also { current = it } }
        override suspend fun start() = current
        override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
            "snapshot" -> current
            "settings" -> {
                writes += args.keys.single()
                if ("invalid" in args) error("Тест: неверное значение")
                current
            }
            "reset_settings" -> {
                assertTrue(args.isEmpty()); writes += "reset"; resetEntered.complete(Unit); returnReset()
            }
            "toggle" -> error("Reset cannot open or stop a live connection")
            else -> JsonNull
        }
    }

    private fun fixture(block: suspend (LunarisModel, Native, Platform) -> Unit) = runBlocking {
        val native = Native()
        val model = LunarisModel(native, this)
        val polling = launch(start = CoroutineStart.UNDISPATCHED) { model.poll { 88_000L } }
        try { withTimeout(7_000) { block(model, native, Platform()) } } finally { polling.cancelAndJoin() }
    }

    @Test fun freshLiteIsVioletButUserSelectedThemesWin() {
        assertEquals("glass", defaultTheme(true))
        assertEquals("material", defaultTheme(false))
        for (encoded in listOf(null, "{}", "bad json")) {
            assertEquals(defaultTheme(buildEditionIsLite), Appearance.decode(encoded).theme)
        }
        for (theme in listOf("amoled", "glass", "material")) {
            val imported = Appearance.decode("""{"theme":"$theme","lite_mode":false}""")
            assertEquals(theme, imported.theme)
            assertFalse(imported.liteMode)
            assertEquals(imported, Appearance.decode(imported.encode()))
        }
    }

    @Test fun onlyIdleWithoutAnActiveConnectionOrGuardCanReset() {
        assertTrue(state().allowsSettingsReset())
        assertTrue(state("error").allowsSettingsReset())
        for (phase in listOf("connecting", "connected", "disconnecting", "blocked", "unknown"))
            assertFalse(state(phase).allowsSettingsReset())
        for (key in listOf("core_selecting", "auto_selecting", "measuring"))
            assertFalse(JsonObject(state() + (key to JsonPrimitive(true))).allowsSettingsReset())
        assertFalse(JsonObject(state("error") + ("active" to JsonPrimitive("p"))).allowsSettingsReset())
        assertFalse(JsonObject(state("error") + ("connection_error_code" to JsonPrimitive("traffic_blocked"))).allowsSettingsReset())
    }

    @Test fun pendingSavesFinishFirstAndOnlyConfirmedResetTouchesLocalPreferences() = fixture { model, native, platform ->
        model.save("invalid", JsonPrimitive("bad"), debounce = true)
        while (model.settingsErrors.isEmpty()) delay(5)
        val allowCommit = CompletableDeferred<Unit>()
        native.returnReset = { allowCommit.await(); state(cloudflare = false).also { native.current = it } }
        model.save("before-reset", JsonPrimitive(123), debounce = true)
        var applied: Appearance? = null
        var completions = 0
        fun reset() = model.resetSettings({ restoreLocalDefaults(platform) { applied = it } }, { completions++ })
        reset(); reset()
        model.save("after-reset-began", JsonPrimitive(7))
        model.toggleConnection()
        native.resetEntered.await()
        assertTrue(model.resetPending)
        assertFalse(model.canResetSettings)
        assertEquals(listOf("invalid", "before-reset", "reset"), native.writes)
        assertNull(applied); assertEquals(0, platform.appearanceWrites); assertEquals(0, platform.mobileVpnControls.writes)
        allowCommit.complete(Unit)
        while (model.resetPending) delay(5)
        assertEquals(1, completions); assertEquals(Appearance(), applied)
        assertEquals(Appearance(), Appearance.decode(platform.saved))
        assertEquals(MobileVpnSettings(), platform.mobileVpnControls.read())
        assertTrue(model.connectionValues.isEmpty()); assertTrue(model.settingsErrors.isEmpty())
        assertFalse(model.settings.flag("cloudflare_dns")); assertEquals(1, model.settingsGeneration)
        assertEquals(listOf("example-subscription"), model.snapshot!!.strings("subscriptions"))
        assertEquals(listOf("example-profile"), model.snapshot!!.strings("profiles"))
        assertNull(model.resetError); assertEquals("Настройки сброшены.", model.notice)
    }

    @Test fun rejectionAndMalformedResponsesNeverTouchAppearanceOrMobilePrefs() = fixture { model, native, platform ->
        var completed = false
        val before = platform.saved
        for (response in listOf<suspend () -> JsonElement>(
            { error("Сначала отключите VPN.") }, { json("settings" to JsonPrimitive("invalid")) },
            { JsonNull }, { json("settings" to json()) }
        )) {
            native.returnReset = response
            model.resetSettings({ restoreLocalDefaults(platform) { error("Not committed") } }, { completed = true })
            while (model.resetPending) delay(5)
            assertTrue(model.resetError?.isNotEmpty() == true)
            assertTrue(model.canResetSettings)
        }
        assertFalse(completed); assertEquals(before, platform.saved)
        assertEquals(0, platform.appearanceWrites); assertEquals(0, platform.mobileVpnControls.writes)
        assertEquals(0, model.settingsGeneration); assertTrue(model.settings.flag("cloudflare_dns"))
    }

    @Test fun localWriteFailureDoesNotBecomeAFalseSuccessOrRollBackTheAcceptedBackend() = fixture { model, _, platform ->
        platform.failAppearance = true
        var applied = false
        var completed = false
        model.resetSettings({ restoreLocalDefaults(platform) { applied = true } }, { completed = true })
        while (model.resetPending) delay(5)
        assertTrue(completed); assertFalse(applied); assertFalse(model.settings.flag("cloudflare_dns"))
        assertEquals(MobileVpnSettings(), platform.mobileVpnControls.read())
        assertTrue(model.notice.orEmpty().contains("Не удалось восстановить: оформление"))

        platform.failAppearance = false
        platform.mobileVpnControls.fail = true
        model.resetSettings({ restoreLocalDefaults(platform) { applied = true } }, {})
        while (model.resetPending) delay(5)
        assertTrue(applied); assertTrue(model.notice.orEmpty().contains("Не удалось восстановить: настройки Android"))
    }
}
