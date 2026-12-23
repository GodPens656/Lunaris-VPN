package dev.sever.client

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import dev.sever.client.resources.Res
import kotlinx.coroutines.flow.MutableStateFlow

// Only desktopTest receives these classpath fixtures. No network, cache, mutable home directory,
// or duplicated APK/JAR payload is required for the existing full-render tests.
internal val testBundledAtlasCodes = "al de dk ee fi gb lt nl pl ru se us".split(' ').toSet()

internal suspend fun referenceAtlasBytes(code: String, pixelMode: Boolean): ByteArray {
    require(code in atlasLandmarks)
    if (!pixelMode && code in testBundledAtlasCodes)
        return Res.readBytes("files/realistic/$code.webp")
    val folder = if (pixelMode) "pixel" else "realistic"
    return requireNotNull(TestAtlasSource::class.java.getResourceAsStream("/$folder/$code.webp")) {
        "Missing test-only atlas reference $folder/$code.webp (see docs/ATLAS-PACKS.md)"
    }.use { it.readBytes() }
}

internal object TestAtlasSource : AtlasSource {
    private val ready = MutableStateFlow(AtlasTransfer(AtlasPhase.Ready))
    override fun progress(pixel: Boolean) = ready
    override fun ensure(pixel: Boolean, manual: Boolean) = Unit
    override fun cancel(pixel: Boolean) = Unit
    override suspend fun read(code: String, pixel: Boolean): ByteArray = referenceAtlasBytes(code, pixel)
}

@Composable
internal fun WithTestAtlas(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAtlasSource provides TestAtlasSource, content = content)
}

