package dev.sever.client

/** Kept small on purpose: Quick Settings never displays profile names, addresses or logs. */
data class QuickTileEngineState(val status: String?, val hasTarget: Boolean)
suspend fun Client.quickTileSummary(refreshAfterTap: Boolean = false): QuickTileEngineState {
    val result = request(if (refreshAfterTap) "quick_tile_refresh" else "quick_tile_state") as kotlinx.serialization.json.JsonObject
    return QuickTileEngineState(result.text("status"), result.flag("has_target"))
}
suspend fun Client.prepareQuickTileCommand() {
    start() // NativeEngine's process-wide OnceCell reuses the already open encrypted repository.
    quickTileSummary(refreshAfterTap = true) // sync with the real service; no profile or log payload
}
suspend fun Client.performQuickTileCommand(connect: Boolean) {
    request(if (connect) "connect" else "disconnect") // explicit, never stale blind toggle
}
