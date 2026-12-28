package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Shorelines in the same 640 × 360 mask space as the other landscapes.
// The two tall foreground pines split the wide lake into three visible areas.
private fun lakeBands(wide: Boolean): List<WaterBand> {
    val outlines = if (wide) listOf(
        listOf(0 to 258, 166 to 258, 156 to 276, 148 to 266, 134 to 286, 129 to 298,
            122 to 294, 112 to 312, 96 to 307, 84 to 288, 70 to 300, 53 to 292,
            45 to 278, 36 to 288, 27 to 267, 18 to 275, 9 to 259),
        listOf(210 to 258, 442 to 258, 425 to 292, 417 to 304, 405 to 289,
            389 to 319, 382 to 312, 368 to 330, 340 to 337, 315 to 345, 288 to 332,
            276 to 315, 269 to 322, 256 to 295, 245 to 308, 233 to 280, 222 to 291),
        listOf(474 to 258, 637 to 258, 622 to 276, 614 to 268, 604 to 285, 596 to 278,
            583 to 298, 556 to 294, 542 to 307, 521 to 292, 512 to 301, 495 to 267, 486 to 282),
    ) else listOf(
        listOf(95 to 256, 578 to 256, 539 to 283, 510 to 279, 488 to 297, 454 to 307,
            432 to 326, 333 to 334, 280 to 322, 251 to 313, 210 to 291, 180 to 299,
            151 to 275, 132 to 285),
    )
    val polygons = outlines.map { ring -> ring.map { (x, y) -> AtlasPoint(x, y) } }
    return compileWater(WaterArea(WaterKind.Surface, polygons, emptyList()))
}

@Composable
internal fun LiteLakeWater(bitmap: ImageBitmap, wide: Boolean, filter: ColorFilter) {
    val bands = key(wide) {
        produceState<List<WaterBand>?>(null) {
            value = withContext(Dispatchers.Default) { lakeBands(wide) }
        }.value
    } ?: return
    val time = rememberWallpaperTime(true)
    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
        if (size.isEmpty()) return@Canvas
        // Mirror the centered ContentScale.Crop of the image, including vertical crops.
        val zoom = maxOf(size.width / bitmap.width, size.height / bitmap.height)
        val width = (bitmap.width * zoom).roundToInt()
        val height = (bitmap.height * zoom).roundToInt()
        val left = ((size.width - width) / 2f).roundToInt()
        val top = ((size.height - height) / 2f).roundToInt()
        clipRect {
            withTransform({
                translate(left.toFloat(), top.toFloat())
                scale(width.toFloat() / LANDMARK_W, height.toFloat() / LANDMARK_H, Offset.Zero)
            }) {
                drawLakeWater(bitmap, IntOffset.Zero, IntSize(bitmap.width, bitmap.height), bands, time.floatValue, filter)
            }
        }
    }
}
