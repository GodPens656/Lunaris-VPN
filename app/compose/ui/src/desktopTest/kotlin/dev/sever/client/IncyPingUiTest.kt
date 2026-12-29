package dev.sever.client

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.jetbrains.skia.Surface
import kotlin.test.*

/** Drives the same settings picker and save command as Android/desktop, with no native client. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class IncyPingUiTest {
    @Test fun serverListKeepsOrderUntilTheLastMeasurement() {
        fun state(running: Boolean, ms: Int) = buildJsonObject {
            put("measuring", running)
            putJsonArray("profiles") {
                for (id in listOf("a", "b")) add(buildJsonObject { put("key", id) })
            }
            putJsonObject("latency") {
                putJsonObject("a") { put("milliseconds", ms) }
                putJsonObject("b") { put("milliseconds", 10) }
            }
        }
        val before = ServerRows(state(false, 50), null)
        val during = ServerRows(state(true, 1), before)
        val done = ServerRows(state(false, 1), during)
        kotlin.test.assertSame(before.sorted, during.sorted)
        kotlin.test.assertEquals("b", during.sorted.first().text("key"))
        kotlin.test.assertEquals("a", done.sorted.first().text("key"))
    }

    @Test fun missingPreferenceStartsAtProxyGet() = checkPicker(null, false)
    @Test fun invalidPreferenceStartsAtProxyGet() = checkPicker("obsolete", false)
    @Test fun explicitIncySurvivesUpgrade() = checkPicker("incy", true)
    @Test fun explicitProxyGetSurvivesUpgrade() = checkPicker("proxy", false)

    private fun checkPicker(initial: String?, startAtIncy: Boolean) {
        var saved = initial
        val client = object : Client {
            fun data() = buildJsonObject { putJsonObject("settings") { saved?.let { put("latency_method", it) } } }
            override suspend fun start() = data()
            override suspend fun request(method: String, args: JsonObject): JsonElement {
                if (method == "settings") saved = args.getValue("latency_method").jsonPrimitive.content
                return data()
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = LunarisModel(client, scope)
        model.command("snapshot")
        val size = IntSize(420, 560)
        val owners = mutableListOf<SemanticsOwner>()
        val context = object : PlatformContext by PlatformContext.Empty {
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
        val surface = Surface.makeRasterN32Premul(size.width, size.height)
        val scene = CanvasLayersComposeScene(size = size, platformContext = context, coroutineContext = Dispatchers.Unconfined)
        var time = 0L
        fun frame() { time += 16_000_000L; scene.render(surface.canvas.asComposeCanvas(), time) }
        fun find(text: String, clickable: Boolean = false): SemanticsNode? =
            owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }.firstOrNull {
                it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text.startsWith(text) } == true &&
                    (!clickable || it.config.getOrNull(SemanticsActions.OnClick)?.action != null)
            }
        fun click(text: String) {
            repeat(30) {
                frame()
                val action = find(text, true)?.config?.getOrNull(SemanticsActions.OnClick)?.action
                if (action != null) { assertTrue(action.invoke()); repeat(18) { frame() }; return }
            }
            fail("Missing clickable option: " + text)
        }
        try {
            scene.setContent { MaterialTheme { ProbeMethodPicker(model, "Метод проверки", showHelp = true) } }
            repeat(10) { frame() }
            val first = if (startAtIncy) "Incy Ping (оценка)" else "PROXY GET"
            assertNotNull(find(first))
            assertEquals(initial, saved, "Rendering an implicit default must not write a preference")
            if (startAtIncy) {
                click(first)
                click("PROXY GET")
                assertEquals("proxy", saved)
            }
            click("PROXY GET")
            click("Incy Ping (оценка)")
            assertEquals("incy", saved)
            assertNotNull(find("Incy Ping: время GET"))
            click("Incy Ping (оценка)")
            click("PROXY GET")
            assertEquals("proxy", saved)
            assertNull(find("Incy Ping: время GET"))
        } finally { scene.close(); surface.close(); scope.cancel() }
    }
}
