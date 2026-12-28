package dev.sever.client

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.sever.client.resources.Res
import dev.sever.client.resources.lite_lake
import dev.sever.client.resources.lite_lake_wide
import org.jetbrains.compose.resources.imageResource
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun moonMotionEnabled(): Boolean {
    val motion = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    return LocalScreenTransitions.current && motion > 0f
}

@Composable
internal fun moonLight(phase: PowerPhase, animate: Boolean): Float {
    val target = if (phase == PowerPhase.Online) 1f else 0f
    return if (animate) animateFloatAsState(target, tween(450), label = "moon-light").value else target
}

@Composable
internal fun LiteLandscape(wide: Boolean, lake: Boolean, light: Float, animateWater: Boolean, modifier: Modifier) {
    Box(modifier) {
        if (lake) {
            val filter = remember(light) {
                val matrix = ColorMatrix().apply { setToSaturation(.38f + .62f * light) }
                ColorFilter.colorMatrix(matrix)
            }
            val bitmap = imageResource(if (wide) Res.drawable.lite_lake_wide else Res.drawable.lite_lake)
            Image(bitmap,
                contentDescription = null, modifier = Modifier.fillMaxSize().background(Color(0xFF090B29)),
                contentScale = ContentScale.Crop, colorFilter = filter)
            if (animateWater) LiteLakeWater(bitmap, wide, filter)
        }
        val shade = Color(0xFF07091F)
        val dim = if (lake) .27f * (1f - light) else if (LocalChrome.current.dark) .25f else .62f
        Box(Modifier.fillMaxSize().background(shade.copy(alpha = dim)).background(Brush.verticalGradient(
            0f to shade.copy(alpha = .46f), .32f to Color.Transparent,
            .70f to Color.Transparent, 1f to shade.copy(alpha = .62f))))
    }
}

@Composable
internal fun LiteMoon(
    phase: PowerPhase, caption: String, diameter: Dp, light: Float,
    animate: Boolean, enabled: Boolean, action: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, if (animate) tween(120) else snap())
    // Only the pending state has a running animation. Read the angle in the draw phase.
    val orbit = if (animate && phase.working) {
        rememberInfiniteTransition(label = "lite-orbit").animateFloat(0f, 360f,
            infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "lite-angle")
    } else null
    val white = Color.White
    val ink = lerp(if (phase == PowerPhase.Failed) Color(0xFFFFB8C0) else white, Color(0xFF5943BC), light)
    val face = Brush.radialGradient(listOf(
        lerp(Color(0xF0575685), white, light),
        lerp(Color(0xF037365F), Color(0xFFF3EDFF), light),
        lerp(Color(0xF0171939), Color(0xFFCFBEFF), light),
    ))
    // Leave room around the hit target for the two orbits and the halo.
    Box(Modifier.size(diameter).semantics {
        contentDescription = phase.actionLabel
        stateDescription = caption
    }.clickable(interactions, indication = null, enabled = enabled, role = Role.Button, onClick = action)) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            val radius = r * 1.18f
            val outer = r * 1.42f
            scale(scale) {
                if (light > 0f) {
                    drawCircle(Brush.radialGradient(listOf(Color(0xFFDECFFF).copy(alpha = .75f * light),
                        Color.Transparent), radius = r * 2.15f), radius = r * 2.15f)
                }
                drawCircle(white.copy(alpha = .34f), outer, style = Stroke(1.dp.toPx()))
                drawCircle(white.copy(alpha = .09f), radius)
                drawCircle(white.copy(alpha = .60f), radius, style = Stroke(1.dp.toPx()))
                if (phase.working) {
                    val sign = if (phase == PowerPhase.Leaving) -1 else 1
                    drawArc(white, (orbit?.value ?: 30f) * sign, 96f * sign, false,
                        center - Offset(radius, radius), Size(radius * 2, radius * 2),
                        style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
                }
                if (light > 0f) {
                    val angle = -.82f
                    val point = Offset(cos(angle), sin(angle)) * outer
                    val glow = white.copy(alpha = light)
                    drawCircle(Brush.radialGradient(listOf(glow, Color.Transparent),
                        center + point, r * .19f), r * .19f, center + point)
                    drawCircle(glow, r * .046f, center + point)
                    drawCircle(glow, r * .029f, center - point)
                }
                drawCircle(face, r)
                drawCircle(white.copy(alpha = .8f), r, style = Stroke(if (focused) 3.dp.toPx() else 1.dp.toPx()))
                if (focused) drawCircle(Color(0xFF8A76FF), r * .92f, style = Stroke(2.dp.toPx()))
                drawPowerSymbol(phase, ink.copy(alpha = if (enabled || phase.working) 1f else .55f))
            }
        }
    }
}
