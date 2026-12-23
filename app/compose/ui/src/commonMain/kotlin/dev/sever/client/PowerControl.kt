package dev.sever.client

import androidx.compose.animation.animateColorAsState

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Dock to actual catalogue artwork, never to the generic hall or a flag on its own.
internal fun dockPower(region: String?): Boolean = region != null && region in atlasLandmarks

internal enum class PowerPhase(val actionLabel: String) {
    Idle("Подключить VPN"), Joining("Отменить подключение VPN"),
    Online("Отключить VPN"), Leaving("Отключение VPN"), Failed("Повторить подключение VPN");

    val working get() = this == Joining || this == Leaving
    val needsBannerMessage get() = working || this == Failed
}

internal fun powerPhase(status: String?) = when (status) {
    "connected" -> PowerPhase.Online
    "connecting" -> PowerPhase.Joining
    "disconnecting" -> PowerPhase.Leaving
    "error" -> PowerPhase.Failed
    else -> PowerPhase.Idle
}

/** One shared instrument, rendered at three scales: scenic dock, main/lite control, quick action.
 * A sweep means busy, never a percentage. A complete ring means connected.
 * No ambient or infinite clock survives a settled state or a reduced-motion preference. */
@Composable
internal fun PowerControl(
    status: String?, caption: String, enabled: Boolean, action: () -> Unit,
    diameter: Dp, modifier: Modifier = Modifier,
) {
    val phase = powerPhase(status)
    val look = LocalChrome.current
    val systemScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val animate = LocalScreenTransitions.current && systemScale > 0f
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val pressTarget = if (enabled && pressed) .93f else 1f
    val press = if (animate) animateFloatAsState(pressTarget, tween(if (pressed) 75 else 155), label="power-press").value else pressTarget
    val progress = if (animate) animateFloatAsState(if (phase == PowerPhase.Online) 1f else 0f,
        tween(if (phase == PowerPhase.Online) 320 else 165, easing=FastOutSlowInEasing), label="power-ring").value
        else if (phase == PowerPhase.Online) 1f else 0f
    val orbit = if (animate && phase.working) {
        key(phase) { rememberInfiniteTransition(label="power-transit").animateFloat(0f, 1f,
            infiniteRepeatable(tween(1100, easing=LinearEasing)), label="power-orbit") }
    } else null
    val targetInk = when (phase) {
        PowerPhase.Online -> if (look.dark) Color(0xFF92F0CB) else Color(0xFF075944)
        PowerPhase.Joining, PowerPhase.Leaving -> if (look.dark) Color(0xFFFFD79A) else Color(0xFF76500B)
        PowerPhase.Failed -> if (look.dark) Color(0xFFFFADAC) else Color(0xFF982E39)
        PowerPhase.Idle -> look.ink
    }
    val base = look.popup.copy(alpha=1f)
    val tint = when (phase) {
        PowerPhase.Online -> if(look.dark) Color(0xFF306653) else Color(0xFFC9EDDC)
        PowerPhase.Joining, PowerPhase.Leaving -> if(look.dark) Color(0xFF463B2B) else Color(0xFFF9EACB)
        PowerPhase.Failed -> if(look.dark) Color(0xFF4A3036) else Color(0xFFF7E1E3)
        PowerPhase.Idle -> base
    }
    val tintMillis = if (phase == PowerPhase.Online) 210 else 0
    val motionFace = if (animate) animateColorAsState(tint, tween(tintMillis), label="power-face").value else tint
    val ink = if (animate) animateColorAsState(targetInk, tween(tintMillis), label="power-ink").value else targetInk
    val face = if (enabled && hovered) lerp(motionFace, ink, .055f) else motionFace
    Box(modifier.size(diameter.coerceAtLeast(48.dp)).clip(CircleShape)
        .semantics { contentDescription = phase.actionLabel; stateDescription = caption }
        .clickable(interactionSource=interactions, indication=null, enabled=enabled,
            role=Role.Button, onClickLabel=phase.actionLabel, onClick=action),
        contentAlignment=Alignment.Center) {
        Canvas(Modifier.size(diameter)) {
            val r = size.minDimension / 2f
            if (r <= 0f) return@Canvas
            val rim = (r - 2.dp.toPx()).coerceAtLeast(r * .85f)
            if (focused && enabled) drawCircle(look.accentInk, r - .8.dp.toPx(),
                style=Stroke(1.6.dp.toPx()))
            scale(press, press, center) {
                drawCircle(face, rim)
                drawCircle(ink.copy(alpha=if (look.dark) .38f else .25f), rim - .5.dp.toPx(), style=Stroke(1.dp.toPx()))
                val radius = rim * .81f
                val top = center - Offset(radius,radius)
                val arcSize = Size(radius * 2f,radius * 2f)
                val width = (r * .068f).coerceIn(1.45.dp.toPx(), 3.25.dp.toPx())
                val stroke = Stroke(width, cap=StrokeCap.Round)
                val a = if (enabled || phase != PowerPhase.Idle) 1f else .44f
                val line = ink.copy(alpha=a)
                drawCircle(ink.copy(alpha=if (phase == PowerPhase.Idle) .20f*a else .15f), radius, style=stroke)
                if (phase.working) {
                    val heading = (orbit?.value ?: .125f) * if (phase == PowerPhase.Leaving) -360f else 360f
                    drawArc(line, -90f+heading, if (phase == PowerPhase.Leaving) -92f else 92f, false, top, arcSize, style=stroke)
                } else if (phase == PowerPhase.Online) {
                    drawArc(line, -90f, 360f*(.22f+.78f*progress), false, top, arcSize, style=stroke)
                }
                drawPowerSymbol(phase, line)
            }
        }
    }
}

internal fun DrawScope.drawPowerSymbol(phase: PowerPhase, color: Color) {
    val r = size.minDimension / 2f
    val radius = r * .34f
    val width = (r * .095f).coerceIn(1.7.dp.toPx(), 5.2.dp.toPx())
    if (phase == PowerPhase.Failed) {
        drawLine(color, center - Offset(0f, radius * .91f), center + Offset(0f, radius * .17f), width, StrokeCap.Round)
        drawCircle(color, width * .55f, center + Offset(0f, radius * .88f))
    } else {
        drawPowerGlyph(radius, width, color)
    }
}

private fun DrawScope.drawPowerGlyph(radius: Float, width: Float, color: Color) {
    val c = center + Offset(0f, radius * .13f)
    drawArc(color,-48f,276f,false,c-Offset(radius,radius),Size(2f*radius,2f*radius),style=Stroke(width,cap=StrokeCap.Round))
    drawLine(color,center-Offset(0f,radius*1.12f),center-Offset(0f,radius*.07f),width,StrokeCap.Round)
}

