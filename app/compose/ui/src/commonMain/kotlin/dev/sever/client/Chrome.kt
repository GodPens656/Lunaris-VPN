package dev.sever.client

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.exp

internal enum class GlassEffect(val id: String, val title: String) {
    Off("none", "Нет"), Light("half", "Liquid Glass"), Full("full", "Liquid Glass с размытием"),
}

internal data class Chrome(
    val theme: String,
    val dark: Boolean,
    val accent: Color,
    val effect: GlassEffect = GlassEffect.Light,
    val iconWidth: Float = 1.55f,
) {
    val glass = effect != GlassEffect.Off
    val violet = theme == "glass"
    val radius = if (theme == "simple") 12.dp else if (glass) 26.dp else 22.dp
    val ink = when {
        violet && dark -> Color(0xFFF0EFFF)
        violet -> Color(0xFF23243C)
        dark -> Color(0xFFF0F5F1)
        else -> Color(0xFF19312C)
    }
    val muted = when {
        violet && dark -> Color(0xFFB2B3CE)
        violet -> Color(0xFF5C5E76)
        dark -> Color(0xFFAABBB0)
        else -> Color(0xFF596D66)
    }
    val base = when {
        theme == "amoled" -> Color.Black
        violet && dark -> Color(0xFF111422)
        violet -> Color(0xFFEDEFF9)
        dark -> Color(0xFF101D19)
        else -> Color(0xFFEEF4F1)
    }
    private val solidPanel = when {
        violet && dark -> Color(0xFF212437)
        violet -> Color(0xFFF6F7FF)
        theme == "amoled" -> Color(0xFF090D0B)
        theme == "simple" -> base
        dark -> Color(0xFF172622)
        else -> Color.White
    }
    val panel = if (glass) solidPanel.copy(alpha = if (dark) 0.79f else 0.76f) else solidPanel
    val field = when {
        violet && glass && dark -> Color(0x33A7ABED)
        glass && dark -> lerp(solidPanel, ink, 0.09f).copy(alpha = 0.94f)
        glass -> Color(0xAEFFFFFF)
        violet && dark -> Color(0xFF30344B)
        violet -> Color(0xFFFFFBFF)
        dark -> Color(0xFF24352E)
        else -> Color(0xFFE6EFEB)
    }
    val line = if (glass) {
        if (dark) Color(0x36BFC0ED) else Color(0x28525D86)
    } else if (dark) Color(0xFF2D4037) else Color(0xFFD9E5DF)
    val popup = if (glass) {
        solidPanel.copy(alpha = if (dark) 0.95f else 0.96f)
    } else solidPanel
    val shine = if (dark) Color(0x42868AC9) else Color(0xCBFFFFFF)
    val lens = if (violet) {
        if (dark) Color(0x80524591) else Color(0xBFD9D3FF)
    } else lerp(base, accent, if (dark) 0.35f else 0.16f)
    val accentInk = when {
        dark && accent.luminance() < 0.36f -> lerp(accent, Color.White, 0.55f)
        !dark && accent.luminance() > 0.35f -> lerp(accent, ink, 0.67f)
        dark -> accent
        else -> lerp(accent, ink, 0.22f)
    }
    val primary = if (violet && dark) lerp(accent, Color(0xFF392A65), 0.48f) else accent
    val onPrimary = if (primary.luminance() > 0.18f) Color(0xFF071915) else Color.White

    fun scheme(): ColorScheme {
        val scheme = if (dark) darkColorScheme() else lightColorScheme()
        val accentContainer = lerp(solidPanel, accent, if (dark) 0.24f else 0.18f)
        return scheme.copy(
            primary = primary, onPrimary = onPrimary, primaryContainer = accentContainer, onPrimaryContainer = ink,
            secondary = accentInk, onSecondary = onPrimary, secondaryContainer = accentContainer, onSecondaryContainer = ink,
            tertiary = accentInk, onTertiary = onPrimary, tertiaryContainer = accentContainer, onTertiaryContainer = ink,
            background = base, onBackground = ink, surface = solidPanel, surfaceTint = accent,
            onSurface = ink, surfaceVariant = if (dark && violet) Color(0xFF2C304C) else lerp(base, ink, 0.06f),
            onSurfaceVariant = muted, outline = line, outlineVariant = line,
        )
    }
}

internal val LocalChrome = staticCompositionLocalOf { Chrome("glass", false, Color(0xFF5941B2)) }
internal val LocalScreenTransitions = staticCompositionLocalOf { true }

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
internal fun Modifier.chromeToggle(
    checked: Boolean,
    role: Role = Role.Checkbox,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
): Modifier {
    val interactions = remember { MutableInteractionSource() }
    return chromeFeedback(interactions).toggleable(checked, interactions, ripple(), enabled = enabled, role = role, onValueChange = onChange)
}

internal enum class Glyph(vararg val paths: String, val filledPaths: IntRange = IntRange.EMPTY) {
    Shield("M12 3 4.5 6v5c0 5 7.5 10 7.5 10s7.5-5 7.5-10V6Z", "m9 12 2 2 4-4", filledPaths = 0..0),
    Power("M12 3v8 M7 6a8 8 0 1 0 10 0"),
    Servers("M6 3h12a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z",
        "M6 14h12a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2Z",
        "M8 6.5h.01 M8 17.5h.01 M12 6.5h4 M12 17.5h4", filledPaths = 0..1),
    Link("m10 13 4-4m-7 6-1 1a4 4 0 0 0 6 6l4-4a4 4 0 0 0 0-6 M17 9l1-1a4 4 0 0 0-6-6L8 6a4 4 0 0 0 0 6"),
    Copy("M8 16H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v3", "M10 8h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-9a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2Z"),
    Settings("M4 6h5m4 0h7 M4 12h9m4 0h3 M4 18h3m4 0h9",
        "M9 6a2 2 0 1 0 4 0 2 2 0 1 0-4 0 M13 12a2 2 0 1 0 4 0 2 2 0 1 0-4 0 M7 18a2 2 0 1 0 4 0 2 2 0 1 0-4 0",
        filledPaths = 1..1),
    Routing("M12 8v5 M5 16v-3h14v3 M12 2a3 3 0 1 0 0 6 3 3 0 1 0 0-6 M2 16h6v5H2z M16 16h6v5h-6z"),
    Log("M7 3h10a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z", "M9 8h6 M9 12h6 M9 16h4",
        filledPaths = 0..0),
    Moon("M20.8 13A9 9 0 0 1 11 3.2 9 9 0 1 0 20.8 13Z"),
    Tray("M12 3v11m-4-4 4 4 4-4 M4 15v5h16v-5"),
    Globe("M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20Z M2 12h20 M12 2c-6 5-6 15 0 20 6-5 6-15 0-20Z"),
    Search("M10 3a7 7 0 1 0 0 14 7 7 0 1 0 0-14Z M15 15l6 6"),
    Close("M6 6l12 12M18 6 6 18"),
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
internal fun LineIcon(glyph: Glyph, size: Dp = 20.dp, color: Color = LocalContentColor.current, fill: Color = Color.Unspecified) {
    val paths = remember(glyph) { glyph.paths.map { PathParser().parsePathString(it).toPath() } }
    val stroke = Stroke(LocalChrome.current.iconWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val filledLink = glyph == Glyph.Link && fill != Color.Unspecified
    Canvas(Modifier.size(size)) {
        val factor = this.size.minDimension / 24f
        scale(factor, factor, Offset.Zero) {
            if (filledLink) {
                // The links are open strokes, so draw the colored chain inside a contrasting stroke.
                val rim = Stroke(stroke.width + 2.8f, cap = stroke.cap, join = stroke.join)
                val body = Stroke(stroke.width + 1.1f, cap = stroke.cap, join = stroke.join)
                paths.forEach { drawPath(it, color, style = rim) }
                paths.forEach { drawPath(it, fill, style = body) }
            } else {
                if (fill != Color.Unspecified) glyph.filledPaths.forEach { drawPath(paths[it], fill) }
                paths.forEach { drawPath(it, color, style = stroke) }
            }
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
    highlights: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(radius)
    val frosted = look.effect == GlassEffect.Full && color == look.panel
    val backdrop = if (frosted) LocalGlassBackdrop.current else null
    val tint = if (frosted && backdrop == null) lerp(color, look.base, 0.39f) else color
    val finish = brush ?: if (look.glass || !highlights) null else remember(look) {
        Brush.linearGradient(listOf(look.shine.copy(alpha = if (look.dark) 0.09f else 0.19f),
            Color.Transparent, look.accent.copy(alpha = 0.04f)))
    }
    val clipped = modifier.clip(shape)
    val surface = if (backdrop == null) clipped else clipped.frostedBackdrop(backdrop)
    Box(surface.background(tint).border(1.dp, border, shape)) {
        if (finish != null || (look.glass && highlights)) {
            var overlay = Modifier.matchParentSize()
            if (finish != null) overlay = overlay.background(finish)
            if (look.glass && highlights) overlay = overlay.glassHighlights(radius, look)
            Box(overlay)
        }
        content()
    }
}

private const val dialogMotionMillis = 404
private val dialogMotion = Easing { fraction ->
    val time = fraction * 9.23f
    val settled = 1f - (1f + 9.23f) * exp(-9.23f)
    (1f - (1f + time) * exp(-time)) / settled
}
private val LocalDialogInteractive = staticCompositionLocalOf { true }

@Composable
internal fun <T : Any> ChromeDialogHost(value: T?, dismiss: () -> Unit, content: @Composable (T) -> Unit) {
    val animated = LocalScreenTransitions.current
    val transitionState = remember { MutableTransitionState<T?>(null) }
    transitionState.targetState = value
    val transition = rememberTransition(transitionState, label = "Диалог Lunaris")
    if (value == null && transitionState.currentState == null && transitionState.isIdle) return

    // The modal has its own layout owner. Keep its text metrics aligned with the restored app theme.
    val look = LocalChrome.current
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shapes = MaterialTheme.shapes
    val textDensity = LocalDensity.current
    val textStyle = LocalTextStyle.current
    Dialog(onDismissRequest = { if (value != null) dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes) {
            CompositionLocalProvider(LocalChrome provides look, LocalContentColor provides look.ink,
                LocalDensity provides textDensity, LocalTextStyle provides textStyle) {
                transition.AnimatedContent(contentKey = { it != null }, contentAlignment = Alignment.Center, transitionSpec = {
                    val enter = if (animated) fadeIn(tween(dialogMotionMillis, easing = dialogMotion)) +
                        scaleIn(tween(dialogMotionMillis, easing = dialogMotion), initialScale = 1.2f) else EnterTransition.None
                    val exit = if (animated) fadeOut(tween(dialogMotionMillis, easing = dialogMotion)) else ExitTransition.None
                    (enter togetherWith exit).using(null)
                }) { shown ->
                    if (shown != null) CompositionLocalProvider(LocalDialogInteractive provides (value != null)) {
                        content(shown)
                    }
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
    val interactive = LocalDialogInteractive.current
    Box(Modifier.padding(20.dp).widthIn(max = 450.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
        ChromeSurface(Modifier.fillMaxWidth(), color = look.popup) {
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
                    if (cancel != null) ChromeButton(cancel, dismiss, enabled = interactive)
                    ChromeButton(confirm, onConfirm, primary = true, enabled = enabled && interactive)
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
        highlights = !primary,
        border = if (primary) Color.Transparent else look.line,
    ) {
        Row(Modifier.chromeClick(enabled = enabled, role = Role.Button, onClick = action)
            .heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            val ink = color.copy(alpha = if (enabled) 1f else 0.48f)
            if (glyph != null) LineIcon(glyph, 16.dp, ink)
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = ink,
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
internal fun ChromeBadge(text: String) {
    val look = LocalChrome.current
    ChromeSurface(radius = 20.dp, color = look.field) {
        Text(text, Modifier.padding(horizontal = 9.dp, vertical = 3.dp), fontSize = 10.sp, color = look.muted, maxLines = 1)
    }
}

@Composable
internal fun ChromeRadio(selected: Boolean) {
    val look = LocalChrome.current
    val ring by animateDpAsState(if (selected) 5.dp else 1.5.dp, spring(stiffness = 650f))
    Box(Modifier.size(16.dp).border(ring, if (selected) look.accentInk else look.muted.copy(alpha = 0.65f), CircleShape))
}

@Composable
internal fun ServerName(
    name: String,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = 13.sp,
    fontWeight: FontWeight = FontWeight.SemiBold,
    maxLines: Int = 2,
    modifier: Modifier = Modifier,
) {
    val (text, flags) = remember(name) {
        val images = mutableMapOf<String, CountryFlag>()
        val annotated = buildAnnotatedString {
            var index = 0
            while (index < name.length) {
                val source = name.flagAt(index)
                if (source != null) {
                    val flag = name.substring(index, index + 4)
                    images[flag] = source
                    appendInlineContent(flag, flag)
                    index += 4
                } else {
                    append(name[index])
                    index++
                }
            }
        }
        annotated to images
    }
    val inline = remember(flags) {
        flags.mapValues { (_, source) ->
            InlineTextContent(Placeholder(22.sp, 16.sp, PlaceholderVerticalAlign.Center)) {
                FlagThumbnail(source, Modifier.fillMaxSize())
            }
        }
    }
    Text(text, modifier = modifier, inlineContent = inline, color = color, fontSize = fontSize, fontWeight = fontWeight,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ChromeField(
    value: String, change: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    minLines: Int = 1, maxLines: Int = 1, invalid: Boolean = false, keyboard: KeyboardOptions = KeyboardOptions.Default,
    search: Boolean = false,
) {
    val look = LocalChrome.current
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val color = when {
        invalid -> MaterialTheme.colorScheme.error
        focused -> look.accentInk
        else -> look.line
    }
    val fontFamily = LocalTextStyle.current.fontFamily
    ChromeSurface(modifier.fillMaxWidth(), radius = 12.dp, color = look.field, border = color) {
        BasicTextField(value, change, Modifier.fillMaxWidth().heightIn(min = 42.dp)
            .semantics { if (placeholder.isNotBlank()) contentDescription = placeholder },
            textStyle = TextStyle(color = look.ink, fontSize = 13.sp, lineHeight = 19.sp, fontFamily = fontFamily),
            cursorBrush = SolidColor(look.accentInk), singleLine = maxLines == 1, minLines = minLines, maxLines = maxLines,
            interactionSource = interactions, keyboardOptions = keyboard, decorationBox = { field ->
                Row(Modifier.padding(start = 11.dp, end = if (search && value.isNotEmpty()) 0.dp else 11.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (search) LineIcon(Glyph.Search, 18.dp, look.muted)
                    Box(Modifier.weight(1f).padding(vertical = 9.dp),
                        contentAlignment = if (maxLines == 1) Alignment.CenterStart else Alignment.TopStart) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(placeholder, fontSize = 13.sp, color = look.muted,
                                maxLines = maxLines, overflow = TextOverflow.Ellipsis)
                        }
                        field()
                    }
                    if (search && value.isNotEmpty()) {
                        Box(Modifier.size(42.dp).semantics { contentDescription = "Очистить поиск" }
                            .chromeClick(role = Role.Button) { change("") }, contentAlignment = Alignment.Center) {
                            LineIcon(Glyph.Close, 18.dp, look.muted)
                        }
                    }
                }
            })
    }
}

@Composable
internal fun PowerOrb(
    status: String?, enabled: Boolean, action: () -> Unit, modifier: Modifier = Modifier, size: Dp = 134.dp,
    caption: String? = null,
) {
    val look = LocalChrome.current
    val connected = status == "connected"
    val switching = status == "connecting" || status == "disconnecting"
    val failed = status == "error"
    val hue = connectionTone(status)
    val glow = if (switching && LocalScreenTransitions.current) {
        val pulse = rememberInfiniteTransition().animateFloat(0.24f, 0.68f,
            infiniteRepeatable(tween(850, easing = FastOutSlowInEasing), RepeatMode.Reverse))
        pulse.value
    } else if (connected || switching) 0.85f else 0.12f
    val shape = CircleShape
    val fill = when {
        connected -> if (look.dark) Color(0xFF54E5BD) else Color(0xFF08745C)
        switching -> if (look.dark) Color(0xFFFFDA8C) else Color(0xFFFFE6B4)
        else -> look.popup.copy(alpha = 1f)
    }
    val face = Brush.verticalGradient(listOf(lerp(fill, Color.White, if (look.dark) 0.08f else 0.13f), fill))
    val halo = if (connected) fill else hue
    Box(modifier.size(size + 42.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().background(halo.copy(alpha = 0.12f * glow), shape)
            .border(1.dp, Color.White.copy(alpha = 0.45f), shape))
        Box(Modifier.size(size + 22.dp).background(Color.White.copy(alpha = 0.25f), shape)
            .border(1.dp, Color.White.copy(alpha = 0.64f), shape))
        val name = if (connected || switching) "Отключить VPN" else "Подключить VPN"
        ChromeSurface(Modifier.size(size), radius = size / 2, brush = face, highlights = false,
            border = if (look.glass) look.shine else look.line) {
            Box(Modifier.fillMaxSize().semantics {
                contentDescription = name
                if (caption != null) stateDescription = caption
            }
                .chromeClick(enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
                val ink = when {
                    switching -> Color(0xFF754600)
                    failed -> hue
                    connected -> if (look.dark) Color(0xFF073929) else Color.White
                    else -> look.ink
                }
                LineIcon(Glyph.Power, (size * 0.41f).coerceAtMost(62.dp), ink.copy(alpha = if (enabled || switching) 1f else 0.42f))
            }
        }
    }
}

@Composable
internal fun connectionTone(status: String?): Color {
    val look = LocalChrome.current
    return when (status) {
        "connected" -> if (look.dark) Color(0xFF6DDFB6) else Color(0xFF08745C)
        "connecting", "disconnecting" -> if (look.dark) Color(0xFFFFDA8C) else Color(0xFF895104)
        "error" -> MaterialTheme.colorScheme.error
        else -> look.muted
    }
}

@Composable
internal fun MiniPowerButton(status: String?, caption: String, enabled: Boolean, action: () -> Unit, size: Dp) {
    val look = LocalChrome.current
    val switching = status == "connecting" || status == "disconnecting"
    val tone = connectionTone(status)
    val active = status == "connected" || switching || status == "error"
    val name = if (status == "connected" || switching) "Отключить VPN" else "Подключить VPN"
    ChromeSurface(Modifier.size(size), radius = size / 2,
        color = if (active) lerp(look.field, tone, 0.17f) else look.field,
        border = if (active) tone.copy(alpha = 0.42f) else look.line) {
        Box(Modifier.fillMaxSize().semantics {
            contentDescription = name
            stateDescription = caption
        }.chromeClick(enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
            if (switching) CircularProgressIndicator(Modifier.size(26.dp), color = tone, strokeWidth = 1.5.dp)
            LineIcon(Glyph.Power, if (switching) 14.dp else 19.dp, tone.copy(alpha = if (enabled || active) 1f else 0.55f))
        }
    }
}
