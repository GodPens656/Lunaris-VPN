package dev.sever.client

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.sever.client.resources.Res
import kotlin.math.*

internal sealed interface NatureMotion
private class Lake(val bands: List<WaterBand>) : NatureMotion
private class Surf(val columns: List<SurfColumn>) : NatureMotion
private class SurfColumn(val x: Int, val top: Int, val bottom: Int, val crest: Int, val shore: Int)
private class Current(val path: Path, val travel: Offset)
private class Stream(val currents: List<Current>) : NatureMotion
private class Cascade(val jets: Current, val pool: Path, val impacts: List<Offset>) : NatureMotion

private fun List<List<AtlasPoint>>.outline() = Path().apply {
    for (ring in this@outline) {
        moveTo(ring.first().x.toFloat(), ring.first().y.toFloat())
        for (p in ring) lineTo(p.x.toFloat(), p.y.toFloat())
        close()
    }
}

internal suspend fun loadNatureMotion(scene: NatureLandscape, pixelMode: Boolean): NatureMotion {
    val masks = parseSceneMarks(Res.readBytes("files/nature-motion.json").decodeToString())
    val areas = masks.getValue(if (pixelMode) "${scene.id}_pixel" else scene.id).water
    val surface = areas.single { it.kind == WaterKind.Surface }
    fun jets(distance: Float) = Current(areas.single { it.kind == WaterKind.Fall }.polygons.outline(),
        Offset(0f, distance))
    return when (scene) {
        NatureLandscape.Aurora -> Lake(compileWater(surface))
        NatureLandscape.Sunset -> Surf(surfColumns(surface, pixelMode))
        NatureLandscape.Falls -> Cascade(jets(22f), surface.polygons.outline(),
            if (pixelMode) listOf(Offset(303f, 282f), Offset(411f, 282f), Offset(518f, 285f))
            else listOf(Offset(301f, 245f), Offset(411f, 246f), Offset(528f, 249f)))
        NatureLandscape.Meadow -> {
            // Ordered from the far bend to the foreground. Follow the turns between the rapids.
            val travel = if (pixelMode) listOf(Offset(-6f, 2f), Offset(8f, 2f),
                Offset(9f, 2f), Offset(-14f, 6f))
            else listOf(Offset(-6f, 1f), Offset(5f, 1f), Offset(7f, 1f), Offset(9f, 2f),
                Offset(6f, 5f), Offset(14f, 8f))
            require(travel.size == surface.polygons.size)
            Stream(surface.polygons.mapIndexed { i, ring -> Current(listOf(ring).outline(), travel[i]) } + jets(8f))
        }
        NatureLandscape.Default -> error("No water on the default background")
    }
}

// Split at each rock. Each column has fixed ends and two moving interior boundaries,
// so the original breaker and the foam on the sand can run up the beach in succession.
private const val COLUMN_WIDTH = 4
private fun surfColumns(area: WaterArea, pixel: Boolean): List<SurfColumn> = buildList {
    val mask = waterPixels(area)
    for (x in 0 until LANDMARK_W step COLUMN_WIDTH) {
        fun wet(y: Int) = (0 until COLUMN_WIDTH).all { mask[y * LANDMARK_W + x + it] }
        var y = 0
        while (y < LANDMARK_H) {
            while (y < LANDMARK_H && !wet(y)) y++
            val top = y
            while (y < LANDMARK_H && wet(y)) y++
            if (y - top < 12) continue
            val crest = (if (pixel) 265 + x / 19 else 223 + x / 17).coerceIn(top + 4, y - 6)
            val shore = (if (pixel) 297 + x / 10 else 266 + x / 8).coerceIn(crest + 3, y - 3)
            add(SurfColumn(x, top, y, crest, shore))
        }
    }
}

private const val TURN = 2f * PI.toFloat()

internal fun DrawScope.drawLakeWater(
    image: ImageBitmap, source: IntOffset, dimensions: IntSize, bands: List<WaterBand>, t: Float,
    colorFilter: ColorFilter? = null,
) {
    val target = IntSize(LANDMARK_W, LANDMARK_H)
    for (band in bands) {
        val phase = band.y * .38f + band.x * .007f
        val drift = (sin(phase - 1.65f * t) + .42f * sin(phase * 1.7f + 2.2f * t)) *
            min(band.pad / 1.42f, .75f + band.depth)
        val x = band.x.toFloat()
        val y = band.y.toFloat()
        clipRect(x, y, x + band.w, y + band.h) {
            translate(left = drift) {
                drawImage(image, source, dimensions, IntOffset.Zero, target,
                    colorFilter = colorFilter, filterQuality = FilterQuality.Low)
            }
        }
    }
}

internal fun DrawScope.drawNatureWater(image: ImageBitmap, top: Int, height: Int, motion: NatureMotion, t: Float) {
    val source = IntOffset(0, top)
    val dimensions = IntSize(image.width, height)
    val target = IntSize(LANDMARK_W, LANDMARK_H)
    // Intersect the stationary and moving masks. A scrolling texture can never pull
    // grass or rocks into the stream. Fade out one copy while the other passes it.
    fun current(flow: Current, cycle: Float) {
        clipPath(flow.path) {
            for (i in 0..1) {
                val p = (cycle + i * .5f) % 1f
                val delta = flow.travel * (p - .5f)
                translate(delta.x, delta.y) {
                    clipPath(flow.path) {
                        drawImage(image, source, dimensions, IntOffset.Zero, target,
                            alpha = .5f - .5f * cos(TURN * p), filterQuality = FilterQuality.Low)
                    }
                }
            }
        }
    }
    when (motion) {
        is Lake -> drawLakeWater(image, source, dimensions, motion.bands, t)
        is Surf -> {
            val sx = image.width.toFloat() / LANDMARK_W
            val sy = height.toFloat() / LANDMARK_H
            for (c in motion.columns) {
                val phase = t * (TURN / 4.8f) + .25f * sin(c.x * .018f)
                // Shelter the water beside the rocks, particularly the break in the foam on the left.
                val exposure = ((c.x - 206f) / 58f).coerceIn(.08f, 1f)
                val crest = c.crest + exposure * sin(phase) * min(10f, min(c.crest - c.top, c.bottom - c.crest) * .38f)
                val run = exposure * min(16f, min(c.shore - c.crest, c.bottom - c.shore) * .65f)
                val shore = max(crest + 1f, c.shore + run * sin(phase - 1.12f))
                val x = (c.x * sx).roundToInt()
                val w = ((c.x + COLUMN_WIDTH) * sx).roundToInt() - x
                fun section(a: Int, b: Int, start: Float, end: Float) {
                    val y = (a * sy).roundToInt()
                    val h = (b * sy).roundToInt() - y
                    withTransform({
                        translate(c.x.toFloat(), start)
                        scale(1f, (end - start) / h, Offset.Zero)
                    }) {
                        drawImage(image, IntOffset(x, top + y), IntSize(w, h),
                            IntOffset.Zero, IntSize(COLUMN_WIDTH, h), filterQuality = FilterQuality.Low)
                    }
                }
                section(c.top, c.crest, c.top.toFloat(), crest)
                section(c.crest, c.shore, crest, shore)
                section(c.shore, c.bottom, shore, c.bottom.toFloat())
            }
        }
        is Stream -> motion.currents.forEachIndexed { index, flow -> current(flow, t * 1.4f + index * .21f) }
        is Cascade -> {
            current(motion.jets, t * 2.5f)
            clipPath(motion.pool) {
                for ((i, impact) in motion.impacts.withIndex()) {
                    for (n in 0..3) {
                        val p = (t / 3.2f + n * .25f + i * .13f) % 1f
                        val radius = (if (i == 1) 116f else 73f) * p
                        val extent = Offset(radius, radius * .44f)
                        val alpha = .64f * (1f - p) * sin(min(1f, p * 5f) * PI.toFloat() / 2)
                        drawArc(Color(0xFF065364), 12f, 156f, false, impact - extent + Offset(0f, 1.6f),
                            Size(radius * 2, extent.y * 2), alpha, style = Stroke(1.7f))
                        drawArc(Color(0xFFDCFFFF), 12f, 156f, false, impact - extent,
                            Size(radius * 2, extent.y * 2), alpha, style = Stroke(1.65f))
                    }
                }
            }
        }
    }
}
