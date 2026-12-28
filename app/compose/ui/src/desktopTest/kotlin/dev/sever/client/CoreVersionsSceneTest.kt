package dev.sever.client

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import org.jetbrains.skia.Surface
import kotlin.test.*

/** Exercises real settings entry points and the dialog; the fake client cannot modify a core. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class CoreVersionsSceneTest {
    private class Scene(val lite: Boolean, val desktop: Boolean, val settingsOpen: Boolean = true) : AutoCloseable {
        private val size = if (desktop) IntSize(900, 850) else IntSize(420, 820)
        private val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo {
                override val containerSize = size
            }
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
        @Volatile var phase = "idle"
        @Volatile var checks = 0
        @Volatile var clientChecks = 0
        @Volatile var malformed = false
        @Volatile var connectionStatus = if (settingsOpen) "disconnected" else "connecting"
        @Volatile var connectionErrorCode = "all_cores_failed"
        var copiedReport: String? = null
        private fun data() = buildJsonObject {
            put("status", connectionStatus); put("version", "1.2.0"); put("automatic_core", !settingsOpen)
            if (!settingsOpen) {
                put("selected", "p1"); put("core_selecting", connectionStatus == "connecting")
                put("automatic_core_stage", "Проверяем Mihomo с MUX…")
                if (connectionStatus == "error") {
                    put("connection_error_code", connectionErrorCode)
                    if (connectionErrorCode == "concord_reality_unsupported") put("error", "Concord test diagnostic must not be shown")
                }
                put("profiles", buildJsonArray { add(buildJsonObject {
                    put("key", "p1"); put("name", "Тестовый сервер"); put("protocol", "vless")
                }) })
            }
            putJsonObject("settings") { put("mode", if (desktop) "proxy" else "tun"); put("core", "mihomo") }
            putJsonObject("core_versions") {
                put("status", phase)
                if (phase == "done") put("results", buildJsonArray {
                    add(buildJsonObject { put("key", "sing_box"); put("name", "sing-box"); put("current", "1.14.4"); put("latest", "1.14.11"); put("status", "outdated") })
                    add(buildJsonObject { put("key", "xray"); put("name", "Xray"); put("current", "26.12.22"); put("latest", "26.12.22"); put("status", "current") })
                    add(buildJsonObject { put("key", "mihomo"); put("name", "Mihomo"); put("current", "1.19.34"); put("latest", JsonNull); put("status", "error") })
                    add(buildJsonObject { put("key", "concord"); put("name", "Concord"); put("current", JsonNull); put("latest", "0.1.1+3"); put("status", "not_installed") })
                })
            }
        }
        private val client = object : Client {
            override suspend fun start() = data()
            override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
                "snapshot" -> data()
                "check_core_versions" -> {
                    assertTrue(args.isEmpty()); checks++
                    if (malformed) JsonNull else { phase = "checking"; data() }
                }
                "check_app_update" -> { clientChecks++; JsonNull }
                "install_concord", "toggle", "settings", "download_app_update" -> error("Version check must not change anything")
                else -> JsonNull
            }
        }
        private val platform = object : AppPlatform {
            override val desktop = this@Scene.desktop
            override fun readAppearance() = Appearance(liteMode = lite, liteLake = false, animateTransitions = false,
                showHall = false, wallpaper = WallpaperMode.Off).encode()
            override fun saveAppearance(value: String) = Unit
            override fun copySubscriptionLink(link: String) { copiedReport = link }
            override fun dateTime(epochSeconds: Double) = ""
        }
        init { scene.setContent { LunarisApp(client, platform, { 88_000L }, openSettings = if (settingsOpen) 1 else 0,
            animateWallpaper = false, systemDark = true) } }
        private fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        private fun texts(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        fun has(label: String) = nodes().any { label in texts(it) }
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime() + 8_000_000_000L
            do {
                stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp)
                if (condition()) return
                Thread.sleep(8)
            } while (System.nanoTime() < end)
            fail("Missing versions control (lite=$lite desktop=$desktop): " + nodes().flatMap(::texts).takeLast(70))
        }
        fun tap(label: String) {
            until { has(label) }
            var node: SemanticsNode? = nodes().first { label in texts(it) }
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick)?.action == null) node = node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "No action on $label")
        }
        fun revealUpdates() {
            until { has("Оформление") && clientChecks > 0 }
            var parent: SemanticsNode? = nodes().first { "Оформление" in texts(it) }
            while (parent != null && parent.config.getOrNull(SemanticsActions.ScrollToIndex) == null) parent = parent.parent
            val scroll = requireNotNull(parent?.config?.getOrNull(SemanticsActions.ScrollToIndex)?.action)
            assertTrue(scroll(if (desktop) 9 else 7))
            tap("Обновление приложения")
            until { has("Проверить обновление") && has("Проверить версии ядер") }
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun versionDialogWorksInStandardAndLiteWithNoDownloadOrInstall() {
        for ((lite, desktop) in listOf(false to true, true to false)) Scene(lite, desktop).use { shot ->
            shot.revealUpdates(); assertEquals(0, shot.checks)
            shot.tap("Проверить версии ядер")
            shot.until { shot.has("Проверяем версии ядер…") && shot.checks == 1 }
            shot.tap("Закрыть"); shot.until { !shot.has("Версии ядер") }
            shot.tap("Проверить версии ядер"); shot.until { shot.has("Проверяем версии ядер…") }
            assertEquals(1, shot.checks)
            shot.phase = "done"
            shot.until { shot.has("Есть новая версия") && shot.has("Актуальная версия") &&
                shot.has("На устройстве: 1.14.4") && shot.has("Последняя стабильная: 1.14.11") &&
                shot.has("Не удалось проверить") && shot.has("На устройстве: 1.19.34") &&
                shot.has("Не установлено") && shot.has("Последняя стабильная: 0.1.1+3") }
            shot.malformed = true; shot.tap("Проверить ещё раз")
            shot.until { shot.has("Не удалось получить версии ядер.") && shot.checks == 2 }
            assertFalse(shot.has("Актуальная версия")) // stale success never looks current
            shot.malformed = false; shot.tap("Проверить ещё раз")
            shot.until { shot.checks == 3 && shot.has("Проверяем версии ядер…") }
            shot.phase = "error"; shot.until { shot.has("Не удалось получить версии ядер.") }
            shot.tap("Закрыть"); shot.until { !shot.has("Версии ядер") }
            shot.revealUpdatesIfNeeded()
            val before = shot.clientChecks
            shot.tap("Проверить обновление"); shot.until { shot.clientChecks > before }
        }
    }

    @Test fun automaticCoreStageAndFailureAreVisibleInBothConnectionScreens() {
        for ((lite, desktop) in listOf(false to true, true to false)) Scene(lite, desktop, settingsOpen = false).use { shot ->
            shot.until { shot.has("Проверяем Mihomo с MUX…") }
            shot.connectionStatus = "error"
            shot.until { shot.has("Ни один способ не сработал. Выберите другой сервер.") &&
                !shot.has("Проверяем Mihomo с MUX…") }
            shot.connectionErrorCode = "concord_reality_unsupported"
            shot.until { shot.has("Concord не поддерживает этот вариант REALITY. Выберите другое ядро.") }
            assertFalse(shot.has("Concord test diagnostic must not be shown"))
        }
    }

    @Test fun connectionReportRequiresPreviewAndExplicitCopyInStandardAndLite() {
        for ((lite, desktop) in listOf(false to true, true to false)) Scene(lite, desktop, settingsOpen = false).use { shot ->
            shot.until { shot.has("Проверяем Mihomo с MUX…") }
            shot.connectionStatus = "error"
            shot.until { shot.has("Отчёт об ошибке") && shot.has("Выбрать другой сервер") }
            assertNull(shot.copiedReport)
            shot.tap("Отчёт об ошибке")
            shot.until { shot.has("Отчёт о последней попытке") && shot.has("Скопировать") }
            assertNull(shot.copiedReport)
            shot.tap("Скопировать")
            shot.until { shot.copiedReport != null }
            val copied = shot.copiedReport!!
            assertTrue(copied.contains("all_cores_failed"))
            assertTrue(copied.contains("Подбор ядра: Mihomo + MUX"))
            assertFalse(copied.contains("Тестовый сервер"))
            assertFalse(copied.contains("p1"))
        }
    }

    private fun Scene.revealUpdatesIfNeeded() {
        if (!has("Проверить обновление")) revealUpdates()
    }
}
