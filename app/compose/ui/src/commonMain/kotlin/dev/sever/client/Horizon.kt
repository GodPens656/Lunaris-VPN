package dev.sever.client

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.random.Random

// Keep the valley under the power button and leave the desktop text on clear sky.
internal fun Modifier.horizon(look: Chrome, compact: Boolean): Modifier = drawWithCache {
    val width = size.width
    val height = size.height
    val center = if (compact) width / 2 else width * 0.77f
    val tint = lerp(look.accent, Color(0xFF40B5C9), 0.23f)
    val sky = lerp(look.popup.copy(alpha = 1f), tint, if (look.dark) 0.12f else 0.08f)
    val glow = Brush.radialGradient(
        listOf(tint.copy(alpha = 0.44f), tint.copy(alpha = 0f)),
        center = Offset(center, height * 0.55f), radius = height.coerceAtLeast(1f)
    )
    val random = Random(23)
    val stars = List(36) {
        Offset(random.nextFloat() * width, random.nextFloat() * height * 0.7f)
    }
    val darkPine = lerp(Color(0xFF051725), tint, if (look.dark) 0.06f else 0.27f)
    val layers = List(4) { index ->
        val path = Path()
        val stride = (3 + index).dp.toPx()
        val count = (width / stride).toInt().coerceAtLeast(1)
        val base = height * (0.63f + index * 0.10f)
        val spread = if (compact) width else width * 0.68f
        val peaks = List(10) { random.nextFloat() }
        path.moveTo(0f, height)
        for (i in 0..count) {
            val x = width * i / count
            val distance = (kotlin.math.abs(x - center) / spread.coerceAtLeast(1f)).coerceAtMost(0.5f)
            val position = 8f * i / count
            val peak = position.toInt()
            val slope = peaks[peak] + (peaks[peak + 1] - peaks[peak]) * (position - peak)
            val y = base - height * distance * (0.21f + 0.63f * slope) + random.nextFloat() * 3.dp.toPx()
            path.lineTo(x, y)
            if (index >= 2) {
                val tree = (0.10f + distance) * (5 + random.nextFloat() * 24) * stride / 4
                // Small tapered firs on the two nearest ridges.
                for (branch in 1..3) {
                    val half = tree * 0.075f * branch
                    val top = y - tree + (branch - 1) * tree * 0.25f
                    path.lineTo(x - half, top + tree * 0.53f)
                    path.lineTo(x, top)
                    path.lineTo(x + half, top + tree * 0.53f)
                }
                path.lineTo(x, y)
            }
        }
        path.lineTo(width, height)
        path.close()
        path to lerp(lerp(sky, tint, 0.44f), darkPine, index / 3f)
    }
    val fade = Brush.horizontalGradient(
        0f to sky, 0.26f to sky, 0.42f to sky.copy(alpha = 0.88f),
        0.60f to sky.copy(alpha = 0.16f), 0.70f to sky.copy(alpha = 0f)
    )
    onDrawBehind {
        drawRect(sky)
        drawRect(glow)
        stars.forEachIndexed { index, point ->
            drawCircle(Color.White.copy(alpha = if (index % 4 == 0) 0.83f else 0.46f),
                if (index % 4 == 0) 1.35.dp.toPx() else 0.7.dp.toPx(), point)
        }
        layers.forEach { (path, color) -> drawPath(path, color) }
        if (!compact) drawRect(fade)
    }
}
