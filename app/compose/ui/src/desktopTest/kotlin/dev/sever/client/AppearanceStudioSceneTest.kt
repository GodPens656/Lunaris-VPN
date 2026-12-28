package dev.sever.client

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.AnnotatedString
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import kotlin.test.*

/** Goes through the real Standard/Lite header and outer modal. Native client, preferences and
 * atlas are in-memory fixtures. Opening or editing appearance must not touch the live VPN. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class AppearanceStudioSceneTest {
    private class Store(initial: Appearance) {
        var encoded = initial.encode()
        var writes = 0
        val look get() = Appearance.decode(encoded)
    }
    private class Screen(
        val width: Int, val height: Int, val desktop: Boolean, val store: Store,
        val systemDark: Boolean = true, val connected: Boolean = false, val launchSettings: Boolean = false, val trayEnabled: Boolean = false,
    ) : AutoCloseable {
        private val size = IntSize(width, height)
        private val surface = Surface.makeRasterN32Premul(width, height)
        private val owners = mutableListOf<SemanticsOwner>()
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo { override val containerSize = size }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        private val scene = CanvasLayersComposeScene(size = size, platformContext = context,
            coroutineContext = Dispatchers.Unconfined + object : MotionDurationScale { override val scaleFactor = 0f })
        private var stamp = 1_000_000_000L
        val actions = mutableListOf<String>()
        val transfers = mutableListOf<Boolean>()
        var mobileWrites = 0
        val data = buildJsonObject {
            put("version", "1.2.0"); put("status", if (connected) "connected" else "disconnected")
            put("selected", "se"); if (connected) put("active", "se")
            putJsonObject("settings") { put("core", "mihomo"); put("latency_method", "proxy"); put("mode", "proxy"); put("minimize_to_tray", trayEnabled) }
            putJsonArray("profiles") { add(buildJsonObject { put("key", "se"); put("protocol", "vless"); put("name", "🇸🇪 Стокгольм") }) }
        }
        private val native = object : Client {
            override suspend fun start() = data
            override suspend fun request(method: String, args: JsonObject): JsonElement {
                if (method == "snapshot") return data
                actions += method
                return JsonNull
            }
        }
        private val platform = object : AppPlatform {
            override val desktop = this@Screen.desktop
            override val canMinimizeToTray = trayEnabled
            override fun readAppearance() = store.encoded
            override fun saveAppearance(value: String) { store.encoded = value; store.writes++ }
            override fun copySubscriptionLink(link: String) = Unit
            override fun dateTime(epochSeconds: Double) = ""
            override val mobileVpnControls = object : MobileVpnControls {
                override fun read() = MobileVpnSettings(holdWakeLock = false, guardOnFailure = true,
                    excludedPackages = setOf("test.client"))
                override fun save(value: MobileVpnSettings) { mobileWrites++ }
                override fun releaseBlocker() { mobileWrites++ }
                override suspend fun apps() = emptyList<LaunchableVpnApp>()
            }
        }
        private val atlas = object : AtlasSource {
            private val idle = MutableStateFlow(AtlasTransfer())
            override fun progress(pixel: Boolean) = idle
            override fun ensure(pixel: Boolean, manual: Boolean) { transfers += pixel }
            override fun cancel(pixel: Boolean) = Unit
            override suspend fun read(code: String, pixel: Boolean): ByteArray? = null
        }
        init {
            scene.setContent { CompositionLocalProvider(LocalAtlasSource provides atlas) {
                LunarisApp(native, platform, { 1_800_000_000_000L }, openSettings = if (launchSettings) 1 else 0,
                    animateWallpaper = false, systemDark = systemDark)
            } }
        }
        fun render() { stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp) }
        fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        fun tag(s: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == s }
        fun label(s: String) = nodes().lastOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == s } == true ||
                s in n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime() + 8_000_000_000L
            do {
                render(); if (condition()) return
                Thread.sleep(6)
            } while (System.nanoTime() < end)
            fail("Missing Studio element ($width×$height): " + nodes().flatMap { n ->
                n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    listOfNotNull(n.config.getOrNull(SemanticsProperties.TestTag))
            }.takeLast(70))
        }
        private fun activate(get: () -> SemanticsNode?) {
            until { get() != null }
            var node = get()
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick)?.action == null) node = node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun tap(s: String) = activate { label(s) }
        fun clickTag(s: String) = activate { tag(s) }
        fun open() { tap("Оформление"); until { tag("appearance-studio") != null && label("Оформление") != null } }
        fun query(value: String) {
            fun field() = nodes().firstOrNull {
                "Поиск настроек" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() &&
                    it.config.getOrNull(SemanticsActions.SetText)?.action != null
            }
            until { field() != null }
            assertTrue(field()?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value)) == true)
            repeat(3) { render() }
        }
        fun done() { clickTag("studio-done"); until { tag("appearance-studio") == null } }
        fun category(id: String) { clickTag("studio-category-$id"); repeat(3) { render() } }
        fun capture(name: String) {
            repeat(12) { render() }
            val dir = File("build/reports/appearance-studio").apply { mkdirs() }
            surface.makeImageSnapshot().use { image -> image.encodeToData(EncodedImageFormat.PNG)!!.use { data ->
                File(dir, "$name.png").writeBytes(data.bytes)
            } }
        }
        fun assertNoVpnChange() {
            assertEquals(0, mobileWrites)
            assertTrue(actions.none { it in setOf("settings", "reset_settings", "toggle", "connect", "disconnect",
                "measure", "select", "select_auto_server", "set_server_source", "install_concord", "update_all") }, actions.toString())
        }
        fun assertFooterAndControls() {
            until { tag("studio-controls") != null && tag("studio-done") != null }
            val controls = requireNotNull(tag("studio-controls")).boundsInRoot
            val done = requireNotNull(tag("studio-done")).boundsInRoot
            assertTrue(controls.width > 90 && controls.height >= 44, "controls $controls ($width×$height)")
            assertTrue(done.width > 40 && done.height >= 36, "done $done")
            assertTrue(done.top >= -1f && done.bottom <= height + 1f && done.left >= -1f && done.right <= width + 1f, "clipped footer $done")
            assertTrue(controls.bottom <= done.top + 2f, "footer overlays scrollable area: $controls / $done")
        }
        override fun close() { scene.close(); surface.close() }
    }

    private fun base(lite: Boolean = false) = Appearance(theme = "glass", scheme = "dark", font = "serif",
        liteMode = lite, animateTransitions = false, newYear = NewYearMode.Off, glass = GlassEffect.Full,
        wallpaper = WallpaperMode.Moon, intensity = 70, showHall = true, showLandmarks = true)

    @Test fun systemFontStudioShowsFourPrimaryWallpapersAndKeepsRareSelectionReachable() {
        for ((w,h) in listOf(1280 to 850, 390 to 844)) {
            val store = Store(base().copy(font = "system"))
            Screen(w, h, w > 600, store).use { s ->
                s.open(); s.assertFooterAndControls()
                val prefix = if (w > 600) "desktop" else "phone"
                s.capture("${prefix}-backgrounds-default")
                assertNotNull(s.label("Все обои (7)")); assertNull(s.label("Переливы"))
                s.tap("Все обои (7)"); s.tap("Переливы")
                s.until { store.look.wallpaper == WallpaperMode.Gradient }
                s.tap("Скрыть дополнительные"); s.until { s.label("Все обои (7)") != null }
                assertNotNull(s.label("Переливы"))
                s.category("theme"); s.capture("${prefix}-theme-default")
                s.category("backgrounds"); assertNotNull(s.label("Переливы")); s.done()
                assertEquals(WallpaperMode.Gradient, store.look.wallpaper)
                assertEquals(1, store.writes); assertTrue(s.transfers.isEmpty()); s.assertNoVpnChange()
            }
        }
    }

    @Test fun realDesktopStudioUpdatesOnlyAppearanceAndPersistsAcrossWindowRecreation() {
        val store = Store(base())
        Screen(1280, 850, true, store).use { s ->
            s.open(); s.assertFooterAndControls(); assertEquals(0, store.writes)
            assertNotNull(s.label("Фон окна"))
            s.capture("desktop-backgrounds")
            for (id in listOf("mode", "theme", "text", "motion", "backgrounds")) s.category(id)
            s.category("theme"); s.capture("desktop-theme"); s.tap("AMOLED")
            s.until { store.look.theme == "amoled" }
            s.category("text"); s.tap("Пиксельный режим"); s.until { store.look.pixelMode }
            assertEquals("monocraft", store.look.effectiveFont); assertEquals("serif", store.look.font)
            s.tap("Пиксельный режим"); s.until { !store.look.pixelMode }
            assertEquals("serif", store.look.effectiveFont); assertEquals(70, store.look.intensity)
            assertTrue(s.transfers.isEmpty(), "Preview triggered a network request: ${s.transfers}")
            s.done(); s.assertNoVpnChange()
        }
        val count = store.writes
        Screen(1280, 850, true, store).use { s ->
            s.open(); s.category("theme"); assertNotNull(s.label("AMOLED")); s.done()
            assertEquals("amoled", store.look.theme); assertEquals("serif", store.look.font)
            assertEquals(count, store.writes, "Opening/closing Studio caused an unsolicited write")
            s.assertNoVpnChange()
        }
    }

    @Test fun appearanceResetRequiresConfirmationAndPreservesAnActiveTunnelAndMobileOptions() {
        for (lite in listOf(false, true)) {
            val original = base(lite).copy(accent = "#5092CE", navigation = "right", icons = "bold",
                showQuickConnect = false, fontScale = "110", moonCard = true)
            val store = Store(original)
            Screen(980, 780, true, store, connected = true).use { s ->
                s.open(); s.clickTag("studio-reset"); s.until { s.label("Сбросить оформление?") != null }
                s.tap("Отмена"); s.until { s.label("Сбросить оформление?") == null }
                assertEquals(0, store.writes); assertEquals(original, store.look)
                s.clickTag("studio-reset"); s.tap("Сбросить"); s.until { store.look == Appearance() }
                assertEquals(defaultTheme(buildEditionIsLite), store.look.theme)
                assertEquals(buildEditionIsLite, store.look.liteMode)
                assertTrue(s.actions.none { it == "reset_settings" })
                assertTrue(s.transfers.isEmpty())
                s.assertNoVpnChange()
            }
        }
    }

    @Test fun compactStudioKeepsFooterVisibleOnPhoneAndShortLandscapeAndReturnsToLite() {
        for ((w,h) in listOf(390 to 844, 360 to 640, 740 to 360)) {
            val phone = Store(base(lite = w != 390).copy(fontScale = if (w == 390) "100" else "120"))
            Screen(w, h, false, phone).use { s ->
                s.open(); s.assertFooterAndControls(); assertEquals(0, phone.writes)
                if (w == 390) {
                    s.capture("phone-backgrounds"); s.category("theme"); s.capture("phone-theme")
                } else {
                    if (h < 540) {
                        s.tap("Показать"); s.until { s.tag("studio-preview-window") != null }
                        s.assertFooterAndControls(); s.tap("Скрыть")
                        s.until { s.tag("studio-preview-window") == null }; s.assertFooterAndControls()
                    }
                    s.category("motion"); s.assertFooterAndControls()
                    s.category("mode"); s.tap("Настройки подключения")
                    s.until { s.label("Назад в Lite") != null && s.tag("appearance-studio") == null }
                    s.tap("Назад в Lite"); s.until { s.label("Назад в Lite") == null && s.label("Оформление") != null }
                    s.open(); s.assertFooterAndControls()
                }
                s.done(); assertEquals(0, phone.writes); s.assertNoVpnChange()
            }
        }
    }

    @Test fun narrowLiteGearOpensSettingsDirectlyAndSearchChangesNoPreferences() {
        for ((desktop, dims) in listOf(false to (320 to 640), true to (360 to 640))) {
            val store = Store(base(lite = true).copy(fontScale = "120", liteLake = false))
            Screen(dims.first, dims.second, desktop, store, trayEnabled = desktop).use { s ->
                s.until { s.label("Настройки подключения") != null }
                val gear = requireNotNull(s.label("Настройки подключения")).boundsInRoot
                val look = requireNotNull(s.label("Оформление")).boundsInRoot
                assertTrue(gear.width >= 47 && gear.height >= 47 && gear.right <= dims.first + 1)
                assertTrue(look.width >= 47 && look.height >= 47 && look.right <= dims.first + 1)
                assertTrue(gear.right <= look.left + 1)
                if (desktop) {
                    val tray = requireNotNull(s.label("Свернуть в трей")).boundsInRoot
                    assertTrue(tray.width >= 47 && tray.height >= 47)
                    assertTrue(tray.left >= gear.right && look.left - tray.right in 6f..8f)
                }
                s.tap("Настройки подключения")
                s.until { s.label("Назад в Lite") != null && s.tag("settings-search") != null }
                assertNull(s.tag("appearance-studio"))
                s.query("нет такой настройки")
                s.until { s.label("Ничего не найдено") != null }
                s.tap("Очистить поиск настроек")
                s.until { s.label("Ничего не найдено") == null }
                s.query("пинг при запуске")
                s.until { s.tag("settings-match-ping_on_start") != null }
                s.clickTag("settings-match-ping_on_start")
                s.until { s.tag("settings-target-ping_on_start") != null }
                s.tap("Назад в Lite"); s.until { s.tag("settings-search") == null }
                assertEquals(0, store.writes)
                s.assertNoVpnChange()
            }
        }
    }

    @Test fun searchInStandardSettingsShowsMatchingControlAndClears() {
        val store = Store(base(lite = false))
        Screen(920, 820, true, store, launchSettings = true).use { s ->
            s.until { s.tag("settings-search") != null }
            s.query("бессмысленный запрос")
            s.until { s.label("Ничего не найдено") != null }
            s.tap("Очистить поиск настроек")
            s.until { s.label("Ничего не найдено") == null }
            s.query("Cloudflare DNS")
            s.until { s.tag("settings-match-cloudflare_dns") != null }
            s.clickTag("settings-match-cloudflare_dns")
            s.until { s.tag("settings-target-cloudflare_dns") != null }
            assertEquals(0, store.writes)
            s.assertNoVpnChange()
        }
    }
}
