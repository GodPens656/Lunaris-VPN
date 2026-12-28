package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.Modifier
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.*

/** The transport editor uses the actual flag atlas, not platform-dependent emoji glyphs. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class TransportFlagUiTest {
    @Test
    fun selectedServerKeepsItsNameAndDrawsBothColorFlags() {
        val name = "\uD83C\uDDF8\uD83C\uDDEA Stockholm · \uD83C\uDDE9\uD83C\uDDF0 København"
        val pixels = renderName(name)
        assertTrue(pixels.count { rgb -> red(rgb) < 70 && green(rgb) in 65..180 && blue(rgb) > 130 } > 15,
            "The Sweden flag must contain its blue artwork")
        assertTrue(pixels.count { rgb -> red(rgb) > 225 && green(rgb) > 150 && blue(rgb) < 90 } > 8,
            "The Sweden flag must contain its yellow cross")
        assertTrue(pixels.count { rgb -> red(rgb) > 150 && green(rgb) < 75 && blue(rgb) < 95 } > 15,
            "The Denmark flag must contain its red artwork")
    }

    @Test
    fun plainIsoLettersRemainLiteralTextNotNationalFlags() {
        val pixels = renderName("SE Stockholm · DK København")
        assertEquals(0, pixels.count { rgb -> red(rgb) > 225 && green(rgb) > 150 && blue(rgb) < 90 },
            "Ordinary server names must not acquire flag artwork")
    }

    private fun red(rgb: Int) = rgb ushr 16 and 255
    private fun green(rgb: Int) = rgb ushr 8 and 255
    private fun blue(rgb: Int) = rgb and 255

    private fun renderName(name: String): List<Int> {
        val state = buildJsonObject {
            put("selected", "test")
            putJsonObject("settings") { put("core", "sing-box") }
            putJsonArray("profiles") { add(buildJsonObject {
                put("key", "test")
                put("name", name)
                putJsonObject("transport_support") {
                    put("sing_mux", true)
                    put("xray_mux", true)
                    put("xray_fragment", true)
                    put("mux_note", "Test")
                }
            }) }
        }
        val client = object : Client {
            override suspend fun start() = state
            override suspend fun request(method: String, args: JsonObject): JsonElement = state
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = LunarisModel(client, scope)
        model.command("snapshot")
        val size = IntSize(460, 700)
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
        var stamp = 0L
        try {
            scene.setContent { MaterialTheme { Column(Modifier.fillMaxWidth()) { ProfileTransportEditor(model, state) } } }
            repeat(15) { stamp += 16_000_000L; scene.render(surface.canvas.asComposeCanvas(), stamp) }
            val title = assertNotNull(owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
                .firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == name } == true },
                "Full original label must remain accessible")
            val b = title.boundsInRoot
            val left = floor(b.left).toInt().coerceIn(0, size.width - 1)
            val top = floor(b.top).toInt().coerceIn(0, size.height - 1)
            val right = ceil(b.right).toInt().coerceIn(left + 1, size.width)
            val bottom = ceil(b.bottom).toInt().coerceIn(top + 1, size.height)
            return surface.makeImageSnapshot().use { image ->
                requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { data ->
                    ImageIO.read(data.bytes.inputStream()).getRGB(left, top, right - left, bottom - top, null, 0, right - left).toList()
                }
            }
        } finally {
            scene.close()
            surface.close()
            scope.cancel()
        }
    }
}
