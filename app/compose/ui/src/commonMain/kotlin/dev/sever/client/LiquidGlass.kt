package dev.sever.client

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal class GlassBackdrop(val source: GraphicsLayer, val blurred: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Unspecified)
}

internal val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

@Composable
internal fun rememberGlassBackdrop(radius: Dp): GlassBackdrop? {
    val px = with(LocalDensity.current) { radius.toPx() }
    val effect = remember(px) { BlurEffect(px, px, TileMode.Clamp) }
    if (!effect.isSupported()) return null
    val source = rememberGraphicsLayer()
    val blurred = rememberGraphicsLayer()
    return remember(source, blurred, effect) {
        blurred.renderEffect = effect
        GlassBackdrop(source, blurred)
    }
}

internal fun Modifier.captureBackdrop(backdrop: GlassBackdrop?): Modifier {
    if (backdrop == null) return this
    return onGloballyPositioned { backdrop.origin = it.positionInRoot() }
        .drawWithContent {
            // Only record the artwork, so panes never sample their own content.
            backdrop.source.record { this@drawWithContent.drawContent() }
            backdrop.blurred.record { drawLayer(backdrop.source) }
            drawLayer(backdrop.source)
        }
}

@Composable
internal fun GlassScene(
    wallpaper: WallpaperMode,
    intensity: Float,
    time: FloatState,
    flag: CountryFlag?,
    desktop: Boolean,
    animateWallpaper: Boolean = true,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    val look = LocalChrome.current
    val backdrop = if (look.effect == GlassEffect.Full) rememberGlassBackdrop(22.dp) else null

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val portrait = !desktop && maxHeight > maxWidth
        Box(Modifier.matchParentSize().captureBackdrop(backdrop).background(look.base)) {
            Wallpaper(wallpaper, intensity, time, animateMoon = animateWallpaper) {
                FlagBackdrop(flag, portrait, Modifier.matchParentSize())
            }
        }
        CompositionLocalProvider(LocalGlassBackdrop provides backdrop) { content() }
    }
}

@Composable
internal fun Modifier.frostedBackdrop(backdrop: GlassBackdrop): Modifier {
    var origin by remember(backdrop) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawWithContent {
        val wallpaperOrigin = backdrop.origin
        val paneOrigin = origin
        if (wallpaperOrigin != Offset.Unspecified && paneOrigin != Offset.Unspecified) {
            val offset = wallpaperOrigin - paneOrigin
            // A slight magnification makes the blurred background bend into the pane at its edges.
            withTransform({
                scale(1.035f, 1.035f, center)
                translate(offset.x, offset.y)
            }) {
                drawLayer(backdrop.blurred)
            }
        }
        drawContent()
    }
}

internal fun Modifier.glassHighlights(radius: Dp, look: Chrome): Modifier = drawWithCache {
    val rimWidth = 1.dp.toPx()
    val inset = rimWidth / 2f
    val rimSize = Size((size.width - rimWidth).coerceAtLeast(0f), (size.height - rimWidth).coerceAtLeast(0f))
    val corner = CornerRadius((radius.toPx() - inset).coerceAtLeast(0f))
    val sheen = Brush.linearGradient(
        0f to Color.White.copy(alpha = if (look.dark) 0.13f else 0.48f),
        0.33f to Color.White.copy(alpha = if (look.dark) 0.025f else 0.15f),
        0.67f to Color.Transparent,
        1f to look.accent.copy(alpha = if (look.dark) 0.09f else 0.06f),
        end = Offset(size.width, size.height),
    )
    val rim = Brush.linearGradient(
        0f to Color.White.copy(alpha = if (look.dark) 0.38f else 0.88f),
        0.43f to Color.White.copy(alpha = if (look.dark) 0.04f else 0.16f),
        0.72f to Color.Transparent,
        1f to look.accent.copy(alpha = if (look.dark) 0.42f else 0.33f),
        end = Offset(size.width, size.height),
    )
    onDrawBehind {
        drawRect(sheen)
        if (rimSize.width > 0f && rimSize.height > 0f) {
            drawRoundRect(rim, Offset(inset, inset), rimSize, corner, style = Stroke(rimWidth))
        }
    }
}
