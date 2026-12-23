package dev.sever.client

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.awt.image.BufferedImage
import java.awt.RenderingHints
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertTrue

// ImageIO does not ship a WebP reader. Decode a source reference without installing plugins.
internal fun ByteArray.decodeReferencePanorama(): BufferedImage {
    val bitmap = decodeToImageBitmap()
    val argb = IntArray(bitmap.width * bitmap.height)
    bitmap.readPixels(argb)
    return BufferedImage(bitmap.width, bitmap.height, BufferedImage.TYPE_INT_ARGB).apply {
        setRGB(0, 0, width, height, argb, 0, width)
    }
}

// Use an independent resampler that matches the photographic layer's bilinear filtering.
internal fun BufferedImage.scaledPhoto(w: Int, h: Int): BufferedImage {
    val result = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = result.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        // Fit the actual 1672 × 941 photos inside the rounded 16:9 preview bounds.
        val ratio = width.toDouble() / height
        val targetH = (w / ratio).roundToInt().coerceAtMost(h)
        val targetW = if ((w / ratio).roundToInt() <= h) w else (h * ratio).roundToInt()
        g.drawImage(this, (w - targetW + 1) / 2, (h - targetH + 1) / 2, targetW, targetH, null)
    } finally { g.dispose() }
    return result
}

/** Optional real Compose UI renders with a synthetic, in-memory Client. Never starts
 * the native VPN or connects to a server. Set LUNARIS_LANDMARK_PREVIEW_DIR to enable. */
class LandmarkPreviewTest {
    private data class Place(val code: String, val label: String)
    private val places = listOf("nl", "us", "hk", "sg", "gb", "be", "fi", "se", "mc", "sk",
        "al", "am", "ge", "kz", "dk").map { code ->
        val flag = buildString {
            code.forEach { append('\uD83C'); append((0xDDE6 + it.code - 'a'.code).toChar()) }
        }
        Place(code, "$flag ${atlasLandmarks.getValue(code).locality}")
    } + Place("jp", "🇯🇵 Резерв")

    // The test fixture below fixes window sizes/density. Check the renderer actually
    // displayed the *selected* artwork, not its loading state/a stale previous city.
    // Sample a grid because foreground controls cover different parts of each banner.
    private fun matchesSelected(frame: BufferedImage, reference: BufferedImage, wide: Boolean): Boolean {
        val x0 = if (wide) 266 else 14; val y0 = if (wide) 88 else 72
        val w = if (wide) 822 else 384; val h = (w * 9 + 8) / 16
        val scaled = reference.scaledPhoto(w,h)
        var tested = 0; var same = 0
        for (dy in 15 until h - 9 step 9) for (dx in 13 until w - 9 step 11) {
            val a = scaled.getRGB(dx,dy); val b = frame.getRGB(x0 + dx,y0 + dy)
            tested++
            if ((0..2).all { k -> kotlin.math.abs(((a ushr (8*k)) and 255) - ((b ushr (8*k)) and 255)) <= 4 }) same++
        }
        return same * 100 >= 45 * tested
    }

    private class PreviewClient(val options: List<Place>, initial: Place) : Client {
        @Volatile var selected = initial
        private fun snapshot() = buildJsonObject {
            put("version", "1.2.0"); put("status", "disconnected"); put("selected", selected.code)
            putJsonObject("settings") { put("auto_server", false); put("mode", "proxy") }
            putJsonArray("profiles") {
                options.forEach { p -> add(buildJsonObject {
                    put("key", p.code); put("name", p.label); put("protocol", "vless")
                }) }
            }
        }
        override suspend fun start() = snapshot()
        override suspend fun request(method: String, args: JsonObject): JsonElement =
            if (method == "snapshot") snapshot() else JsonNull
    }

    @Suppress("DEPRECATION")
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun renderAtlasOnHomeScreen() {
        val target = System.getenv("LUNARIS_LANDMARK_PREVIEW_DIR")?.let(::File) ?: return
        target.mkdirs()
        val homeMotion = System.getenv("LUNARIS_LANDMARK_HOME_MOTION_DIR")?.let(::File)
        for ((wide, light) in listOf(true to false, false to false, true to true, false to true)) {
            val selection = if (light) places.take(1) else places
            val client = PreviewClient(places, selection.first())
            val platform = object : AppPlatform {
                override val desktop = wide
                override fun readAppearance() = """{"show_hall":true,"show_flag":false,"animate_transitions":false,"scheme":"${if(light) "light" else "dark"}","wallpaper":"waves","theme":"material"}"""
                override fun saveAppearance(value: String) {}
                override fun copySubscriptionLink(link: String) {}
                override fun dateTime(epochSeconds: Double) = ""
            }
            val scene = ImageComposeScene(if (wide) 1120 else 412, if (wide) 780 else 860,
                density = Density(1f)) {
                WithTestAtlas { LunarisApp(client, platform, { 1_800_000_000_000L }, animateWallpaper = homeMotion != null, systemDark = !light) }
            }
            try {
                for (p in selection) {
                    client.selected = p
                    val expected = if (p.code in atlasLandmarks) runBlocking {
                        val bytes = referenceAtlasBytes(p.code, Appearance().pixelMode)
                        bytes.decodeReferencePanorama()
                    } else null
                    val begin = System.nanoTime()
                    val deadline = begin + 12_000_000_000L
                    var next = begin + 250_000_000L
                    var selectedBytes: ByteArray? = null
                    do {
                        val now = System.nanoTime()
                        scene.render(now).use { frame ->
                            if (now >= next) {
                                next = now + 240_000_000L
                                requireNotNull(frame.encodeToData(EncodedImageFormat.PNG)).use { data ->
                                    val bytes = data.bytes
                                    val ok = if (expected != null) matchesSelected(ImageIO.read(bytes.inputStream()), expected, wide)
                                        else now - begin > 1_600_000_000L
                                    if (ok) selectedBytes = bytes
                                }
                            }
                        }
                        if (selectedBytes == null) Thread.sleep(24)
                    } while (selectedBytes == null && System.nanoTime() < deadline)
                    val output = File(target, p.code.uppercase() + (if (light) "-light" else "") + if (wide) "-desktop.png" else "-phone.png")
                    output.writeBytes(requireNotNull(selectedBytes) { "Selected panorama ${p.code} never reached ${if(wide) "desktop" else "phone"} Home" })
                    assertTrue(output.length() > 5_000)
                    // Verify the live clock, real profile selection and actual home composable
                    // together. Only the user-facing connection banner is exported.
                    if (homeMotion != null && wide && !light && p.code == "dk") {
                        homeMotion.mkdirs()
                        val baseTime = System.nanoTime()
                        repeat(96) { i ->
                            scene.render(baseTime + i * 50_000_000L).use { frame ->
                                requireNotNull(frame.encodeToData(EncodedImageFormat.PNG)).use { data ->
                                    val full = ImageIO.read(data.bytes.inputStream())
                                    // Native 1120×780 layout, density=1, no fabricated controls.
                                    val crop = full.getSubimage(266, 88, 822, 462)
                                    val rgb = BufferedImage(crop.width, crop.height, BufferedImage.TYPE_INT_RGB)
                                    val g = rgb.createGraphics(); try { g.drawImage(crop, 0, 0, null) } finally { g.dispose() }
                                    check(ImageIO.write(rgb, "bmp", File(homeMotion, "%03d.bmp".format(i))))
                                }
                            }
                        }
                    }
                }
            } finally { scene.close() }
        }
    }
}
