package dev.sever.client

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.sever.client.resources.Res
import dev.sever.client.resources.hall_desktop
import dev.sever.client.resources.hall_phone
import dev.sever.client.resources.lunaris_flags
import dev.sever.client.resources.realistic_hall_desktop
import dev.sever.client.resources.realistic_hall_desktop_day
import dev.sever.client.resources.realistic_hall_phone
import dev.sever.client.resources.realistic_hall_phone_day
import org.jetbrains.compose.resources.imageResource
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class HallScene(
    val flag: CountryFlag?, val animate: Boolean, val dark: Boolean, val landmark: AtlasLandmark? = null,
    val nature: NatureLandscape? = null,
    val pixelMode: Boolean = false,
    val moon: Boolean = false,
)

private val daylight = ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    1.24f, 0.26f, 0f, 0f, 18f,
    0.28f, 1.15f, 0f, 0f, 42f,
    0.46f, 0.10f, 1.05f, 0f, 58f,
    0f, 0f, 0f, 1f, 0f,
)))

// Attachment point on the pole and space for the cloth, in source pixels.
private class HallArt(val width: Int, val height: Int, val pole: IntOffset, val flagBox: IntSize)

private val phoneArt = HallArt(1774, 887, IntOffset(282, 346), IntSize(90, 60))
private val desktopArt = HallArt(2172, 724, IntOffset(1086, 254), IntSize(90, 60))

@Composable
internal fun HallBackground(scene: HallScene, compact: Boolean, modifier: Modifier) {
    val art = if (compact) phoneArt else desktopArt
    val landscape = imageResource(when {
        scene.pixelMode -> if (compact) Res.drawable.hall_phone else Res.drawable.hall_desktop
        compact -> if (scene.dark) Res.drawable.realistic_hall_phone else Res.drawable.realistic_hall_phone_day
        else -> if (scene.dark) Res.drawable.realistic_hall_desktop else Res.drawable.realistic_hall_desktop_day
    })
    val time = rememberWallpaperTime(scene.animate)
    val lighting = if (scene.pixelMode && !scene.dark) daylight else null
    val cuts = if (compact) intArrayOf(0, 660, 1260, art.width) else intArrayOf(0, 790, 1380, art.width)
    fun DrawScope.drawLandscape(dst: IntArray, height: Int, y: Int = 0, bottom: Int = height) {
        val sourceY = y * art.height / height
        val sourceBottom = (bottom * art.height + height - 1) / height
        for (i in 0..2) {
            drawImage(landscape, IntOffset(cuts[i], sourceY), IntSize(cuts[i + 1] - cuts[i], sourceBottom - sourceY),
                IntOffset(dst[i], y), IntSize(dst[i + 1] - dst[i], bottom - y),
                colorFilter = lighting, filterQuality = FilterQuality.Low)
        }
    }
    fun destination(width: Int, scale: Float): IntArray {
        val left = if (compact) (cuts[1] * scale).roundToInt() else
            ((width - (cuts[2] - cuts[1]) * scale) / 2).roundToInt()
        val right = if (compact) width - ((art.width - cuts[2]) * scale).roundToInt() else width - left
        return intArrayOf(0, left, right, width)
    }
    Box(modifier.drawWithCache {
        val width = size.width.roundToInt()
        val height = size.height.roundToInt()
        // Stretch the empty fjord on wide screens, keeping the hall and pole together.
        val scale = minOf(size.width / art.width, size.height / art.height)
        val dst = destination(width, scale)
        onDrawBehind {
            if (height > 0) drawLandscape(dst, height)
            if (!scene.pixelMode) {
                // The photographic backdrops have an unobstructed roof in both lighting conditions.
                if (scene.flag != null) {
                    val x = if (compact) art.pole.x * scale else size.width / 2
                    val cap = art.pole.y * size.height / art.height - 12f * scale
                    val metal = if (scene.dark) Color(0xFFD9DDD4) else Color(0xFF485664)
                    drawLine(metal, Offset(x, cap), Offset(x, size.height * .51f), maxOf(1f, 3f * scale))
                    drawCircle(Color(0xFFE4B55F), maxOf(1f, 5f * scale), Offset(x, cap))
                }
            } else if (!scene.dark) {
                drawDaySky(art, compact, scale)
            } else if (height > 0) {
                // Cover the baked-in upper mast with sky sampled at the same elevation.
                val poleX = if (compact) art.pole.x * scale else size.width / 2
                val cap = art.pole.y * size.height / art.height - 12f * scale
                val margin = 12f * scale + 1f
                clipRect(poleX - margin, 0f, poleX + margin, cap) {
                    translate(left = 2.5f * margin) { drawLandscape(dst, height) }
                }
                drawCircle(Color(0xFFFFCB55), maxOf(1f, 5f * scale), Offset(poleX, cap))
            }
        }
    }) {
        // Move thin bands of the original reflections, leaving both shorelines fixed.
        Spacer(Modifier.matchParentSize().graphicsLayer().drawWithCache {
            val scale = minOf(size.width / art.width, size.height / art.height)
            val height = size.height.roundToInt()
            val dst = destination(size.width.roundToInt(), scale)
            val surface = if (compact) 738 else if (scene.pixelMode) 640 else 648
            val top = (size.height * surface / art.height).roundToInt()
            val rows = minOf(height - top, (art.height - surface) / 5)
            val bank = if (compact) 1330 else 1850
            val end = dst[2] + (bank - cuts[2]) * (dst[3] - dst[2]) / (art.width - cuts[2])
            val reflection = if (compact) art.pole.x * scale else size.width / 2
            onDrawBehind {
                val t = time.floatValue
                for (row in 0 until rows) {
                    val depth = row.toFloat() / rows
                    val y = top + row * (height - top) / rows
                    val bottom = top + (row + 1) * (height - top) / rows
                    val drift = scale * (6f + 15f * depth) *
                        (sin(24f * depth - t * 1.8f) + 0.45f * sin(43f * depth + t * 2.6f))
                    clipRect(maxOf(0f, drift), y.toFloat(), end + minOf(0f, drift), bottom.toFloat()) {
                        translate(left = drift) { drawLandscape(dst, height, y, bottom) }
                    }
                }
                if (scene.pixelMode) clipRect(0f, top.toFloat(), end.toFloat(), size.height) {
                    drawWaterWaves(top.toFloat(), end.toFloat(), reflection, scale, t, scene.dark)
                }
            }
        })
        val flag = scene.flag ?: return@Box
        val atlas = imageResource(Res.drawable.lunaris_flags)
        Spacer(Modifier.matchParentSize().graphicsLayer().drawWithCache {
            val scale = minOf(size.width / art.width, size.height / art.height)
            val poleX = if (compact) (art.pole.x * scale).roundToInt() else (size.width / 2).roundToInt()
            val poleY = (art.pole.y * size.height / art.height).roundToInt()
            // Keep the fly edge clear of the power button's outer ring.
            val clearance = if (compact) size.width / 2 - 72.dp.toPx() - poleX else size.width * 0.11f
            val available = minOf(art.flagBox.width * scale, clearance.coerceAtLeast(1f))
            val fit = minOf(available / flag.size.width, art.flagBox.height * scale / flag.size.height)
            val width = (flag.size.width * fit).roundToInt().coerceAtLeast(1)
            val height = (flag.size.height * fit).roundToInt().coerceAtLeast(1)
            val strips = minOf(width, flag.size.width, 48)
            val shadows = Array(17) { i ->
                ColorFilter.tint(Color.White.copy(red = 1f - i * 0.018f, green = 1f - i * 0.016f,
                    blue = 1f - i * 0.011f), BlendMode.Modulate)
            }
            onDrawBehind {
                val phase = time.floatValue * 3.6f
                for (i in 0 until strips) {
                    val u = i.toFloat() / strips
                    val wave = 8.5f * u - phase
                    val rise = u * (0.055f + 0.105f * sin(wave) + 0.024f * sin(2f * wave + phase * 0.4f))
                    val shade = (7 + 7 * sin(wave + 1.5f) + 2 * u).roundToInt()
                    val src = i * flag.size.width / strips
                    val x = i * width / strips
                    drawImage(atlas, IntOffset(flag.offset.x + src, flag.offset.y),
                        IntSize((i + 1) * flag.size.width / strips - src, flag.size.height),
                        IntOffset(poleX + x, poleY + (rise * height).roundToInt()),
                        IntSize((i + 1) * width / strips - x, height),
                        colorFilter = shadows[shade], filterQuality = FilterQuality.Low)
                }
            }
        })
    }
}

private fun DrawScope.drawDaySky(art: HallArt, compact: Boolean, scale: Float) {
    val w = size.width
    val h = size.height
    val pole = if (compact) art.pole.x * scale else w / 2
    val roof = h * 0.5f
    // Trace the roof in artwork coordinates so the sky follows the banner's horizontal stretch.
    val roofline = listOf(
        Offset(0f, 0.50f), Offset(62f, 0.532f), Offset(119f, 0.532f),
        Offset(165f, 0.575f), Offset(166f, 0.60f), Offset(198f, 0.60f),
        Offset(249f, 0.64f), Offset(255f, 0.69f), Offset(255f, 0.80f),
    )
    val sky = Path().apply {
        moveTo(0f, h)
        lineTo(0f, 0f)
        lineTo(w, 0f)
        lineTo(w, h)
        for (point in roofline.asReversed()) lineTo(pole + point.x * scale, point.y * h)
        for (point in roofline) lineTo(pole - point.x * scale, point.y * h)
        close()
    }
    clipPath(sky) {
        drawRect(Brush.verticalGradient(
            0f to Color(0xFF75C8F8), 0.42f to Color(0xFFBDEBFF),
            0.56f to Color(0xFFFFF5D9), 0.78f to Color(0x00FFF5D9),
        ))
        val sun = Offset(w * (if (compact) 0.90f else 0.94f), h * 0.23f)
        val radius = minOf(w * 0.047f, h * 0.083f)
        drawCircle(Brush.radialGradient(listOf(Color(0xFFFFF4B8), Color(0x00FFF4B8)), sun, radius * 3.6f),
            radius * 3.6f, sun)
        drawCircle(Color(0xFFFFFCE1), radius, sun)
        fun cloud(x: Float, y: Float, unit: Float) {
            fun bank(left: Int, up: Int, width: Int, height: Int) {
                drawRect(Color(0xBFFFFFFF), Offset(w * x + left * unit, h * y - up * unit),
                    Size(width * unit, height * unit))
            }
            bank(-11, 0, 24, 1)
            bank(-8, 1, 17, 1)
            bank(-5, 2, 9, 1)
            bank(-3, 3, 5, 1)
            bank(15, 0, 4, 1)
        }
        if (compact) cloud(0.06f, 0.32f, h * 0.015f)
        else cloud(0.35f, 0.15f, h * 0.009f)
        cloud(0.78f, 0.37f, h * 0.013f)
        cloud(0.97f, 0.30f, h * 0.008f)
    }
    val cap = art.pole.y * h / art.height - 12f * scale
    drawLine(Color(0xFF41627A), Offset(pole, cap), Offset(pole, roof), maxOf(1f, 3f * scale))
    drawCircle(Color(0xFFDC9030), maxOf(1f, 5f * scale), Offset(pole, cap))
}

private fun DrawScope.drawWaterWaves(top: Float, width: Float, reflection: Float, scale: Float, t: Float, dark: Boolean) {
    val water = size.height - top
    // Stagger the swells and break each crest into steps to match the pixel art.
    for (i in 0 until 18) {
        val depth = (t * (0.13f + i % 3 * 0.018f) + i * 0.237f) % 1f
        val fade = sin(depth * PI.toFloat())
        val center = width * ((i * 0.618034f + 0.1f) % 1f) + (depth - 0.5f) * 112f * scale
        val baseline = top + water * depth
        val amplitude = water * (0.135f + 0.252f * depth) * fade
        val step = width * (0.0042f + 0.007f * depth)
        val stroke = maxOf(1f, water * 0.046f)
        for (j in -7..7) {
            val x = center + j * step
            val profile = sin((j + 8) * PI.toFloat() / 16f)
            val lift = amplitude * profile * (0.78f + 0.22f * sin(j * 0.65f - t * 3f + i))
            val y = (baseline - lift).roundToInt().toFloat()
            val light = when {
                !dark -> Color(0xFFDDFFFF)
                abs(x - reflection) < 190 * scale -> Color(0xFFFFCE68)
                else -> Color(0xFF52DECE)
            }
            val alpha = fade * profile
            drawRect(if (dark) Color(0xFF00181E) else Color(0xFF146185),
                Offset(x, y), Size(step + 0.5f, lift + stroke), alpha * 0.68f)
            drawRect(light, Offset(x, y), Size(step + 0.5f, stroke), alpha * 0.78f)
        }
    }
}
