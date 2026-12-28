package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val gold = Color(0xFFFFCF72)
private val cord = Color(0xFF483A39)
private val bulbs = listOf(gold, Color(0xFFFF686F), gold, Color(0xFF6FE8DA), gold, Color(0xFFADDFFF))

@Composable
internal fun NewYearLights(modifier: Modifier, shallow: Boolean) {
    // Keep the static lights on their own layer while snow moves behind them.
    Canvas(modifier.graphicsLayer()) {
        val spans = (size.width / 208.dp.toPx()).roundToInt().coerceIn(2, 9)
        val width = size.width / spans
        val sag = if (shallow) 4.dp.toPx() else (width * .084f).coerceIn(11.dp.toPx(), 21.dp.toPx())
        val wire = Path().apply {
            moveTo(0f, 0f)
            repeat(spans) { quadraticTo((it + .5f) * width, 2 * sag, (it + 1) * width, 0f) }
        }
        drawPath(wire, cord, style = Stroke(1.7.dp.toPx()))
        drawPath(wire, gold.copy(alpha = .8f), style = Stroke(.7.dp.toPx()))

        val pairs = (width / 44.dp.toPx()).roundToInt().coerceIn(3, 7)
        val r = if (shallow) 2.dp.toPx() else 3.dp.toPx()
        for (span in 0 until spans) {
            for (index in 0..pairs * 2) {
                val t = (index + .5f) / (pairs * 2 + 1)
                val point = Offset(width * (span + t), 4 * sag * t * (1f - t))
                val middle = index == pairs
                if (middle && !shallow) {
                    translate(point.x, point.y) {
                        if (span % 2 == 0) bauble(r * 2.85f) else star(r * 3.4f)
                    }
                } else {
                    val tint = bulbs[(index + span * 2) % bulbs.size]
                    val center = point + Offset(0f, 1.65f * r)
                    drawLine(cord, point, center, r * .8f)
                    drawCircle(Brush.radialGradient(listOf(tint, tint.copy(alpha = .23f), tint.copy(alpha = 0f)),
                        center, r * 5.2f), r * 5.2f, center)
                    drawCircle(tint, r * 1.17f, center)
                    drawCircle(Color(0xFFFFF8D8), r * .73f, center)
                }
            }
        }
    }
}

private fun DrawScope.bauble(r: Float) {
    drawLine(gold, Offset.Zero, Offset(0f, r), density)
    drawRect(gold, Offset(-.28f * r, .8f * r), Size(.56f * r, .5f * r))
    val center = Offset(0f, 2.14f * r)
    val shine = center - Offset(.34f * r, .44f * r)
    drawCircle(Brush.radialGradient(listOf(Color(0xFFFFA18D), Color(0xFFE3294C), Color(0xFF760F35)),
        shine, 1.45f * r), r, center)
    drawCircle(Color(0xFFFFE7A8), r, center, style = Stroke(.75f * density))
    drawArc(gold, 14f, 152f, false, center - Offset(r, .4f * r),
        Size(2 * r, .95f * r), style = Stroke(1.4f * density))
    drawCircle(Color.White, r * .16f, shine)
}

private fun DrawScope.star(r: Float) {
    val y = 1.72f * r
    drawLine(gold, Offset.Zero, Offset(0f, y), density)
    val center = Offset(0f, y)
    drawCircle(Brush.radialGradient(listOf(gold, gold.copy(alpha = .32f), gold.copy(alpha = 0f)),
        center, 2.3f * r), 2.3f * r, center)
    val shape = Path().apply {
        repeat(10) { i ->
            val angle = i * PI / 5
            val radius = if (i % 2 == 0) r else .48f * r
            if (i == 0) moveTo(0f, y - r) else lineTo(sin(angle).toFloat() * radius, y - cos(angle).toFloat() * radius)
        }
        close()
    }
    drawPath(shape, gold)
    drawPath(shape, Color(0xFFFFF8D8), style = Stroke(density))
}
