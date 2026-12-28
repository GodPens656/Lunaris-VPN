package dev.sever.client

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal enum class NewYearMode(val id: String, val title: String) {
    Auto("auto", "Авто · 1 декабря – 14 января"),
    Always("always", "Всегда"),
    Off("off", "Выключено"),
}

internal expect fun isNewYearSeason(epochMillis: Long): Boolean

internal data class NewYear(val enabled: Boolean, val animated: Boolean)
internal val LocalNewYear = compositionLocalOf { NewYear(false, false) }

@Composable
internal fun rememberNewYear(mode: NewYearMode, now: () -> Long, visible: Boolean, motion: Boolean): NewYear {
    val enabled = when (mode) {
        NewYearMode.Always -> true
        NewYearMode.Off -> false
        NewYearMode.Auto -> {
            val clock by rememberUpdatedState(now)
            // Recheck long-running sessions across midnight and on return from the tray.
            val initial = remember { isNewYearSeason(clock()) }
            val season by produceState(initial, visible) {
                while (visible) {
                    value = isNewYearSeason(clock())
                    delay(60_000)
                }
            }
            season
        }
    }
    return NewYear(enabled, enabled && visible && motion)
}

@Composable
internal fun NewYearDecor(modifier: Modifier, garland: Boolean = true, shallow: Boolean = false) {
    val decor = LocalNewYear.current
    if (!decor.enabled) return
    Box(modifier) {
        Snowfall(Modifier.matchParentSize().clipToBounds(), decor.animated)
        if (garland) NewYearLights(Modifier.fillMaxWidth().height(if (shallow) 18.dp else 64.dp), shallow)
    }
}

private data class Flake(val x: Float, val y: Float, val depth: Float, val drift: Float)

@Composable
private fun Snowfall(modifier: Modifier, animated: Boolean) {
    val time = rememberWallpaperTime(animated)
    Spacer(modifier.graphicsLayer().drawWithCache {
        val w = size.width
        val h = size.height
        val count = (w * h / (density * density * 1650f)).roundToInt().coerceIn(24, 320)
        val random = Random(31)
        val snow = List(count) {
            Flake(random.nextFloat(), random.nextFloat(), random.nextFloat(), random.nextFloat())
        }
        val pad = 5.dp.toPx()
        onDrawBehind {
            val seconds = time.floatValue
            for (flake in snow) {
                val depth = flake.depth
                val x = flake.x * w + sin(seconds * (.36f + depth * .23f) + flake.drift * 6.28f) * 11f * density
                val y = (flake.y * (h + 2 * pad) + seconds * density * (9f + 23f * depth)) % (h + 2 * pad) - pad
                val radius = (.55f + depth * depth * 1.6f) * density
                val alpha = (.38f + .56f * depth) * (1f - .55f * (y / h).coerceIn(0f, 1f))
                val center = Offset(x, y)
                if (depth > .8f) drawCircle(Color.White, radius * 1.65f, center, alpha * .14f)
                drawCircle(Color.White, radius, center, alpha)
            }
        }
    })
}

// A small felt hat on the existing moon. Its bounds never change the icon's hit target.
@Composable
internal fun FestiveIcon(content: @Composable () -> Unit) {
    if (!LocalNewYear.current.enabled) {
        content()
        return
    }
    Box {
        content()
        Spacer(Modifier.matchParentSize().drawWithCache {
            val s = size.minDimension / 40f
            val felt = Path().apply {
                moveTo(-2 * s, 5 * s)
                cubicTo(1 * s, -13 * s, 11 * s, -16 * s, 21 * s, 6 * s)
                quadraticTo(10 * s, -1 * s, 5 * s, -2 * s)
                close()
            }
            val brim = Path().apply {
                moveTo(4 * s, -2 * s)
                quadraticTo(13 * s, -2 * s, 21 * s, 6 * s)
            }
            val trim = Stroke(5.5f * s, cap = StrokeCap.Round)
            onDrawBehind {
                drawPath(felt, Color(0xFFE73649))
                drawPath(brim, Color(0xFFFEFAF0), style = trim)
                drawCircle(Color(0xFFFEFAF0), 3.8f * s, Offset(-2 * s, 5 * s))
            }
        })
    }
}
