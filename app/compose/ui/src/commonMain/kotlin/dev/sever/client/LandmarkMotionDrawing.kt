package dev.sever.client

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.*

internal data class WaterCrest(val x: Int, val y: Int, val width: Int, val travel: Int, val phase: Float)
internal val ImageBitmap.landmarkFilter: FilterQuality
    get() = if (width == LANDMARK_W && height == LANDMARK_H) FilterQuality.None else FilterQuality.Low
internal class PreparedLandmarkMotion(val bands: List<WaterBand>, val crests: List<WaterCrest>,
    val phase: Float, val crestColor: Color)

internal fun prepareLandmarkMotion(code: String, marks: SceneMarks): PreparedLandmarkMotion {
    val bands = marks.water.flatMap(::compileWater)
    val seed = code.fold(91) { acc, c -> acc * 31 + c.code }
    val crests = bands.mapNotNull { band ->
        val pattern = (band.x * 17 + band.y * 29 + seed) and Int.MAX_VALUE
        if (band.fall || band.w < 18 || pattern % 23 != 0) null else {
            val width = minOf(band.w / 3, 3 + (8 * band.depth).roundToInt())
            val travel = minOf(6, band.w - width - 1)
            val index = pattern % (band.w - width - travel).coerceAtLeast(1)
            WaterCrest(band.x + index, band.y, width, travel, band.phase + pattern % 13)
        }
    }
    return PreparedLandmarkMotion(bands, crests, (seed % 89) / 89f * 6.283185f, Color(0xFFD8E5DD))
}

/** Painting-space water displacement only. The original reflected colors move
 * inside the authored mask; there are no other overlays in this scene. */
internal fun DrawScope.drawLandmarkWater(m: PreparedLandmarkMotion, bitmap: ImageBitmap,
    seconds: Float) {
    val angle = (seconds % 4.8f) * (2f * PI.toFloat() / 4.8f) + m.phase
    val sx = bitmap.width.toFloat() / LANDMARK_W
    val sy = bitmap.height.toFloat() / LANDMARK_H
    val filter = bitmap.landmarkFilter
    for (b in m.bands) {
        val amount = b.shift(angle)
        if (amount == 0) continue
        val x = if (b.fall) b.x else b.x + amount
        val y = if (b.fall) b.y + amount else b.y
        // Round endpoints, not lengths, so adjacent strips use contiguous source pixels.
        val src = IntOffset((x * sx).roundToInt(), (y * sy).roundToInt())
        val dims = IntSize(((x + b.w) * sx).roundToInt() - src.x, ((y + b.h) * sy).roundToInt() - src.y)
        drawImage(bitmap, src, dims, IntOffset(b.x, b.y), IntSize(b.w, b.h), filterQuality = filter)
    }
    for (c in m.crests) {
        val pulse = ((sin(c.phase - angle) - 0.25f) / 0.75f).coerceIn(0f, 1f)
        if (pulse == 0f) continue
        val offset = ((0.5f + 0.5f * sin(c.phase + angle)) * c.travel).roundToInt()
        drawRect(m.crestColor, Offset((c.x + offset).toFloat(), c.y.toFloat()),
            Size(c.width.toFloat(), 1f), alpha = pulse * pulse * 0.115f)
    }
}
