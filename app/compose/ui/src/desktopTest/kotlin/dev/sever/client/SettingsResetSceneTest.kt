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

/** Drives both real Settings entry points with a synthetic client and private, in-memory preferences. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class SettingsResetSceneTest {
    private class Scene(lite: Boolean, connected: Boolean) : AutoCloseable {
        private val size = IntSize(900, 820)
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
        var resets = 0
        var saved = Appearance(theme = "amoled", liteMode = lite, liteLake = false, animateTransitions = false,
            showHall = false, wallpaper = WallpaperMode.Off).encode()
        private val data = buildJsonObject {
            put("status", if (connected) "connected" else "disconnected")
            put("active", if (connected) JsonPrimitive("dummy") else JsonNull)
            putJsonObject("settings") { put("mode", "proxy"); put("cloudflare_dns", true) }
        }
        private val client = object : Client {
            override suspend fun start() = data
            override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
                "snapshot" -> data
                "reset_settings" -> { assertFalse(connected); resets++; data }
                else -> JsonNull
            }
        }
        private val platform = object : AppPlatform {
            override val desktop = true
            override fun readAppearance() = saved
            override fun saveAppearance(value: String) { saved = value }
            override fun copySubscriptionLink(link: String) = Unit
            override fun dateTime(epochSeconds: Double) = ""
        }
        init {
            scene.setContent { LunarisApp(client, platform, { 88_000L }, openSettings = 1,
                animateWallpaper = false, systemDark = true) }
        }
        private fun nodes(merged: Boolean) = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
        private fun SemanticsNode.matches(text: String) =
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        private fun has(text: String) = nodes(false).any { it.matches(text) }
        private fun button(text: String) = nodes(true).firstOrNull {
            it.matches(text) && it.config.getOrNull(SemanticsProperties.Role) == Role.Button
        }
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime() + 8_000_000_000L
            do {
                stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp)
                if (condition()) return
                Thread.sleep(8)
            } while (System.nanoTime() < end)
            fail("Missing settings control: " + nodes(false).flatMap {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { a -> a.text }
            }.takeLast(40))
        }
        fun revealReset() {
            until { has("Оформление") }
            var parent: SemanticsNode? = nodes(false).first { it.matches("Оформление") }
            while (parent != null && parent.config.getOrNull(SemanticsActions.ScrollToIndex) == null)
                parent = parent.parent
            val scroll = requireNotNull(parent?.config?.getOrNull(SemanticsActions.ScrollToIndex)?.action)
            assertTrue(scroll(10)) // Desktop Settings index of reset, after app updates.
            until { button("Сбросить настройки по умолчанию") != null }
        }
        fun disabled() = button("Сбросить настройки по умолчанию")!!.config.getOrNull(SemanticsProperties.Disabled) != null
        fun tap(label: String) {
            until { button(label) != null }
            assertTrue(button(label)!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun hasConfirmation() = has("Сбросить настройки?")
        fun hasPreservationNote() = has("Серверы, подписки, данные для входа и сам идентификатор устройства сохранятся.")
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun bothEntrypointsAllowCancelAndOnlyResetAfterExplicitConfirmation() {
        for (lite in listOf(false, true)) Scene(lite, false).use { scene ->
            val initial = scene.saved
            scene.revealReset(); assertFalse(scene.disabled())
            scene.tap("Сбросить настройки по умолчанию")
            scene.until { scene.hasConfirmation() && scene.hasPreservationNote() }
            assertEquals(0, scene.resets)
            scene.tap("Отмена"); scene.until { !scene.hasConfirmation() }
            assertEquals(0, scene.resets); assertEquals(initial, scene.saved)
            scene.tap("Сбросить настройки по умолчанию"); scene.tap("Сбросить")
            scene.until { scene.resets == 1 && !scene.hasConfirmation() }
            assertEquals(Appearance(), Appearance.decode(scene.saved))
        }
    }

    @Test fun connectedClientCannotConfirmResetFromEitherEntrypoint() {
        for (lite in listOf(false, true)) Scene(lite, true).use { scene ->
            scene.revealReset(); assertTrue(scene.disabled()); assertEquals(0, scene.resets)
            assertFalse(scene.hasConfirmation())
        }
    }
}
