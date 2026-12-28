package dev.sever.client

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow

// Only these realistic scenes ship in the app. The release manifest must match.
internal val atlasBuiltins = setOf("gb", "fi", "nl", "de", "al", "se", "ee", "lt", "pl", "us", "dk", "ru")
internal fun atlasBundled(code: String, pixel: Boolean) = !pixel && code in atlasBuiltins

internal enum class AtlasPhase { Idle, Checking, Downloading, Verifying, Ready, Failed, Cancelled }
internal enum class AtlasProblem { Network, Unpublished, Integrity, Storage, Busy, Manifest }
internal data class AtlasTransfer(
    val phase: AtlasPhase = AtlasPhase.Idle,
    val bytes: Long = 0,
    val total: Long = 0,
    val problem: AtlasProblem? = null,
)
internal interface AtlasSource {
    fun progress(pixel: Boolean): StateFlow<AtlasTransfer>
    // Inspect an existing pack without scheduling a transfer. In-memory/test sources already publish Ready.
    suspend fun inspectCached(pixel: Boolean) = Unit
    fun ensure(pixel: Boolean, manual: Boolean = false)
    fun cancel(pixel: Boolean)
    suspend fun read(code: String, pixel: Boolean): ByteArray?
}

// No implicit network in tests, previews or embedded consumers without an app data directory.
internal val LocalAtlasSource = staticCompositionLocalOf<AtlasSource?> { null }
