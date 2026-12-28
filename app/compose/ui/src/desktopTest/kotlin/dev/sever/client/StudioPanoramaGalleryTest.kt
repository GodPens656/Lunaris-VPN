package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import dev.sever.client.resources.Res
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.Surface

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class StudioPanoramaGalleryTest {
    @Test fun catalogSearchIsLocalAndMatchesCountriesCitiesLandmarksAndIsoCodes() {
        assertEquals(54, galleryPlaces("").size)
        assertEquals("lv", galleryPlaces("  рига  черноголовых ").single().region)
        assertEquals("us", galleryPlaces("Нью-Йорк статуя").single().region)
        assertEquals("sg", galleryPlaces("SG").single().region)
        assertEquals("ie", galleryPlaces("утесы мохер").single().region)
        assertTrue(galleryPlaces("такой панорамы нет").isEmpty())
    }

    @Test fun discCacheInspectionNeverInstallsOnMissingOrCorruptPacksAndReusesVerifiedPack() = runBlocking {
        val root = Files.createTempDirectory("lunaris-studio-gallery-")
        val bytes = "locally saved scenery fixture".encodeToByteArray()
        val sha = atlasHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val spec = AtlasPack(false, atlasUrl(false), bytes.size.toLong(), sha, mapOf("lv" to AtlasEntry(bytes.size.toLong(), sha)))
        val fetches = AtomicInteger()
        fun newSource() = AtlasRepository(root, { _, _ -> fetches.incrementAndGet(); error("No network permitted") }, { mapOf(false to spec) })
        try {
            val empty = newSource()
            coroutineScope { List(4) { launch { empty.inspectCached(false) } }.forEach { it.join() } }
            assertEquals(AtlasPhase.Idle, empty.progress(false).value.phase)
            assertEquals(bytes.size.toLong(), empty.progress(false).value.total)
            assertEquals(0, Files.list(root).use { it.count() }.toInt())
            val saved = Files.createDirectory(root.resolve("v1-realistic-$sha")).resolve("lv.webp")
            Files.write(saved, bytes)
            val reused = newSource()
            reused.inspectCached(false)
            assertEquals(AtlasPhase.Ready, reused.progress(false).value.phase)
            assertContentEquals(bytes, reused.read("lv", false))
            Files.write(saved, bytes.reversedArray())
            val corrupt = newSource()
            corrupt.inspectCached(false)
            assertEquals(AtlasPhase.Idle, corrupt.progress(false).value.phase)
            assertNull(corrupt.read("lv", false))
            assertEquals(0, fetches.get())
        } finally { root.toFile().deleteRecursively() }
    }

    private class Source : AtlasSource {
        val data = listOf(false, true).associateWith { MutableStateFlow(AtlasTransfer(total = 10L*1024*1024)) }
        val ensures = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val cancels = CopyOnWriteArrayList<Boolean>()
        val reads = CopyOnWriteArrayList<String>()
        val inspects = CopyOnWriteArrayList<Boolean>()
        override fun progress(pixel: Boolean) = data.getValue(pixel)
        override suspend fun inspectCached(pixel: Boolean) { inspects += pixel }
        override fun ensure(pixel: Boolean, manual: Boolean) {
            ensures += pixel to manual
            data.getValue(pixel).value = AtlasTransfer(AtlasPhase.Downloading, 4L*1024*1024, 10L*1024*1024)
        }
        override fun cancel(pixel: Boolean) {
            cancels += pixel
            data.getValue(pixel).value = AtlasTransfer(AtlasPhase.Cancelled, total = 10L*1024*1024)
        }
        override suspend fun read(code: String, pixel: Boolean): ByteArray {
            reads += code
            return Res.readBytes("files/realistic/se.webp") // an embedded, local, non-sensitive test image
        }
    }

    private class Fixture(private val src: Source, val desktop: Boolean, private val backgroundCard: Boolean = false) : AutoCloseable {
        private val studioOpen = mutableStateOf(true)
        val interactive = mutableStateOf(true)
        private val size = if (desktop) IntSize(460, 760) else IntSize(340, 790)
        private val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val ctx = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo { override val containerSize = size }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        private val scene = CanvasLayersComposeScene(size = size, platformContext = ctx, coroutineContext = Dispatchers.Unconfined)
        private var stamp = 0L
        private val appearance = mutableStateOf(Appearance(pixelMode = false, animateLandmarks = false, animateTransitions = false))
        init { scene.setContent { CompositionLocalProvider(LocalAtlasSource provides src, LocalScreenTransitions provides false,
            LocalLandmarkMotion provides false, LocalDialogInteractive provides interactive.value, LocalAtlasAutoRequest provides (!backgroundCard || !studioOpen.value)) { MaterialTheme { Column(Modifier.fillMaxWidth()) {
                if (backgroundCard) rememberAtlasScene(atlasLandmarks.getValue("fr"), pixel = true)
                StudioPanoramaGallery(appearance.value, desktop, flag = flagForRegion("se"))
            } } } } }
        private fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        fun has(label: String) = nodes().any { label in it.labels() }
        fun disabledAction(label: String): Boolean {
            var n: SemanticsNode? = nodes().lastOrNull { label in it.labels() } ?: return false
            while (n != null && !n.config.contains(SemanticsProperties.Disabled)) n = n.parent
            return n != null
        }
        fun until(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 8_000_000_000L
            do { stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp)
                if (condition()) return
                Thread.sleep(6)
            } while (System.nanoTime() < deadline)
            fail("Missing gallery state " + nodes().flatMap { it.labels() })
        }
        fun tap(label: String) {
            until { has(label) }
            var n: SemanticsNode? = nodes().last { label in it.labels() }
            while (n != null && n.config.getOrNull(SemanticsActions.OnClick)?.action == null) n = n.parent
            assertTrue(n?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, label)
        }
        fun query(term: String) {
            val text = nodes().last { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertTrue(text.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(term)) == true)
        }
        fun leaveStudio() { studioOpen.value = false }
        fun changePixel() { appearance.value = appearance.value.copy(pixelMode = true) }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun coveredConnectionCardDoesNotStartDownloadsInsideStudio() {
        val src = Source()
        Fixture(src, desktop = true, backgroundCard = true).use { f ->
            f.until { true in src.inspects && f.has("Встроено · доступно офлайн") }
            assertTrue(src.ensures.isEmpty())
            f.leaveStudio() // regular Home behavior resumes, only the displayed profile/style
            f.until { src.ensures.isNotEmpty() }
            assertEquals(listOf(true to false), src.ensures.toList())
        }
    }

    @Test fun browsingCurrentStyleIsPassiveAndDownloadRequiresExplicitClick() {
        for (desktop in listOf(false, true)) {
            val src = Source()
            Fixture(src, desktop).use { f ->
                f.until { f.has("Стокгольмская ратуша") && f.has("Встроено · доступно офлайн") }
                f.tap("Галерея")
                f.until { f.has("Найдено: 54 из 54") }
                f.query("неизвестное место")
                f.until { f.has("Ничего не найдено. Попробуйте другое название.") }
                f.query("черноголовых")
                f.until { f.has("Найдено: 1 из 54") }
                f.tap("Латвия")
                f.until { f.has("Дом Черноголовых") && f.has("Пакет не скачан") }
                assertTrue(src.ensures.isEmpty()); assertTrue(src.reads.isEmpty())
                assertEquals(listOf(false), src.inspects.toList())
                f.interactive.value = false
                f.until { f.disabledAction("Скачать пакет · 10,0 МиБ") }
                assertTrue(src.ensures.isEmpty())
                f.interactive.value = true
                f.until { !f.disabledAction("Скачать пакет · 10,0 МиБ") }
                f.tap("Скачать пакет · 10,0 МиБ")
                f.until { f.has("Скачиваем пакет панорам…") && f.has("Отмена") }
                assertEquals(listOf(false to true), src.ensures.toList())
                f.tap("Отмена")
                f.until { f.has("Скачивание отменено") }
                assertEquals(listOf(false), src.cancels.toList())
                src.data.getValue(false).value = AtlasTransfer(AtlasPhase.Failed, total = 10L*1024*1024, problem = AtlasProblem.Network)
                f.until { f.has("Нет связи с сервером загрузки") }
                f.tap("Повторить загрузку · 10,0 МиБ")
                assertEquals(listOf(false to true, false to true), src.ensures.toList())
                src.data.getValue(false).value = AtlasTransfer(AtlasPhase.Ready)
                f.until { f.has("Скачано · доступно офлайн") }
                assertEquals(listOf("lv"), src.reads.toList())
                f.changePixel()
                f.until { f.has("Пиксельный пакет: 54 панорамы.") }
                assertEquals(listOf(false to true, false to true), src.ensures.toList())
                f.tap("Галерея")
                f.until { f.has("Найдено: 1 из 54") } // previous search preserved, not re-downloaded
            }
        }
    }
}
