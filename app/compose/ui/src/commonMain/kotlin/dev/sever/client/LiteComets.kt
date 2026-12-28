package dev.sever.client

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.random.Random

@Composable
internal fun LiteComets() {
    val flight = remember { Animatable(0f) }
    var pass by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            flight.snapTo(0f)
            flight.animateTo(1f, tween(Random.nextInt(1650, 2250), easing = LinearEasing))
            delay(Random.nextLong(1100, 3200))
            pass++
        }
    }

    // Keep the moving sky independent of the landscape and its blurred glass backdrop.
    Box(Modifier.fillMaxWidth().fillMaxHeight(.38f).graphicsLayer().drawWithCache {
        val unit = (size.width / 720f).coerceIn(.8.dp.toPx(), 1.4.dp.toPx())
        val length = minOf(size.width * .19f, 145f * unit)
        // On phones the header occupies nearly the entire width of the sky.
        val narrow = size.width < 600.dp.toPx() && size.height >= 160.dp.toPx()
        val startY = if (narrow) 76.dp.toPx() else size.height * .06f
        val drop = when {
            narrow -> .25f
            size.width > size.height * 2.2f -> .83f
            else -> .51f
        }
        val tail = Path().apply {
            moveTo(-length, 0f)
            lineTo(0f, -1.3f * unit)
            lineTo(0f, 1.3f * unit)
            close()
        }
        val ice = Brush.horizontalGradient(listOf(Color.Transparent, Color(0x885B9FFF), Color.White),
            startX = -length, endX = 0f)
        val halo = Brush.radialGradient(listOf(Color.White, Color(0x9997CDFF), Color(0x007A76FF)),
            center = Offset.Zero, radius = 12f * unit)

        fun DrawScope.comet(t: Float, right: Boolean, start: Float, drop: Float, scale: Float) {
            if (t <= 0f || t >= 1f) return
            val alpha = minOf(t / .23f, (1f - t) / .32f, 1f)
            val dx = size.width * if (right) .44f else -.44f
            val dy = size.height * drop
            val x = size.width * (if (right) 1f - start else start) + dx * t
            val y = startY + dy * t
            withTransform({
                translate(x, y)
                rotate(atan2(dy, dx) * (180f / PI.toFloat()), Offset.Zero)
                scale(scale, scale, Offset.Zero)
            }) {
                // A diffuse blue wake underneath the tapered white core.
                scale(length / (24f * unit), .5f, Offset.Zero) {
                    withTransform({ translate(-12f * unit, 0f) }) {
                        drawCircle(halo, 12f * unit, Offset.Zero, alpha = .23f * alpha)
                    }
                }
                drawPath(tail, ice, alpha)
                repeat(12) { i ->
                    val age = (t * 3f + i / 12f) % 1f
                    val drift = sin(i * 19.7f) * (1f + age * 6f) * unit
                    drawCircle(Color(0xFFD8E9FF), unit * (1f - .5f * age),
                        Offset(-age * length, drift), alpha * (1f - age) * .8f)
                }
                drawCircle(halo, 12f * unit, Offset.Zero, alpha)
                drawCircle(Color.White, 2f * unit, Offset.Zero, alpha)
            }
        }

        onDrawBehind {
            if (size.minDimension <= 0f) return@onDrawBehind
            val t = flight.value
            val right = pass % 2 == 1
            clipRect(top = if (narrow) 64.dp.toPx() else 0f) {
                comet(t, right, .46f - .045f * (pass % 3), drop, 1f)
                if (pass % 3 == 0) comet((t - .2f) / .76f, !right, .39f, drop * .67f, .65f)
            }
        }
    })
}
