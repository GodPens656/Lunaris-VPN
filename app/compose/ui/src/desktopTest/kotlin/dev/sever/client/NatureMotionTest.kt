package dev.sever.client

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.sever.client.resources.Res
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.test.*

class NatureMotionTest {
    private val scenes = NatureLandscape.entries.filter { it.row != null }

    @Test fun onlyAuroraSupportsWaterMotion() {
        assertEquals(listOf(NatureLandscape.Aurora), NatureLandscape.entries.filter { it.supportsWaterMotion })
    }

    private suspend fun image(scene: NatureLandscape, pixel: Boolean): ImageBitmap {
        val file = if (pixel) "nature_atlas.png"
            else "realistic_${if (scene == NatureLandscape.Falls) "waterfalls" else scene.id}.jpg"
        return Res.readBytes("drawable/$file").decodeToImageBitmap()
    }

    private fun render(image: ImageBitmap, row: Int?, motion: NatureMotion?, w: Int, h: Int, t: Float): IntArray {
        val output = ImageBitmap(w, h)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(output), Size(w.toFloat(), h.toFloat())) {
            drawNatureFrame(image, row, motion, t)
        }
        return IntArray(w * h).also { output.readPixels(it) }
    }

    @Test fun motionFollowsWaterThroughBothCropsAndStyles() = runBlocking {
        val masks = parseSceneMarks(Res.readBytes("files/nature-motion.json").decodeToString())
        for (pixel in listOf(false, true)) for (scene in scenes) {
            val art = image(scene, pixel)
            val row = scene.row.takeIf { pixel }
            val key = if (pixel) "${scene.id}_pixel" else scene.id
            val motion = loadNatureMotion(scene, pixel)
            val masksByKind = masks.getValue(key).water.map { waterPixels(it) }
            val height = if (row == null) art.height else art.height * (row + 1) / 4 - art.height * row / 4 - 4
            for ((w, h) in listOf(381 to 205, 824 to 244)) {
                val width = min(art.width, (height * w.toFloat() / h).roundToInt())
                val left = ((art.width - width) * .56f).roundToInt()
                val original = render(art, row, null, w, h, 0f)
                assertContentEquals(original, render(art, row, null, w, h, 2f))
                val a = render(art, row, motion, w, h, .17f)
                val b = render(art, row, motion, w, h, 1.43f)
                val changes = IntArray(masksByKind.size)
                for (i in a.indices) {
                    if (a[i] == original[i] && b[i] == original[i]) continue
                    val x = ((left + (i % w + .5) * width / w) * LANDMARK_W / art.width).toInt()
                    val y = ((i / w + .5) * LANDMARK_H / h).toInt()
                    // A destination pixel covers up to two mask pixels at phone resolution.
                    // Include rounding of polygon edges to the mask grid.
                    val dx = ceil(.5 + .5 * width * LANDMARK_W / art.width / w).toInt()
                    val dy = ceil(.5 + .5 * LANDMARK_H / h).toInt()
                    val kind = masksByKind.indexOfFirst { mask ->
                        (max(0, y - dy)..min(LANDMARK_H - 1, y + dy)).any { yy ->
                            (max(0, x - dx)..min(LANDMARK_W - 1, x + dx)).any { xx -> mask[yy * LANDMARK_W + xx] }
                        }
                    }
                    if (kind < 0) fail("Dry pixel moved in $key at $x,$y ($w × $h)")
                    if (a[i] != b[i]) changes[kind]++
                }
                assertTrue(changes.all { it > 5 }, "Missing motion in $key at $w × $h: ${changes.toList()}")
            }
        }
    }

    @Test fun renderPreview() = runBlocking {
        val dir = System.getenv("LUNARIS_NATURE_PREVIEW_DIR")?.let(::File) ?: return@runBlocking
        for (pixel in listOf(false, true)) {
            val assets = scenes.map { scene ->
                image(scene, pixel) to if (scene.supportsWaterMotion) loadNatureMotion(scene, pixel) else null
            }
            val w = 640
            val h = 200
            val folder = File(dir, if (pixel) "pixel" else "photo").apply { mkdirs() }
            repeat(96) { frame ->
                val result = BufferedImage(w * 2, h * 2, BufferedImage.TYPE_INT_RGB)
                for ((i, asset) in assets.withIndex()) {
                    val pixels = render(asset.first, i.takeIf { pixel }, asset.second, w, h, frame / 20f)
                    result.setRGB(i % 2 * w, i / 2 * h, w, h, pixels, 0, w)
                }
                ImageIO.write(result, "png", File(folder, "$frame.png"))
            }
        }
    }
}
