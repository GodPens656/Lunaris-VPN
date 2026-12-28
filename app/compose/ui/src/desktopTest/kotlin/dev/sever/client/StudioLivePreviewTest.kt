package dev.sever.client

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import javax.imageio.ImageIO
import kotlin.test.*

/** Real rendered miniature with only local demo data; the fake source fails a test if a
 * preview starts a pack or ever reads an incomplete one. No VPN model is instantiated. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class StudioLivePreviewTest {
    private class Scene(private val wide: Boolean, initial: Appearance, private val region: String?) : AutoCloseable {
        private val size = if (wide) IntSize(306, 500) else IntSize(360, 240)
        private val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo { override val containerSize = size }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        private val sc = CanvasLayersComposeScene(size = size, platformContext = context,
            coroutineContext = Dispatchers.Unconfined + object : MotionDurationScale { override val scaleFactor = 0f })
        private var stamp = 0L
        var a by mutableStateOf(initial)
        var downloads = 0
        private val source = object : AtlasSource {
            val state = MutableStateFlow(AtlasTransfer())
            override fun progress(pixel: Boolean) = state
            override fun ensure(pixel: Boolean, manual: Boolean) { downloads++ }
            override fun cancel(pixel: Boolean) = error("Sample cannot affect a download")
            override suspend fun read(code: String, pixel: Boolean): ByteArray? = error("No local pack is ready")
        }
        init {
            sc.setContent {
                val look = Chrome(a.theme, a.scheme != "light", Color(0xFFA88BFF), a.glass)
                MaterialTheme(colorScheme = look.scheme()) {
                    CompositionLocalProvider(LocalChrome provides look, LocalScreenTransitions provides false,
                        LocalAtlasSource provides source, LocalLandmarkMotion provides false) {
                        StudioLivePreview(a, wide, remember { mutableFloatStateOf(3f) }, region?.let(::flagForRegion))
                    }
                }
            }
        }
        fun settle() { repeat(6) { stamp += 16_000_000L; sc.render(surface.canvas.asComposeCanvas(), stamp) } }
        fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
        fun node(tag: String) = requireNotNull(nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }) { tag }
        private fun window() = node("studio-preview-window")
        fun description() = window().config[SemanticsProperties.ContentDescription].single()
        fun state() = window().config[SemanticsProperties.StateDescription]
        fun click(tab: String) {
            assertTrue(node("studio-preview-tab-" + tab).config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
        }
        fun pixels(): IntArray {
            val b = window().boundsInRoot
            return surface.makeImageSnapshot().use { img ->
                requireNotNull(img.encodeToData(EncodedImageFormat.PNG)).use { data ->
                    ImageIO.read(data.bytes.inputStream()).getRGB(b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt(),
                        null, 0, b.width.toInt())
                }
            }
        }
        override fun close() { sc.close(); surface.close() }
    }

    @Test fun liveSampleRespondsToAppearanceAndLocalTabsOnPhoneAndDesktop() {
        for (wide in listOf(false, true)) {
            Scene(wide, Appearance(liteMode = false, wallpaper = WallpaperMode.Waves, showHall = false,
                showQuickConnect = false, animateTransitions = false), null).use { s ->
                s.settle()
                assertEquals("Макет: Главная, обычный режим, Швеция", s.description())
                assertEquals(setOf("studio-preview-tab-home", "studio-preview-tab-servers"),
                    s.nodes().filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
                        .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet())
                assertEquals(2, s.nodes().count { it.config.getOrNull(SemanticsActions.OnClick) != null }, "The preview has only two tab actions, no VPN or server row actions")
                val before = s.pixels()
                s.a = s.a.copy(intensity = 10); s.settle()
                val dimmed = s.pixels()
                assertTrue(before.indices.count { before[it] != dimmed[it] } > before.size / 100, "Changing intensity must repaint the wallpaper immediately")
                s.a = s.a.copy(wallpaper = WallpaperMode.Gradient, scheme = "light", navigation = "right", showQuickConnect = true)
                s.settle()
                val after = s.pixels()
                assertEquals(before.size, after.size)
                assertTrue(before.indices.count { before[it] != after[it] } > before.size / 3)
                assertTrue(s.state().contains("Переливы"))
                val appearance = s.a
                s.click("servers")
                assertTrue(s.description().contains("Макет: Серверы"))
                assertEquals(appearance, s.a, "Previewing the server list must not change actual settings")
                s.a = s.a.copy(liteMode = true, liteLake = true)
                s.click("home")
                assertTrue(s.description().contains("Главная, Lite"))
                assertEquals("Лунный пейзаж", s.state())
                s.a = s.a.copy(liteLake = false); s.settle()
                assertEquals("Переливы", s.state())
                assertEquals(0, s.downloads)
            }
        }
    }

    @Test fun previewingRemoteCountryArtDoesNotDownloadOrChangeTheServer() {
        val preset = Appearance(liteMode = false, showHall = true, showLandmarks = true, pixelMode = true,
            showFlag = false, wallpaper = WallpaperMode.Off, animateTransitions = false)
        Scene(false, preset, "fr").use { s ->
            s.settle()
            assertTrue(s.description().endsWith("Франция"))
            assertTrue(s.state().contains("Панорама недоступна офлайн"))
            s.click("servers"); s.click("home")
            assertEquals(0, s.downloads, "A miniature must never call ensure/install for remote pixel art")
            assertEquals(preset, s.a)
        }
    }
}
