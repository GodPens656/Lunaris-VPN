package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.sever.client.resources.Res
import dev.sever.client.resources.nature_atlas
import dev.sever.client.resources.realistic_aurora
import dev.sever.client.resources.realistic_meadow
import dev.sever.client.resources.realistic_sunset
import dev.sever.client.resources.realistic_waterfalls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.imageResource
import kotlin.math.roundToInt

internal enum class NatureLandscape(val id: String, val title: String, val row: Int? = null) {
    Default("default", "Стандартный фон"),
    Aurora("aurora", "Северное сияние", 0),
    Sunset("sunset", "Закат у моря", 1),
    Falls("falls", "Лесные водопады", 2),
    Meadow("meadow", "Альпийский луг", 3);

    val supportsWaterMotion: Boolean get() = this == Aurora
}

internal fun natureImage(scene: NatureLandscape, pixelMode: Boolean) =
    if (pixelMode) Res.drawable.nature_atlas else when (scene) {
        NatureLandscape.Default -> error("The default background has no nature image")
        NatureLandscape.Aurora -> Res.drawable.realistic_aurora
        NatureLandscape.Sunset -> Res.drawable.realistic_sunset
        NatureLandscape.Falls -> Res.drawable.realistic_waterfalls
        NatureLandscape.Meadow -> Res.drawable.realistic_meadow
    }

@Composable
internal fun NatureBackground(scene: NatureLandscape, pixelMode: Boolean, modifier: Modifier) {
    if (scene == NatureLandscape.Default) return
    val atlas = imageResource(natureImage(scene, pixelMode))
    val systemMotion = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val active = scene.supportsWaterMotion && LocalLandmarkMotion.current && systemMotion > 0f
    // A changed selection must never display a previous landscape's moving areas.
    val motion = if (active) key(scene, pixelMode) {
        produceState<NatureMotion?>(null) {
            value = withContext(Dispatchers.Default) { loadNatureMotion(scene, pixelMode) }
        }.value
    } else null
    val time = rememberWallpaperTime(motion != null)
    Canvas(modifier.semantics { contentDescription = "Пейзаж: ${scene.title}" }) {
        drawNatureFrame(atlas, scene.row.takeIf { pixelMode }, motion, time.floatValue)
    }
}

internal fun DrawScope.drawNatureFrame(atlas: ImageBitmap, row: Int?, motion: NatureMotion?, seconds: Float) {
    if (size.isEmpty()) return
    // Inset each strip to keep neighbouring rows out of the texture filter.
    val top = if (row == null) 0 else atlas.height * row / 4 + 2
    val height = if (row == null) atlas.height else atlas.height * (row + 1) / 4 - 2 - top
    val width = (height * size.width / size.height).roundToInt().coerceIn(1, atlas.width)
    val left = ((atlas.width - width) * .56f).roundToInt()
    drawImage(atlas, srcOffset = IntOffset(left, top), srcSize = IntSize(width, height),
        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Low)
    if (motion == null) return
    // Map the full 640 × 360 mask through the same horizontal crop as the still image.
    clipRect {
        withTransform({
            translate(-left * size.width / width, 0f)
            scale(size.width * atlas.width / width / LANDMARK_W, size.height / LANDMARK_H, Offset.Zero)
        }) {
            drawNatureWater(atlas, top, height, motion, seconds)
        }
    }
}
