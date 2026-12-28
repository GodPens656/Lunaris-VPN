package dev.sever.client

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.File
import kotlin.coroutines.resume
import kotlin.test.*

/** Real production app, real mouse/focus events, virtual idle timer and no settings/network I/O. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class AutoHideSidebarSceneTest {
    private class Clock {
        private data class Wait(val until: Long, val continuation: CancellableContinuation<Unit>)
        private val waits = mutableListOf<Wait>()
        private var elapsed = 0L
        val waiter: suspend (Long) -> Unit = { millis ->
            assertEquals(3_000L, millis)
            suspendCancellableCoroutine { continuation ->
                val pending = synchronized(this) { Wait(elapsed + millis, continuation).also { waits.add(it) } }
                continuation.invokeOnCancellation { synchronized(this) { waits.remove(pending) } }
            }
        }
        fun waiting() = synchronized(this) { waits.any { it.continuation.isActive } }
        fun advance(millis: Long) {
            val released = synchronized(this) {
                elapsed += millis
                waits.filter { it.until <= elapsed }.also { waits.removeAll(it.toSet()) }
            }
            released.forEach { if (it.continuation.isActive) it.continuation.resume(Unit) }
        }
    }

    private class Scene(val nav: String, val desktop: Boolean = true, val lite: Boolean = false,
        val size: IntSize = IntSize(1120, 760), scale: Float = 1f, animated: Boolean = true) : AutoCloseable {
        val clock = Clock()
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val owners = mutableListOf<SemanticsOwner>()
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo {
                override val containerSize = size
                override val isWindowFocused = true
            }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        private val scene = CanvasLayersComposeScene(size = size, platformContext = context,
            coroutineContext = Dispatchers.Unconfined + object : MotionDurationScale { override val scaleFactor = scale })
        private var stamp = 1_000_000_000L
        private var mousePressed = false
        private val data = buildJsonObject {
            put("status", "disconnected"); put("version", "1.2.0"); put("selected", "fake1")
            putJsonObject("settings") { put("mode", "proxy") }
            putJsonArray("profiles") { add(buildJsonObject { put("key", "fake1"); put("protocol", "vless"); put("name", "Тестовый сервер") }) }
        }
        private val client = object : Client {
            override suspend fun start() = data
            override suspend fun request(method: String, args: JsonObject): JsonElement = if (method == "snapshot") data else JsonNull
        }
        private val platform = object : AppPlatform {
            override val desktop = this@Scene.desktop
            override fun readAppearance() = Appearance(liteMode = lite, navigation = nav,
                showHall = false, animateTransitions = animated).encode()
            override fun saveAppearance(value: String) = Unit
            override fun copySubscriptionLink(link: String) = Unit
            override fun dateTime(epochSeconds: Double) = ""
        }
        init { scene.setContent { CompositionLocalProvider(LocalSidebarIdleWait provides clock.waiter) {
            LunarisApp(client, platform, { 88_000L }, animateWallpaper = false, systemDark = true)
        } } }
        private fun nodes(merged: Boolean = true) = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
        private fun text(node: SemanticsNode, value: String) = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
        fun frame() { stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp) }
        fun settle() = repeat(24) { frame() }
        fun until(condition: () -> Boolean) {
            repeat(240) {
                frame()
                if (condition()) return
                Thread.sleep(3)
            }
            fail("Sidebar state not reached: nav=$nav desktop=$desktop lite=$lite width=${viewport()} tabs=${tabs().size} wait=${clock.waiting()} rail=${railState()}")
        }
        fun tagged(tag: String) = nodes(false).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
        fun railState() = tagged("sidebar-reveal")?.config?.getOrNull(SemanticsProperties.StateDescription)
        fun rail() = requireNotNull(tagged("sidebar-reveal"))
        fun railLabel() = rail().config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()
        fun edgePoint() = rail().boundsInRoot.center.copy(y = 84f)
        fun viewport() = tagged("sidebar-viewport")?.boundsInRoot?.width ?: 0f
        fun tabs() = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab && it.config.getOrNull(SemanticsProperties.Disabled) == null }
        fun tab(name: String) = tabs().firstOrNull { text(it, name) }
        fun heading(name: String) = nodes(false).any { text(it, name) && it.config.getOrNull(SemanticsProperties.Heading) != null }
        fun move(point: Offset) = pointer(PointerEventType.Move, point)
        fun press(point: Offset) = pointer(PointerEventType.Press, point)
        fun release(point: Offset) = pointer(PointerEventType.Release, point)
        private fun pointer(type: PointerEventType, point: Offset) {
            if (type == PointerEventType.Press) mousePressed = true
            else if (type == PointerEventType.Release) mousePressed = false
            scene.sendPointerEvent(type, point, Offset.Zero, stamp / 1_000_000, PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = mousePressed),
                button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null)
            frame()
        }
        fun click(point: Offset) { move(point); press(point); release(point) }
        fun mainPoint() = Offset(size.width / 2f, size.height - 44f)
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)); frame()
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp)); frame()
        }
        fun focusRail() {
            assertTrue(rail().config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
            frame()
        }
        fun focusedRail() = rail().config.getOrNull(SemanticsProperties.Focused) == true
        fun capture(name: String) {
            val dir = File("build/reports/sidebar-autohide").apply { mkdirs() }
            surface.makeImageSnapshot().use { image ->
                requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { File(dir, "$name.png").writeBytes(it.bytes) }
            }
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun idleBoundaryAndSmoothMouseRevealUseStableEdgeWithoutAccidentalNavigation() {
        for ((nav, size) in listOf("left" to IntSize(1120,760), "right" to IntSize(480,760))) Scene(nav, size = size).use { shot ->
            shot.until { shot.tabs().size == 5 && shot.clock.waiting() }
            val full = shot.viewport(); assertTrue(full >= 56f)
            val railCenter = shot.rail().boundsInRoot.center
            assertTrue(if (nav == "left") railCenter.x < 32f else railCenter.x > size.width - 32f)
            assertEquals("Свернуть боковую панель", shot.railLabel())
            shot.capture("$nav-open")
            shot.clock.advance(2999); shot.settle(); assertEquals(full, shot.viewport()); assertEquals(5, shot.tabs().size)
            shot.clock.advance(1)
            shot.until { shot.viewport() in 1f..(full - 1f) }
            assertTrue(shot.tabs().isEmpty(), "Exiting panel must not be actionable")
            shot.capture("$nav-sliding")
            shot.until { shot.viewport() == 0f && shot.tabs().isEmpty() }
            assertEquals(railCenter, shot.rail().boundsInRoot.center)
            assertEquals("Скрыта", shot.railState()); shot.capture("$nav-hidden")
            assertEquals("Открыть боковую панель", shot.railLabel())
            assertNotNull(shot.rail().config.getOrNull(SemanticsActions.OnClick))
            // The button should perform exactly the action advertised before
            // the pointer arrived, not auto-open first and close on the click.
            shot.move(railCenter); shot.settle(); assertEquals(0f, shot.viewport())
            shot.click(railCenter); shot.until { shot.viewport() == full && shot.tabs().size == 5 }
            assertEquals("Свернуть боковую панель", shot.railLabel())
            shot.click(railCenter); shot.until { shot.viewport() == 0f && shot.tabs().isEmpty() }
            assertEquals("Открыть боковую панель", shot.railLabel())
            assertEquals(railCenter, shot.rail().boundsInRoot.center)
            shot.clock.advance(30_000); shot.settle(); assertEquals(0f, shot.viewport())
            shot.move(shot.edgePoint()); shot.settle()
            assertEquals(0f, shot.viewport(), "Still hovering after a manual close must not reopen")
            // Repeated clicks work without having to leave the button.
            shot.click(railCenter); shot.until { shot.viewport() == full && shot.tabs().size == 5 }
            shot.click(railCenter); shot.until { shot.viewport() == 0f }
            shot.move(shot.mainPoint()); shot.move(shot.edgePoint())
            shot.until { shot.viewport() > 0f }
            shot.until { shot.viewport() == full && shot.tabs().size == 5 }
            assertTrue(shot.heading("Подключение")); assertEquals(railCenter, shot.rail().boundsInRoot.center)
            shot.clock.advance(30_000); shot.settle(); assertEquals(full, shot.viewport()) // hovered
            shot.move(railCenter)
            // A press that starts on the stable rail may drag outside; the panel
            // must not disappear under an active interaction before release.
            shot.press(railCenter); shot.move(shot.mainPoint())
            shot.clock.advance(30_000); shot.settle(); assertEquals(full, shot.viewport())
            shot.release(shot.mainPoint()); shot.until { shot.clock.waiting() }
            shot.clock.advance(2999); shot.settle(); assertEquals(full, shot.viewport())
            shot.clock.advance(1); shot.until { shot.viewport() == 0f }
        }
    }

    @Test fun keyboardAndMouseSelectionRemainUsableAndFocusDoesNotPinAfterMouseLeaves() {
        Scene("left", scale = 0f).use { shot ->
            shot.until { shot.tabs().size == 5 && shot.clock.waiting() }
            val full = shot.viewport()
            val server = requireNotNull(shot.tab("Серверы")).boundsInRoot.center
            shot.click(server); shot.until { shot.heading("Серверы") }
            shot.move(shot.mainPoint()); shot.until { shot.clock.waiting() }
            shot.clock.advance(3000); shot.until { shot.viewport() == 0f && shot.tabs().isEmpty() }
            assertTrue(shot.heading("Серверы"))
            // A hidden sidebar retains the disclosure control, not hidden tabs.
            // Enter toggles the advertised action, and a real Tab can enter the panel.
            shot.focusRail(); shot.until { shot.viewport() == 0f && shot.focusedRail() && shot.tabs().isEmpty() }
            shot.key(Key.Enter); shot.until { shot.viewport() == full && shot.focusedRail() && shot.tabs().size == 5 }
            shot.clock.advance(30_000); shot.settle(); assertEquals(full, shot.viewport())
            shot.key(Key.Enter); shot.until { shot.viewport() == 0f && shot.focusedRail() && shot.tabs().isEmpty() }
            shot.key(Key.Enter); shot.until { shot.viewport() == full && shot.focusedRail() && shot.tabs().size == 5 }
            shot.key(Key.Tab); shot.key(Key.Tab); shot.settle()
            assertTrue(shot.tabs().any { it.config.getOrNull(SemanticsProperties.Focused) == true },
                "Tab after the reveal handle and brand reaches an actual navigation item")
            assertTrue(shot.tabs().size == 5)
            assertFalse(shot.clock.waiting(), "Keyboard focus should cancel the idle timer")
            shot.capture("keyboard-open")
        }
    }

    @Test fun motionOffSnapsAndDesktopTopBottomAndMobileSideNavigationStayUnchanged() {
        for ((animated, scale) in listOf(false to 1f, true to 0f)) Scene("right", scale = scale, animated = animated).use { shot ->
            shot.until { shot.tabs().size == 5 && shot.clock.waiting() }
            val full = shot.viewport(); shot.clock.advance(3000); shot.until { shot.viewport() == 0f }
            shot.move(shot.edgePoint()); shot.until { shot.viewport() == full && shot.tabs().size == 5 }
        }
        for ((nav, desktop, lite) in listOf(Triple("left", false, false), Triple("right", false, false),
            Triple("top", true, false), Triple("bottom", true, false), Triple("left", true, true))) {
            Scene(nav, desktop, lite, IntSize(480,760), scale = 0f).use { shot ->
                shot.until { if (lite) shot.tagged("auto-hide-sidebar") == null && !shot.clock.waiting() else shot.tabs().size == 5 }
                shot.settle(); shot.clock.advance(30_000); shot.settle()
                assertNull(shot.tagged("sidebar-reveal")); assertFalse(shot.clock.waiting())
                assertEquals(if (lite) 0 else 5, shot.tabs().size)
            }
        }
    }
}
