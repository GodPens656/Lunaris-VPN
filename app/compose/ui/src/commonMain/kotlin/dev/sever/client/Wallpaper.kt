package dev.sever.client

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal enum class WallpaperMode(val id: String, val title: String) {
    Off("none", "Без обоев"),
    Moon("moon", "Лунный пейзаж"),
    Aurora("aurora", "Северное сияние"),
    Bubbles("bubbles", "Пузыри"),
    Stars("stars", "Звёзды"),
    Waves("waves", "Волны"),
    Gradient("gradient", "Переливы"),
}

@Composable
internal fun rememberWallpaperTime(animated: Boolean): FloatState {
    val time = remember { mutableFloatStateOf(3f) }
    LaunchedEffect(animated) {
        if (!animated) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (true) {
            val frame = withFrameNanos { it }
            val elapsed = frame - lastFrame
            // These ambient effects only need roughly 30 frames per second.
            if (elapsed >= 30_000_000L) {
                time.floatValue += elapsed.coerceAtMost(100_000_000L) / 1_000_000_000f
                lastFrame = frame
            }
        }
    }
    return time
}

@Composable
internal fun Wallpaper(
    mode: WallpaperMode, strength: Float, time: FloatState, animateMoon: Boolean = false,
    flagLayer: @Composable () -> Unit = {},
) {
    val look = LocalChrome.current
    if (mode == WallpaperMode.Moon) {
        // The same portrait/wide artwork and shoreline animation as Lite, not its power button.
        val moving = animateMoon && moonMotionEnabled()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            LiteLandscape(wide = maxWidth >= maxHeight * .82f, lake = true, light = 1f,
                animateWater = moving && LocalLandmarkMotion.current, modifier = Modifier.matchParentSize())
            if (moving) LiteComets()
            flagLayer()
            // The header, section headings and system bars sit directly on the wallpaper.
            // Keep the selected light/dark palette legible without recolouring the cards.
            val visibility = if (look.dark) .72f else .34f
            Box(Modifier.matchParentSize().background(look.base.copy(alpha = 1f - visibility * strength.coerceIn(0f, 1f))))
        }
        return
    }
    flagLayer()
    if (mode == WallpaperMode.Off) return
    val palette = remember(look.accent, look.dark) {
        val main = lerp(look.accent, if (look.dark) Color(0xFFA8B0FF) else Color(0xFFCCD6FF), 0.3f)
        listOf(main, lerp(main, Color(0xFF57BCCD), 0.48f), lerp(main, Color(0xFFBA79E7), 0.46f))
    }
    Box(Modifier.fillMaxSize().drawWithCache {
        val area = size.width / density * (size.height / density)
        val count = when (mode) {
            WallpaperMode.Bubbles -> (area / 20_000).roundToInt().coerceIn(12, 72)
            WallpaperMode.Stars -> (area / 3_900).roundToInt().coerceIn(35, 360)
            else -> 0
        }
        val random = Random(53)
        val particles = List(count) {
            Particle(random.nextFloat(), random.nextFloat(), random.nextFloat(), random.nextFloat())
        }
        val wave = Path()
        onDrawBehind {
            if (size.minDimension <= 0f) return@onDrawBehind
            val t = time.floatValue
            when (mode) {
                WallpaperMode.Aurora -> drawAurora(palette, strength, t)
                WallpaperMode.Bubbles -> drawBubbles(particles, palette, strength, t)
                WallpaperMode.Stars -> drawStars(particles, palette, look.dark, strength, t)
                WallpaperMode.Waves -> drawWaves(wave, palette, strength, t)
                WallpaperMode.Gradient -> drawShiftedGradient(palette, strength, t)
                WallpaperMode.Moon, WallpaperMode.Off -> Unit
            }
        }
    })
}

private data class Particle(val x: Float, val y: Float, val scale: Float, val phase: Float)

private fun DrawScope.drawAurora(colors: List<Color>, strength: Float, t: Float) {
    colors.forEachIndexed { index, color ->
        val phase = t * (0.13f + index * 0.04f) + index * 2.2f
        val x = size.width * (0.18f + index * 0.32f + sin(phase) * 0.18f)
        val y = size.height * (0.24f + index * 0.25f + cos(phase * 0.8f) * 0.18f)
        val center = Offset(x, y)
        val radius = size.maxDimension * (0.62f + cos(phase) * 0.10f)
        val tinted = color.copy(alpha = strength * 0.61f)
        val glow = Brush.radialGradient(0f to tinted, 0.45f to tinted.copy(alpha = tinted.alpha * 0.52f),
            1f to tinted.copy(alpha = 0f), center = center, radius = radius)
        drawCircle(glow, radius, center)
    }
}

private fun DrawScope.drawBubbles(particles: List<Particle>, colors: List<Color>, strength: Float, t: Float) {
    particles.forEachIndexed { index, p ->
        val radius = (8f + p.scale * 36f).dp.toPx()
        val travel = size.height + 2f * radius
        val drift = sin(t * 0.65f + p.phase * 6.28f) * 11.dp.toPx()
        val rise = t * (7f + p.phase * 18f).dp.toPx()
        val center = Offset(p.x * size.width + drift, size.height + radius - (p.y * travel + rise) % travel)
        val color = colors[index % colors.size]
        val shine = center - Offset(radius * 0.24f, radius * 0.29f)
        val fill = Brush.radialGradient(
            0f to Color.White.copy(alpha = strength * 0.39f),
            0.43f to color.copy(alpha = strength * 0.10f),
            1f to color.copy(alpha = strength * 0.40f),
            center = shine, radius = radius * 1.32f,
        )
        drawCircle(fill, radius, center)
        drawCircle(color.copy(alpha = strength * 0.32f), radius, center, style = Stroke(1.dp.toPx()))
    }
}

private fun DrawScope.drawStars(particles: List<Particle>, colors: List<Color>, dark: Boolean, strength: Float, t: Float) {
    particles.forEach { p ->
        val twinkle = 0.42f + 0.58f * (0.5f + 0.5f * sin(t * (1f + p.scale * 2f) + p.phase * 6.28f))
        val y = (p.y * size.height + t * (2f + p.phase * 7f).dp.toPx()) % size.height
        val radius = (0.6f + p.scale * 1.45f).dp.toPx()
        val center = Offset(p.x * size.width, y)
        val color = if (p.scale > 0.73f) colors[1] else if (dark) Color.White else colors[0]
        val alpha = strength * twinkle
        if (p.scale > 0.88f) drawCircle(color.copy(alpha = alpha * 0.16f), radius * 2.35f, center)
        drawCircle(color.copy(alpha = alpha), radius, center)
    }
}

private fun DrawScope.drawWaves(path: Path, colors: List<Color>, strength: Float, t: Float) {
    val stepCount = (size.width / 12.dp.toPx()).roundToInt().coerceIn(24, 160)
    repeat(4) { layer ->
        val floor = size.height * (0.64f + layer * 0.10f)
        val amplitude = size.height * (0.030f + layer * 0.012f)
        path.reset()
        path.moveTo(0f, size.height)
        for (point in 0..stepCount) {
            val x = point.toFloat() / stepCount
            val phase = x * (5.4f - layer * 0.42f)
            val swell = sin(phase + t * (0.56f + layer * 0.14f) + layer)
            val ripple = sin(phase * 2.3f - t * 0.65f) * 0.32f
            path.lineTo(x * size.width, floor + (swell + ripple) * amplitude)
        }
        path.lineTo(size.width, size.height)
        path.close()
        drawPath(path, colors[layer % colors.size].copy(alpha = strength * (0.46f - layer * 0.065f)))
    }
}

private fun DrawScope.drawShiftedGradient(colors: List<Color>, strength: Float, t: Float) {
    val shift = 0.5f + sin(t * 0.16f) * 0.5f
    val brush = Brush.linearGradient(
        0f to lerp(colors[0], colors[1], shift).copy(alpha = strength * 0.51f),
        (0.46f + 0.16f * cos(t * 0.2f)) to colors[2].copy(alpha = strength * 0.30f),
        1f to lerp(colors[1], colors[0], shift).copy(alpha = strength * 0.55f),
        start = Offset(size.width * shift, 0f),
        end = Offset(size.width * (1f - shift), size.height),
    )
    drawRect(brush)
}
