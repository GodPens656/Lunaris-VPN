package dev.sever.client

internal enum class TileAction { Connect, Disconnect, Cancel, Setup, OpenApp, None }
internal data class TileDisplay(val active: Boolean, val text: String, val action: TileAction, val session: String? = null)
internal data class TileNativeState(val status: String?, val canStart: Boolean, val guard: Boolean, val session: String? = null)

// A connected badge requires a fresh authenticated Binder reply, even after process death.
// Never interpret lost IPC as disconnected, and never turn off a fail-closed traffic guard.
internal fun tileDisplay(native: TileNativeState?, engine: QuickTileEngineState?, hasVault: Boolean): TileDisplay {
    fun other(text: String, action: TileAction = TileAction.None) = TileDisplay(false, text, action)
    if (native == null) return other("Проверяем состояние…")
    if (native.guard) return other("Трафик заблокирован", TileAction.OpenApp)
    if (native.status == "disconnecting" || engine?.status == "disconnecting")
        return other("Отключаем…")
    if (native.status == "connected") return TileDisplay(true, "Включён", TileAction.Disconnect, native.session)
    if (native.status == "connecting" ||
        (native.status in listOf("disconnected", "error") && engine?.status == "connecting"))
        return TileDisplay(false, "Подключаем…", TileAction.Cancel, native.session)
    if (native.status !in listOf("disconnected", "error") || !native.canStart)
        return other("Проверяем состояние…")
    if (!hasVault || engine?.hasTarget == false) return other("Выбрать сервер", TileAction.Setup)
    if (native.status == "error" || engine?.status == "error")
        return other("Повторить подключение", TileAction.Connect)
    return other("Выключен", TileAction.Connect)
}

internal fun tileCommandStillMatches(old: TileAction, fresh: TileAction,
    expectedSession: String? = null, liveSession: String? = null) =
    old == fresh && old in listOf(TileAction.Connect, TileAction.Disconnect, TileAction.Cancel) &&
        (old == TileAction.Connect || expectedSession == liveSession)

// Re-check after async native/vault I/O. Stop/cancel must never ask for or take VPN ownership.
// A newly connected session is not the connecting one that an old "cancel" tap targeted.
internal suspend fun applyTileCommand(
    wanted: TileAction, current: () -> Boolean, read: suspend () -> TileAction,
    permissionReady: () -> Boolean, issue: suspend (connect: Boolean) -> Unit,
): Boolean {
    if (!current()) return false
    val fresh = read()
    if (!current() || !tileCommandStillMatches(wanted, fresh)) return false
    if (wanted == TileAction.Connect && !permissionReady()) return false
    issue(wanted == TileAction.Connect)
    return true
}

// Applied process-wide, not per TileService: shade close/reopen and multi-taps cannot invert an operation.
internal class TileTapGate(private val nowMs: () -> Long) {
    private var entered = false
    private var last: Long? = null
    fun enter(): Boolean {
        val tick = nowMs()
        if (entered || last?.let { tick - it < 650 } == true) return false
        last = tick
        entered = true
        return true
    }
    fun leave() { entered = false }
}
