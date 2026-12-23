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
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.math.roundToInt

internal const val LANDMARK_ASPECT_RATIO = 16f / 9f
internal val LocalLandmarkMotion = staticCompositionLocalOf { true }

internal fun landmarkPath(code: String, pixelMode: Boolean) =
    if (pixelMode) "files/landmarks/$code.png" else "files/realistic/$code.jpg"

internal data class LoadedLandmark(val place: AtlasLandmark, val image: ImageBitmap, val motion: PreparedLandmarkMotion)
internal fun loadLandmark(place: AtlasLandmark, image: ImageBitmap, marks: SceneMarks): LoadedLandmark =
    LoadedLandmark(place, image, prepareLandmarkMotion(place.region, marks))

private sealed interface AtlasLayer {
    data object Hall : AtlasLayer
    data object Loading : AtlasLayer
    data class Picture(val art: LoadedLandmark) : AtlasLayer
    data class Failed(val place: AtlasLandmark) : AtlasLayer
}

@Composable
internal fun LandmarkOrHallBackground(scene: HallScene, compact: Boolean, modifier: Modifier) {
    val place = scene.landmark
    val loaded by produceState<AtlasLayer>(AtlasLayer.Loading, place, scene.pixelMode) {
        if (place == null) { value = AtlasLayer.Hall; return@produceState }
        // Keep the preceding picture while the new texture decodes. Do not flash
        // the fallback hall (and its flag) underneath a supported, loading city.
        value = try {
            withContext(Dispatchers.Default) {
                val bitmap = Res.readBytes(landmarkPath(place.region, scene.pixelMode)).decodeToImageBitmap()
                AtlasLayer.Picture(loadLandmark(place, bitmap, LandmarkMotionMetadata.all().getValue(place.region)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { AtlasLayer.Failed(place) }
    }
    val current = loaded
    val display = when {
        place == null -> AtlasLayer.Hall
        current is AtlasLayer.Picture -> current
        current is AtlasLayer.Failed && current.place == place -> AtlasLayer.Hall
        else -> AtlasLayer.Loading
    }
    Crossfade(display, modifier.clipToBounds(),
        animationSpec = tween(if (scene.animate && LocalScreenTransitions.current) 220 else 0),
        label = "connection-landmark") { layer ->
        when (layer) {
            is AtlasLayer.Picture -> {
                val image = layer.art.image
                val bounds = Modifier.fillMaxSize().wrapContentSize()
                    .aspectRatio(image.width.toFloat() / image.height)
                LandmarkBackdrop(layer.art, scene.animate, bounds)
            }
            AtlasLayer.Hall -> HallBackground(scene, compact, Modifier.fillMaxSize())
            else -> Box(Modifier.fillMaxSize())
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
