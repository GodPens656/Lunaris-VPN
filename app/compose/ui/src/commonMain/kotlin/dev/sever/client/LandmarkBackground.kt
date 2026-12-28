package dev.sever.client

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.sever.client.resources.Res
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.math.roundToInt

internal const val LANDMARK_ASPECT_RATIO = 16f / 9f
internal val LocalLandmarkMotion = staticCompositionLocalOf { true }
internal val LocalAtlasAutoRequest = staticCompositionLocalOf { true }

internal fun landmarkPath(code: String, pixelMode: Boolean) =
    if (pixelMode) "files/landmarks/$code.webp" else "files/realistic/$code.webp"

internal data class LoadedLandmark(val place: AtlasLandmark, val image: ImageBitmap, val motion: PreparedLandmarkMotion)
internal fun loadLandmark(place: AtlasLandmark, image: ImageBitmap, marks: SceneMarks): LoadedLandmark =
    LoadedLandmark(place, image, prepareLandmarkMotion(place.region, marks))

internal data class AtlasScene(
    val place: AtlasLandmark?, val pixel: Boolean, val remote: Boolean,
    val source: AtlasSource?, val art: LoadedLandmark?, val unreadable: Boolean, val checkingCache: Boolean, val retryDecode: () -> Unit,
)

/** Only readiness invalidates the artwork. Byte progress is observed in the strip, never the VPN controls. */
@Composable
internal fun rememberAtlasScene(place: AtlasLandmark?, pixel: Boolean, autoRequest: Boolean = true): AtlasScene {
    val source = LocalAtlasSource.current
    val shouldRequest = autoRequest && LocalAtlasAutoRequest.current
    val remote = place != null && !atlasBundled(place.region, pixel)
    val ready = if (remote && source != null) {
        val flow = remember(source, pixel) { source.progress(pixel).map { it.phase == AtlasPhase.Ready }.distinctUntilChanged() }
        val state by flow.collectAsState(source.progress(pixel).value.phase == AtlasPhase.Ready)
        state
    } else !remote
    var checkingCache by remember(remote, source, pixel, shouldRequest) {
        mutableStateOf(!shouldRequest && remote && source != null && !ready)
    }
    LaunchedEffect(remote, source, pixel, shouldRequest) {
        if (remote && source != null) {
            if (shouldRequest) source.ensure(pixel)
            else try { source.inspectCached(pixel) } finally { checkingCache = false }
        }
    }
    return key(place, pixel, source, ready) {
        var art by remember { mutableStateOf<LoadedLandmark?>(null) }
        var unreadable by remember { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        LaunchedEffect(attempt) {
            unreadable = false
            if (place != null && ready) try {
                art = withContext(Dispatchers.Default) {
                    val bytes = if (remote) source?.read(place.region, pixel) else Res.readBytes(landmarkPath(place.region, pixel))
                    bytes?.let { loadLandmark(place, it.decodeToImageBitmap(), LandmarkMotionMetadata.all().getValue(place.region)) }
                }
                unreadable = art == null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { unreadable = true }
        }
        AtlasScene(place, pixel, remote, source, art, unreadable, checkingCache) { attempt++ }
    }
}

@Composable
internal fun LandmarkOrHallBackground(scene: HallScene, compact: Boolean, modifier: Modifier, art: LoadedLandmark?) {
    Crossfade(art, modifier.clipToBounds(),
        animationSpec = tween(if (scene.animate && LocalScreenTransitions.current) 220 else 0),
        label = "connection-landmark") { picture ->
        if (picture == null) {
            // Bundled art is always available, also while offline. No flag overlays on country previews.
            HallBackground(if (scene.landmark != null) scene.copy(flag = null) else scene, compact, Modifier.fillMaxSize())
        } else {
            val image = picture.image
            val ratio = image.width.toFloat() / image.height
            val bounds = Modifier.fillMaxSize().wrapContentSize().aspectRatio(ratio)
            LandmarkBackdrop(picture, scene.animate, bounds)
        }
    }
}

/** The layout fits the artwork to its frame. Use the same pixel bounds for the water mask. */
internal fun DrawScope.drawLandmarkFrame(art: LoadedLandmark, frame: LandmarkFrame, seconds: Float, water: Boolean) {
    drawImage(art.image, IntOffset.Zero, IntSize(frame.sourceW, frame.sourceH),
        IntOffset.Zero, IntSize(frame.w, frame.h), filterQuality = art.image.landmarkFilter)
    if (water && art.motion.bands.isNotEmpty()) {
        // Both styles share a 640 × 360 coordinate system for the authored water masks.
        withTransform({ scale(frame.w.toFloat() / LANDMARK_W, frame.h.toFloat() / LANDMARK_H, pivot = Offset.Zero) }) {
            clipRect(0f, 0f, LANDMARK_W.toFloat(), LANDMARK_H.toFloat()) {
                drawLandmarkWater(art.motion, art.image, seconds)
            }
        }
    }
}

@Composable
private fun LandmarkBackdrop(art: LoadedLandmark, visible: Boolean, modifier: Modifier) {
    val systemMotion = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val active = visible && LocalLandmarkMotion.current && systemMotion > 0f && art.motion.bands.isNotEmpty()
    val time = rememberWallpaperTime(active)
    Box(modifier.semantics { contentDescription = "Пейзаж: ${art.place.title}" }.drawWithCache {
        val frame = fullLandmarkFrame(size.width.roundToInt(), size.height.roundToInt(), art.image.width, art.image.height)
        onDrawBehind { if (frame != null) drawLandmarkFrame(art, frame, if (active) time.floatValue else 0f, active) }
    })
}
