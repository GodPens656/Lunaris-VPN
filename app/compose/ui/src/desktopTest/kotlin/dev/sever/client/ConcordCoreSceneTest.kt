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

/** Opens the real shared Connection section via Standard settings and via the Lite dialog. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class ConcordCoreSceneTest {
    private class Scene(val lite: Boolean, val desktop: Boolean, val encrypted: Boolean = false,
        val spider: Boolean = false, val settingsOpen: Boolean = true) : AutoCloseable {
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
        @Volatile var phase = if (spider) "installed" else "not_installed"
        @Volatile var core = if (encrypted) "sing-box-only" else if (spider && !settingsOpen) "concord" else "mihomo"
        @Volatile var hint = spider
        @Volatile var starts = 0
        @Volatile var cancels = 0
        private fun data() = buildJsonObject {
            put("status", "disconnected"); put("automatic_core", false)
            if (encrypted) {
                put("selected", "encrypted-test"); put("planned_core", "sing-box")
                putJsonArray("profiles") { add(buildJsonObject {
                    put("key", "encrypted-test"); put("name", "Тестовый VLESS"); put("protocol", "vless"); put("vless_encryption", true)
                }) }
            }
            if (spider) {
                put("selected", "spider-test")
                putJsonArray("profiles") { add(buildJsonObject {
                    put("key", "spider-test"); put("name", "Тестовый REALITY"); put("protocol", "vless")
                    put("concord_spiderx_hint", hint)
                    put("spx", "/private-test-path")
                }) }
            }
            putJsonObject("settings") {
                put("mode", if (desktop) "proxy" else "tun")
                put("core", core)
            }
            putJsonObject("concord_install") {
                put("status", phase); put("version", "0.1.1")
                put("total", 2097152); put("received", if (phase == "downloading") 1048576 else 0)
                if (phase == "error") put("error", "Не удалось проверить файл.")
            }
        }
        private val client = object : Client {
            override suspend fun start() = data()
            override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
                "snapshot" -> data()
                "install_concord" -> { starts++; phase = "downloading"; data() }
                "cancel_concord" -> { cancels++; phase = "not_installed"; data() }
                "settings" -> {
                    args.text("core")?.let { check(it != "concord" || phase == "installed"); core = it }
                    data()
                }
                else -> JsonNull
            }
        }
        private val platform = object : AppPlatform {
            override val desktop = this@Scene.desktop
            override fun readAppearance() = Appearance(liteMode = lite, liteLake = false, animateTransitions = false,
                showHall = false, wallpaper = WallpaperMode.Off).encode()
            override fun saveAppearance(value: String) = Unit
            override fun copySubscriptionLink(link: String) = Unit
            override fun dateTime(epochSeconds: Double) = ""
        }
        init {
            scene.setContent { LunarisApp(client, platform, { 88_000L }, openSettings = if (settingsOpen) 1 else 0,
                animateWallpaper = false, systemDark = true) }
        }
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
            fail("Missing Concord control (lite=" + lite + ", desktop=" + desktop + "): " + nodes().flatMap(::texts).takeLast(70))
        }
        fun tap(label: String) {
            until { has(label) }
            var node: SemanticsNode? = nodes().first { label in texts(it) }
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick)?.action == null) node = node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, "No action on " + label)
        }
        fun hasProgress() = nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "concord-progress" }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun encryptedVlessDisclosesXrayWithoutChangingSavedCoreInBothEditions() {
        for ((lite, desktop) in listOf(false to true, true to false)) Scene(lite, desktop, encrypted = true).use { shot ->
            shot.tap("Ядро, IPv6 и проверка соединения")
            shot.until { shot.has("Для VLESS Encryption выбранного сервера при подключении используется Xray в связке sing-box / Xray. Ваш выбор «sing-box» сохраняется.") }
            assertTrue(shot.has("sing-box")); assertEquals("sing-box-only", shot.core); assertEquals(0, shot.starts)
        }
    }

    @Test fun realityNoteFollowsChosenCoreAndSelectedProfileInBothEditions() {
        for ((lite, desktop) in listOf(false to true, true to false)) {
            Scene(lite, desktop, spider = true).use { shot ->
                shot.tap("Ядро, IPv6 и проверка соединения")
                shot.until { shot.has("Concord 0.1.1 установлен на этом устройстве.") }
                assertFalse(shot.has(CONCORD_SPIDERX_HINT))
                shot.tap("Mihomo"); shot.tap("Concord")
                shot.until { shot.core == "concord" && shot.has(CONCORD_SPIDERX_HINT) }
                assertFalse(shot.has("/private-test-path"))
                shot.tap("Concord"); shot.tap("Mihomo")
                shot.until { shot.core == "mihomo" && !shot.has(CONCORD_SPIDERX_HINT) }
                assertEquals(0, shot.starts)
            }
            Scene(lite, desktop, spider = true, settingsOpen = false).use { shot ->
                shot.until { shot.has(CONCORD_SPIDERX_HINT) }
                assertFalse(shot.has("/private-test-path"))
                shot.hint = false; shot.until { !shot.has(CONCORD_SPIDERX_HINT) }
            }
        }
    }

    @Test fun pickerOpensInBothEditionsAndOnlySelectsOnSuccess() {
        for ((lite, desktop) in listOf(false to true, true to false)) Scene(lite, desktop).use { shot ->
            shot.tap("Ядро, IPv6 и проверка соединения")
            shot.tap("Mihomo"); shot.tap("Concord · скачать (2,0 МиБ)")
            shot.until { shot.hasProgress() && shot.has("1,0 из 2,0 МиБ") }
            assertEquals(1, shot.starts); assertEquals("mihomo", shot.core)
            shot.tap("Отменить"); shot.until { shot.cancels == 1 && !shot.hasProgress() }
            assertEquals("mihomo", shot.core)
            shot.tap("Mihomo"); shot.tap("Concord · скачать (2,0 МиБ)")
            shot.until { shot.hasProgress() }
            shot.phase = "error"; shot.until { shot.has("Не удалось проверить файл.") }
            assertEquals("mihomo", shot.core); shot.tap("Повторить")
            shot.until { shot.hasProgress() && shot.starts == 3 }
            shot.phase = "installed"
            shot.until { shot.core == "concord" && shot.has("Concord 0.1.1 установлен на этом устройстве.") }
        }
    }
}