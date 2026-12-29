package dev.sever.client

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.File
import kotlin.test.*

/** Real touch drags and tab presses on the production app with an in-memory client. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class MobileSectionSwipeTest {
    private class Phone(val desktop: Boolean = false, animated: Boolean = true, scale: Float = 1f,
                        lite: Boolean = false) : AutoCloseable {
        private val size = IntSize(390, 740) // also exercises a compact desktop window
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val owners = mutableListOf<SemanticsOwner>()
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo {
                override val containerSize = size
            }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        }
        private val scene = CanvasLayersComposeScene(size = size, platformContext = context,
            coroutineContext = Dispatchers.Unconfined + object : MotionDurationScale { override val scaleFactor = scale })
        private var stamp = 1_000_000_000L
        private val state = buildJsonObject {
             put("status","disconnected"); put("version","1.2.0"); put("selected","p0")
             putJsonObject("settings") { put("mode","proxy") }
             putJsonArray("profiles") { repeat(40) { i -> add(buildJsonObject {
                 put("name", "Тест $i"); put("key","p$i"); put("protocol","vless")
             }) } }
         }
        private val client: Client = object : Client {
             override suspend fun start() = state
             override suspend fun request(method: String, args: JsonObject): JsonElement = if (method == "snapshot") state else JsonNull
         }
        private val platform: AppPlatform = object : AppPlatform {
             override val desktop = this@Phone.desktop
             override fun readAppearance() = Appearance(liteMode = lite, animateTransitions = animated,
                 navigation = "bottom", showHall = false, wallpaper = WallpaperMode.Off).encode()
             override fun saveAppearance(value: String) {}
             override fun copySubscriptionLink(link: String) {}
             override fun dateTime(epochSeconds: Double) = ""
         }
        init {
            scene.setContent { LunarisApp(client, platform, { 1_800_000_000_000L },
                animateWallpaper = false, systemDark = true) }
        }
        fun frame() {
            stamp += 16_000_000
            scene.render(surface.canvas.asComposeCanvas(), stamp)
        }
        private fun nodes(merged: Boolean = true) = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
        private fun SemanticsNode.hasText(label: String) =
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
        private fun tab(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Tab && it.hasText(label)
        }
        fun hasTabs() = nodes().any { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
        fun section(name: String) {
            val title = if (name == "Главная") "Подключение" else name
            repeat(140) {
                frame()
                val heading = nodes(false).any { n -> n.hasText(title) &&
                    n.config.getOrNull(SemanticsProperties.Heading) != null && n.boundsInRoot.top in 0f..70f }
                if (heading && tab(name)?.config?.getOrNull(SemanticsProperties.Selected) == true) return
                Thread.sleep(3)
            }
            fail("Header and selected tab did not both reach: $name")
        }
        fun dragLens(from: String, to: String) {
            drag(checkNotNull(tab(from)).boundsInRoot.center, checkNotNull(tab(to)).boundsInRoot.center)
            capture("lens-settled")
        }
        fun tap(name: String) {
            val node = checkNotNull(tab(name))
            val center = node.boundsInRoot.center
            touch(PointerEventType.Press,center); touch(PointerEventType.Release,center)
            settle()
        }
        private fun touch(type: PointerEventType, point: Offset) {
            scene.sendPointerEvent(type, point, Offset.Zero, stamp / 1_000_000, PointerType.Touch)
            frame()
        }
        fun drag(from: Offset, to: Offset, capture: Boolean = false) {
            touch(PointerEventType.Press, from)
            repeat(12) {
                val point = from + (to - from) * ((it + 1) / 12f)
                touch(PointerEventType.Move, point)
                if (capture && it == 5) capture("phone-between-tabs")
            }
            touch(PointerEventType.Release,to)
            settle()
        }
        fun left(capture: Boolean = false) = drag(Offset(350f,410f),Offset(45f,409f),capture)
        fun right() = drag(Offset(45f,410f),Offset(350f,411f))
        fun settle() = repeat(35) { frame() }
        fun scrolledList() = nodes(false).any {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke()?.let { y -> y > 0f } == true
        }
        private fun capture(name: String) {
            val dir = File("build/reports/section-swipes").apply { mkdirs() }
            surface.makeImageSnapshot().use { image ->
                requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { File(dir,"$name.png").writeBytes(it.bytes) }
            }
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun swipeBothWaysFollowsTabsAndStopsAtEdges() {
        Phone().use { p ->
            p.section("Главная"); p.settle()
            p.right(); p.section("Главная")
            p.left(capture = true); p.section("Серверы")
            p.left(); p.section("Подписки")
            p.right(); p.section("Серверы")
            p.tap("Журнал"); p.section("Журнал")
            p.left(); p.section("Журнал")
            p.right(); p.section("Настройки")
        }
    }

    @Test fun lensCanBeDraggedAcrossSeveralTabs() {
        Phone().use { p ->
            p.section("Главная")
            p.dragLens("Главная", "Настройки")
            p.section("Настройки")
            p.dragLens("Настройки", "Серверы")
            p.section("Серверы")
        }
    }

    @Test fun verticalListAndShortDragDoNotChangeSection() {
        Phone().use { p ->
            p.section("Главная"); p.tap("Серверы"); p.section("Серверы")
            p.drag(Offset(185f,575f),Offset(170f,235f))
            p.section("Серверы"); assertTrue(p.scrolledList(),"Vertical drag should scroll the server list")
            p.drag(Offset(175f,388f),Offset(168f,389f)); p.section("Серверы")
        }
    }

    @Test fun disablingMotionRetainsSwipeAndButtonNavigation() {
        for ((animated, scale) in listOf(false to 1f, true to 0f)) {
            Phone(animated = animated, scale = scale).use { p ->
                p.section("Главная"); p.settle(); p.left(); p.section("Серверы")
                p.tap("Журнал"); p.section("Журнал"); p.right(); p.section("Настройки")
            }
        }
    }

    @Test fun compactWindowsAndSingleScreenLiteAreNotSwipePagers() {
        Phone(desktop = true).use { p ->
            p.section("Главная"); p.settle(); p.left(); p.section("Главная")
            p.tap("Подписки"); p.section("Подписки"); p.right(); p.section("Подписки")
        }
        Phone(lite = true).use { p ->
            p.settle(); assertFalse(p.hasTabs()); p.left(); assertFalse(p.hasTabs())
        }
    }
}
