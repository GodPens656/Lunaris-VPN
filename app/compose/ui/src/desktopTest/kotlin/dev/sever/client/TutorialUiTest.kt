package dev.sever.client

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.File
import kotlin.test.*

/** Render and drive the real modal offscreen. No VPN engine, network, or personal app data. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class TutorialUiTest {
    private class DialogFixture(val w: Int, val h: Int, font: Float = 1f) : AutoCloseable {
        val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(w, h)
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo {
                override val containerSize = IntSize(w, h)
            }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        }
        private val scene = CanvasLayersComposeScene(size = IntSize(w, h), platformContext = context,
            coroutineContext = Dispatchers.Unconfined)
        var marker: String? = null
        val session = TutorialSession(null, { marker = it; true })
        val available = mutableStateOf(true)
        private var stamp = 1_000_000_000L
        init {
            scene.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalScreenTransitions provides false, LocalDensity provides Density(1f, font)) {
                        TutorialHost(session, available.value)
                    }
                }
            }
        }
        fun render() {
            stamp += 16_000_000L
            scene.render(surface.canvas.asComposeCanvas(), stamp)
        }
        private fun node(label: String) = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
            .firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true }
        fun waitFor(label: String): SemanticsNode {
            val end = System.nanoTime() + 4_000_000_000
            do {
                render()
                node(label)?.let { return it }
                Thread.sleep(6)
            } while (System.nanoTime() < end)
            error("Не найден элемент: $label")
        }
        fun click(label: String) {
            val target = waitFor(label)
            val bounds = target.boundsInRoot
            assertTrue(bounds.width > 0 && bounds.height > 0 && bounds.left >= 0 && bounds.top >= 0 &&
                bounds.right <= w + 1 && bounds.bottom <= h + 1, "$label outside ${w}x$h: $bounds")
            assertEquals(true, target.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke(), label)
            render()
        }
        fun capture(name: String) {
            repeat(2) { render() }
            val file = File("build/reports/tutorial-ui/$name.png")
            file.parentFile.mkdirs()
            surface.makeImageSnapshot().use { image ->
                requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { file.writeBytes(it.bytes) }
            }
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun smallPhoneWithLargeTextCompletesAllFourSteps() {
        DialogFixture(360, 640, 1.2f).use { ui ->
            ui.waitFor("Пройти обучение?")
            ui.capture("phone-invitation")
            ui.click("Да")
            ui.waitFor("Добавьте профиль")
            ui.click("Далее")
            ui.waitFor("Выберите сервер")
            ui.click("Назад")
            ui.waitFor("Добавьте профиль")
            ui.click("Далее")
            // If another modal takes priority, we preserve the current step.
            ui.available.value = false
            repeat(5) { ui.render() }
            assertEquals(TutorialPage.Server, ui.session.page)
            ui.available.value = true
            ui.click("Далее")
            ui.waitFor("Включите VPN")
            ui.capture("phone-connection")
            ui.click("Далее")
            ui.waitFor("Настройте внешний вид")
            ui.click("Готово")
            assertNull(ui.session.page)
            assertEquals(TUTORIAL_REVISION.toString(), ui.marker)
        }
    }

    @Test fun desktopCanDeclinePermanentlyAndReplayWithoutChangingChoice() {
        DialogFixture(1080, 790).use { ui ->
            ui.waitFor("Пройти обучение?")
            assertFalse(ui.session.dontRemind)
            ui.click("Не напоминать")
            ui.click("Нет")
            assertNull(ui.session.page)
            assertEquals(NEVER_PROMPT, ui.marker)
            ui.session.start()
            ui.waitFor("Добавьте профиль")
            ui.capture("desktop-import")
            ui.click("Выйти из обучения")
            assertNull(ui.session.page)
            assertEquals(NEVER_PROMPT, ui.marker)
        }
    }
}
