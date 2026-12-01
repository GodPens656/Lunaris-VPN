package dev.sever.client

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.sever.client.resources.Res
import dev.sever.client.resources.lunaris_flags
import org.jetbrains.compose.resources.imageResource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

internal data class Chrome(
    val theme: String,
    val dark: Boolean,
    val accent: Color,
) {
    val glass = theme == "glass"
    val radius = if (theme == "simple") 12.dp else if (glass) 26.dp else 22.dp
    val ink = when {
        glass && dark -> Color(0xFFF0EFFF)
        glass -> Color(0xFF23243C)
        dark -> Color(0xFFF0F5F1)
        else -> Color(0xFF19312C)
    }
    val muted = when {
        glass && dark -> Color(0xFFB2B3CE)
        glass -> Color(0xFF5C5E76)
        dark -> Color(0xFFAABBB0)
        else -> Color(0xFF596D66)
    }
    val base = when {
        theme == "amoled" -> Color.Black
        glass && dark -> Color(0xFF111422)
        glass -> Color(0xFFEDEFF9)
        dark -> Color(0xFF101D19)
        else -> Color(0xFFEEF4F1)
    }
    val panel = when {
        glass && dark -> Color(0x99212437)
        glass -> Color(0x8FF6F7FF)
        theme == "amoled" -> Color(0xFF090D0B)
        theme == "simple" -> base
        dark -> Color(0xFF172622)
        else -> Color.White
    }
    val field = when {
        glass && dark -> Color(0x33A7ABED)
        glass -> Color(0xAEFFFFFF)
        dark -> Color(0xFF24352E)
        else -> Color(0xFFE6EFEB)
    }
    val line = if (glass) {
        if (dark) Color(0x36BFC0ED) else Color(0x28525D86)
    } else if (dark) Color(0xFF2D4037) else Color(0xFFD9E5DF)
    val popup = if (glass) {
        if (dark) Color(0xF2222539) else Color(0xF5F5F6FF)
    } else panel
    val shine = if (dark) Color(0x42868AC9) else Color(0xCBFFFFFF)
    val lens = if (dark) Color(0x80524591) else Color(0xBFD9D3FF)
    val accentInk = if (dark) accent else lerp(accent, ink, 0.22f)
    val primary = if (glass && dark) lerp(accent, Color(0xFF392A65), 0.48f) else accent
    val onPrimary = if (theme != "glass" && dark) Color(0xFF08251B) else Color.White

    fun scheme(): ColorScheme {
        val scheme = if (dark) darkColorScheme() else lightColorScheme()
        return scheme.copy(
            primary = accentInk, onPrimary = onPrimary, primaryContainer = accent.copy(alpha = 0.17f),
            onPrimaryContainer = accentInk, background = base, onBackground = ink,
            surface = if (dark && glass) Color(0xFF22263C) else if (glass) Color(0xFFF8F8FF) else panel,
            onSurface = ink, surfaceVariant = if (dark && glass) Color(0xFF2C304C) else lerp(base, ink, 0.06f),
            onSurfaceVariant = muted, outline = line, outlineVariant = line,
        )
    }
}

internal val LocalChrome = staticCompositionLocalOf { Chrome("glass", false, Color(0xFF5941B2)) }

@Composable
private fun Modifier.chromeFeedback(interactions: MutableInteractionSource): Modifier {
    val pressed by interactions.collectIsPressedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (pressed) 0.975f else 1f, spring(dampingRatio = 0.72f, stiffness = 520f))
    val highlight by animateFloatAsState(
        when {
            pressed -> 0.14f
            focused -> 0.11f
            hovered -> 0.065f
            else -> 0f
        }, tween(145)
    )
    val tint = LocalChrome.current.ink
    return graphicsLayer { scaleX = scale; scaleY = scale }.drawWithContent {
        drawContent()
        if (highlight > 0f) drawRect(tint, alpha = highlight)
    }
}

@Composable
internal fun Modifier.chromeClick(enabled: Boolean = true, role: Role? = null, onClick: () -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return chromeFeedback(interactions).clickable(interactions, ripple(), enabled, role = role, onClick = onClick)
}

@Composable
internal fun Modifier.chromeSelect(selected: Boolean, enabled: Boolean = true, role: Role, onClick: () -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return chromeFeedback(interactions).selectable(selected, interactions, ripple(), enabled, role, onClick)
}

@Composable
internal fun Modifier.chromeToggle(checked: Boolean, onChange: (Boolean) -> Unit): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return chromeFeedback(interactions).toggleable(checked, interactions, ripple(), role = Role.Checkbox, onValueChange = onChange)
}

internal enum class Glyph(vararg val paths: String) {
    Shield("M12 3 4.5 6v5c0 5 7.5 10 7.5 10s7.5-5 7.5-10V6Z", "m9 12 2 2 4-4"),
    Power("M12 3v8 M7 6a8 8 0 1 0 10 0"),
    Servers("M6 3h12a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z",
        "M6 14h12a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2Z",
        "M8 6.5h.01 M8 17.5h.01 M12 6.5h4 M12 17.5h4"),
    Link("m10 13 4-4m-7 6-1 1a4 4 0 0 0 6 6l4-4a4 4 0 0 0 0-6 M17 9l1-1a4 4 0 0 0-6-6L8 6a4 4 0 0 0 0 6"),
    Settings("M4 6h5m4 0h7 M4 12h9m4 0h3 M4 18h3m4 0h9",
        "M9 6a2 2 0 1 0 4 0 2 2 0 1 0-4 0 M13 12a2 2 0 1 0 4 0 2 2 0 1 0-4 0 M7 18a2 2 0 1 0 4 0 2 2 0 1 0-4 0"),
    Routing("M12 8v5 M5 16v-3h14v3 M12 2a3 3 0 1 0 0 6 3 3 0 1 0 0-6 M2 16h6v5H2z M16 16h6v5h-6z"),
    Log("M7 3h10a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z", "M9 8h6 M9 12h6 M9 16h4"),
    Moon("M20.8 13A9 9 0 0 1 11 3.2 9 9 0 1 0 20.8 13Z"),
    Tray("M12 3v11m-4-4 4 4 4-4 M4 15v5h16v-5"),
    Plus("M12 5v14 M5 12h14"),
    Minus("M5 12h14"),
    Refresh("M20 7v5h-5 M4 17v-5h5 M6 7a7 7 0 0 1 12-1l2 3 M4 15l2 3a7 7 0 0 0 12-1"),
    Arrow("m9 5 7 7-7 7"),
    Down("M12 4v16m-6-6 6 6 6-6"),
    Up("M12 20V4m-6 6 6-6 6 6"),
    Clock("M12 3a9 9 0 1 0 0 18 9 9 0 1 0 0-18Z", "M12 7v5l3 2"),
    Speed("M4 19a9 9 0 1 1 16 0 M12 13l4-5 M5 13h1 M18 13h1 M12 4v1",
        "M12 12a2 2 0 1 0 0 4 2 2 0 1 0 0-4Z"),
    Trash("M4 6h16 M9 6V3h6v3 M6 6l1 15h10l1-15 M10 10v7 M14 10v7"),
    Chevron("m6 9 6 6 6-6");
}

@Composable
internal fun LineIcon(glyph: Glyph, size: Dp = 20.dp, color: Color = LocalContentColor.current) {
    val paths = remember(glyph) { glyph.paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(Modifier.size(size)) {
        val factor = this.size.minDimension / 24f
        scale(factor, factor, Offset.Zero) {
            paths.forEach { drawPath(it, color, style = Stroke(1.55f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
        }
    }
}

@Composable
internal fun ChromeSurface(
    modifier: Modifier = Modifier,
    radius: Dp = LocalChrome.current.radius,
    color: Color = LocalChrome.current.panel,
    brush: Brush? = null,
    border: Color = LocalChrome.current.line,
    content: @Composable BoxScope.() -> Unit,
) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(radius)
    val frosted = look.glass && color == look.panel
    val backdrop = if (frosted) LocalGlassBackdrop.current else null
    val tint = if (frosted && backdrop == null) lerp(color, look.base, 0.39f) else color
    val finish = brush ?: if (look.glass) null else remember(look) {
        Brush.linearGradient(listOf(look.shine.copy(alpha = if (look.dark) 0.09f else 0.19f),
            Color.Transparent, look.accent.copy(alpha = 0.04f)))
    }
    val clipped = modifier.clip(shape)
    val surface = if (backdrop == null) clipped else clipped.frostedBackdrop(backdrop)
    Box(surface.background(tint).border(1.dp, border, shape)) {
        if (finish != null || look.glass) {
            var overlay = Modifier.matchParentSize()
            if (finish != null) overlay = overlay.background(finish)
            if (look.glass) overlay = overlay.glassHighlights(radius, look)
            Box(overlay)
        }
        content()
    }
}

@Composable
internal fun FlagBackdrop(flag: IntOffset?, modifier: Modifier = Modifier) {
    Crossfade(flag, modifier, animationSpec = tween(260)) { source ->
        if (source != null) {
            val atlas = imageResource(Res.drawable.lunaris_flags)
            Canvas(Modifier.fillMaxSize()) {
                val bounds = IntSize(size.width.roundToInt(), size.height.roundToInt())
                if (bounds.width > 0 && bounds.height > 0) {
                    drawImage(atlas, srcOffset = source + IntOffset(2, 1), srcSize = IntSize(32, 24),
                        dstSize = bounds,
                        alpha = 0.35f, filterQuality = FilterQuality.High)
                }
            }
        }
    }
}

@Composable
internal fun ChromeDialog(
    title: String,
    glyph: Glyph,
    dismiss: () -> Unit,
    confirm: String,
    onConfirm: () -> Unit,
    cancel: String? = null,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val look = LocalChrome.current
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val entrance = remember { Animatable(0f) }
        LaunchedEffect(Unit) { entrance.animateTo(1f, tween(210, easing = FastOutSlowInEasing)) }
        Box(Modifier.padding(20.dp).widthIn(max = 450.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            ChromeSurface(
                Modifier.fillMaxWidth().graphicsLayer {
                    alpha = entrance.value
                    scaleX = 0.96f + entrance.value * 0.04f
                    scaleY = scaleX
                },
                color = look.popup,
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        ChromeSurface(Modifier.size(40.dp), radius = 13.dp, color = look.field) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                LineIcon(glyph, 20.dp, look.accentInk)
                            }
                        }
                        Text(title, Modifier.semantics { heading() }, color = look.ink,
                            fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        if (cancel != null) ChromeButton(cancel, dismiss)
                        ChromeButton(confirm, onConfirm, primary = true, enabled = enabled)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChromeButton(
    text: String,
    action: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val look = LocalChrome.current
    val color = if (primary) look.onPrimary else look.ink
    ChromeSurface(
        modifier, radius = if (look.glass) 14.dp else 11.dp,
        color = if (primary) look.primary.copy(alpha = if (enabled) 1f else 0.45f) else look.field,
        brush = if (look.glass) Brush.linearGradient(listOf(look.shine.copy(alpha = 0.24f), Color.Transparent)) else null,
        border = if (primary) Color.Transparent else look.line,
    ) {
        Row(Modifier.chromeClick(enabled = enabled, role = Role.Button, onClick = action)
            .heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            val ink = color.copy(alpha = if (enabled) 1f else 0.48f)
            if (glyph != null) LineIcon(glyph, 16.dp, ink)
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun ChromeIconButton(
    glyph: Glyph, label: String, action: () -> Unit,
    size: Dp = 38.dp, iconSize: Dp = 18.dp, circular: Boolean = false,
    enabled: Boolean = true, accent: Boolean = false,
) {
    val look = LocalChrome.current
    ChromeSurface(Modifier.size(size), radius = if (circular) size / 2 else 12.dp,
        color = look.field, brush = if (look.glass) Brush.linearGradient(listOf(look.shine, Color.Transparent)) else null) {
        Box(Modifier.fillMaxSize().semantics { contentDescription = label }
            .chromeClick(enabled = enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
            LineIcon(glyph, iconSize, (if (accent) look.accentInk else look.ink).copy(alpha = if (enabled) 1f else 0.45f))
        }
    }
}

@Composable
internal fun ChromeBadge(text: String, modifier: Modifier = Modifier, dot: Color? = null) {
    val look = LocalChrome.current
    ChromeSurface(modifier, radius = 20.dp, color = look.field) {
        Row(Modifier.padding(horizontal = 9.dp, vertical = if (dot != null) 6.dp else 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (dot != null) Box(Modifier.size(6.dp).background(dot, CircleShape))
            Text(text, fontSize = 10.sp, color = if (dot == null) look.muted else look.ink, maxLines = 1)
        }
    }
}

@Composable
internal fun ChromeRadio(selected: Boolean) {
    val look = LocalChrome.current
    val ring by animateDpAsState(if (selected) 5.dp else 1.dp, spring(stiffness = 650f))
    Box(Modifier.size(16.dp).border(ring, if (selected) look.accentInk else look.line, CircleShape))
}

private fun String.regionLetter(index: Int): Int? {
    if (getOrNull(index) != '\uD83C') return null
    return getOrNull(index + 1)?.let { it.code - 0xDDE6 }?.takeIf { it in 0..25 }
}

private fun String.flagAt(index: Int): IntOffset? {
    val row = regionLetter(index) ?: return null
    val column = regionLetter(index + 2) ?: return null
    return IntOffset(column * 36, row * 36 + 5)
}

internal fun firstServerFlag(name: String): IntOffset? =
    name.indices.firstNotNullOfOrNull { name.flagAt(it) }

@Composable
internal fun ServerName(name: String) {
    val (text, flags) = remember(name) {
        val offsets = mutableMapOf<String, IntOffset>()
        val annotated = buildAnnotatedString {
            var index = 0
            while (index < name.length) {
                val source = name.flagAt(index)
                if (source != null) {
                    val flag = name.substring(index, index + 4)
                    offsets[flag] = source
                    appendInlineContent(flag, flag)
                    index += 4
                } else {
                    append(name[index])
                    index++
                }
            }
        }
        annotated to offsets
    }
    val atlas = if (flags.isNotEmpty()) imageResource(Res.drawable.lunaris_flags) else null
    val inline = remember(flags, atlas) {
        if (atlas == null) emptyMap() else flags.mapValues { (_, source) ->
            InlineTextContent(Placeholder(22.sp, 16.sp, PlaceholderVerticalAlign.Center)) {
                Canvas(Modifier.fillMaxSize()) {
                    drawImage(atlas, srcOffset = source, srcSize = IntSize(36, 26),
                        dstSize = IntSize(size.width.toInt(), size.height.toInt()))
                }
            }
        }
    }
    Text(text, inlineContent = inline, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ChromeField(
    value: String, change: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    minLines: Int = 1, maxLines: Int = 1, invalid: Boolean = false, keyboard: KeyboardOptions = KeyboardOptions.Default,
) {
    val look = LocalChrome.current
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val color = when {
        invalid -> MaterialTheme.colorScheme.error
        focused -> look.accentInk
        else -> look.line
    }
    ChromeSurface(modifier.fillMaxWidth(), radius = 12.dp, color = look.field, border = color) {
        BasicTextField(value, change, Modifier.fillMaxWidth().heightIn(min = 40.dp),
            textStyle = TextStyle(color = look.ink, fontSize = 13.sp, lineHeight = 19.sp),
            cursorBrush = SolidColor(look.accentInk), singleLine = maxLines == 1, minLines = minLines, maxLines = maxLines,
            interactionSource = interactions, keyboardOptions = keyboard, decorationBox = { field ->
                Box(Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    contentAlignment = if (maxLines == 1) Alignment.CenterStart else Alignment.TopStart) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, fontSize = 13.sp, color = look.muted)
                    field()
                }
            })
    }
}

@Composable
internal fun PowerOrb(
    status: String?, enabled: Boolean, action: () -> Unit, modifier: Modifier = Modifier, size: Dp = 134.dp,
) {
    val look = LocalChrome.current
    val connected = status == "connected"
    val switching = status == "connecting" || status == "disconnecting"
    val hue = when {
        switching -> Color(0xFFC58120)
        connected && look.glass -> Color(0xFF208273)
        else -> look.accent
    }
    val glow = if (switching) {
        val pulse = rememberInfiniteTransition().animateFloat(0.24f, 0.68f,
            infiniteRepeatable(tween(850, easing = FastOutSlowInEasing), RepeatMode.Reverse))
        pulse.value
    } else 0.42f
    val shape = CircleShape
    val face = if (look.glass) {
        val tint = hue.copy(alpha = if (look.dark) 0.49f else 0.31f)
        Brush.linearGradient(listOf(look.shine, tint, look.panel))
    } else Brush.linearGradient(listOf(if (connected) look.primary else look.field,
        if (connected) look.primary else look.field))
    Box(modifier.size(size + 42.dp), contentAlignment = Alignment.Center) {
        if (look.glass || connected || switching) {
            Box(Modifier.fillMaxSize().border(1.dp, hue.copy(alpha = 0.20f * glow + 0.08f), shape))
            Box(Modifier.size(size + 23.dp).background(hue.copy(alpha = 0.15f * glow), shape)
                .border(1.dp, hue.copy(alpha = 0.25f * glow), shape))
        }
        val name = if (connected || switching) "Отключить VPN" else "Подключить VPN"
        ChromeSurface(Modifier.size(size), radius = size / 2, brush = face,
            border = if (look.glass) look.shine else look.line) {
            Box(Modifier.fillMaxSize().semantics { contentDescription = name }
                .chromeClick(enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
                val ink = when {
                    connected && !look.glass -> look.onPrimary
                    switching -> if (look.dark) Color(0xFFFFDA8C) else Color(0xFF7E4B08)
                    connected -> if (look.dark) Color(0xFFDBFFF5) else Color(0xFF176458)
                    else -> look.accentInk
                }
                LineIcon(Glyph.Power, 44.dp, ink.copy(alpha = if (enabled || switching) 1f else 0.59f))
            }
        }
    }
}

@Composable
internal fun Wallpaper(mode: String, strength: Float, animated: Boolean) {
    val look = LocalChrome.current
    val angle = if (animated && mode != "none") rememberInfiniteTransition().animateFloat(
        0f, (2 * PI).toFloat(), infiniteRepeatable(tween(36_000, easing = LinearEasing))
    ) else null
    Canvas(Modifier.fillMaxSize()) {
        fun haze(x: Float, y: Float, extent: Float, color: Color) {
            val position = Offset(size.width * x, size.height * y)
            val radius = (size.maxDimension * extent).coerceAtLeast(1f)
            drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), position, radius), radius, position)
        }
        if (look.glass) {
            haze(0.76f, -0.12f, 0.62f, look.lens)
            haze(0f, 0.28f, 0.55f, if (look.dark) Color(0x80254465) else Color(0x99BFD6F0))
            haze(1f, 1f, 0.52f, look.accent.copy(alpha = if (look.dark) 0.18f else 0.13f))
        }
        val time = angle?.value ?: 0f
        val colors = listOf(look.accent, lerp(look.accent, Color(0xFF548DDB), 0.55f),
            lerp(look.accent, Color(0xFF8CC9B7), 0.6f))
        when (mode) {
            "waves" -> colors.forEachIndexed { index, color ->
                val wave = Path().apply {
                    moveTo(0f, size.height)
                    for (point in 0..24) {
                        val ratio = point / 24f
                        val depth = 0.67f + index * 0.085f + sin(time + ratio * 2.8f + index) * 0.052f
                        lineTo(ratio * size.width, depth * size.height)
                    }
                    lineTo(size.width, size.height)
                    close()
                }
                drawPath(wave, color.copy(alpha = strength * (if (look.dark) 0.18f else 0.20f)))
            }
            "aurora", "gradient" -> colors.forEachIndexed { index, color ->
                haze((0.2f + index * 0.33f) + cos(time + index) * 0.14f,
                    0.25f + index * 0.23f, 0.56f, color.copy(alpha = strength * 0.49f))
            }
            "stars", "bubbles" -> repeat(if (mode == "stars") 80 else 30) { index ->
                val x = ((index + 1) * 0.381966f) % 1
                val y = (((index + 1) * 0.682328f) % 1 + 0.09f * sin(time + index)) * size.height
                val radius = if (mode == "stars") (0.7f + index % 3 * 0.35f).dp.toPx() else (8 + index % 19).dp.toPx()
                drawCircle(colors[index % 3].copy(alpha = strength * (0.25f + 0.12f * cos(time + index))),
                    radius, Offset(x * size.width, y))
            }
        }
    }
}
