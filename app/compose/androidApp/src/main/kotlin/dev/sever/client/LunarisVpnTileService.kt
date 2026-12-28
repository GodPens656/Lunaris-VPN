package dev.sever.client

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.sever.vpn.MobileConnectionAttempt
import dev.sever.vpn.NativeBridge
import dev.sever.vpn.VpnPermissionActivity
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume

internal suspend fun NativeBridge.liveTileState(): TileNativeState? = suspendCancellableCoroutine { continuation ->
    readTileServiceState { data ->
        if (continuation.isActive) continuation.resume(data?.let {
            TileNativeState(it["status"] as? String, it["can_start"] == true, it["failure_guard_active"] == true,
                it[MobileConnectionAttempt.EXTRA] as? String)
        })
    }
}

internal fun tileScreen(ctx: Context, servers: Boolean) = Intent(ctx, MainActivity::class.java).apply {
    action = if (servers) TileService.ACTION_QS_TILE_PREFERENCES else Intent.ACTION_MAIN
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}

internal suspend fun readTile(ctx: Context, bridge: NativeBridge): TileDisplay {
    val backend = AndroidHost.existingClient?.let { client -> runCatching { client.quickTileSummary() }.getOrNull() }
    val hasVault = backend != null || withContext(Dispatchers.IO) { File(AndroidHost.dataDirectory(ctx), "state.enc").isFile }
    return tileDisplay(bridge.liveTileState(), backend, hasVault)
}

/** System binds only while the tile is visible. A listen/add/boot cannot initiate VPN or open the vault. */
class LunarisVpnTileService : TileService() {
    private var listening: Job? = null
    private var displayed = tileDisplay(null, null, false)
    private var lastRender: TileDisplay? = null
    private var watching: NativeBridge? = null
    private val binderLost: () -> Unit = { render(tileDisplay(null, null, false)) }

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        lastRender = null
        render(tileDisplay(null, null, false))
        val bridge = AndroidHost.acquire(this, this)
        watching = bridge
        bridge.addTileBindingLoss(binderLost)
        listening = scope.launch {
            while (isActive) {
                val fresh = runCatching { readTile(applicationContext, bridge) }.getOrNull()
                ensureActive()
                render(fresh ?: tileDisplay(null, null, false))
                delay(1200)
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel(); listening = null
        watching?.removeTileBindingLoss(binderLost); watching = null
        AndroidHost.release(this)
        super.onStopListening()
    }

    override fun onDestroy() {
        listening?.cancel()
        watching?.removeTileBindingLoss(binderLost); watching = null
        AndroidHost.release(this)
        super.onDestroy()
    }

    private fun render(value: TileDisplay) {
        displayed = value
        if (lastRender == value) return
        val tile = qsTile ?: return
        tile.label = "Lunaris VPN"
        tile.contentDescription = "Lunaris VPN: " + value.text
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = value.text
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = value.text
        tile.state = when { value.active -> Tile.STATE_ACTIVE
            value.action == TileAction.None -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE }
        runCatching { tile.updateTile() }.onSuccess { lastRender = value }
    }

    @Suppress("DEPRECATION")
    private fun show(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 31826, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else startActivityAndCollapse(intent)
    }

    override fun onClick() {
        super.onClick()
        val wanted = displayed
        if (wanted.action == TileAction.None) return
        if (isLocked) unlockAndRun { clicked(wanted) } else clicked(wanted)
    }

    private fun clicked(wanted: TileDisplay) {
        // Unlocking can take time: revalidate both the displayed direction and current state.
        if (isLocked || !gate.enter()) return
        val app = applicationContext
        val lease = Any()
        val bridge = AndroidHost.acquire(app, lease)
        scope.launch {
            try {
                var fresh = readTile(app, bridge)
                if (fresh.action == TileAction.Setup || fresh.action == TileAction.OpenApp) {
                    show(tileScreen(app, fresh.action == TileAction.Setup)); return@launch
                }
                if (!tileCommandStillMatches(wanted.action, fresh.action, wanted.session, fresh.session)) return@launch
                val client = AndroidHost.client(app)
                client.prepareQuickTileCommand()
                fresh = readTile(app, bridge)
                if (fresh.action == TileAction.Setup || fresh.action == TileAction.OpenApp) {
                    show(tileScreen(app, fresh.action == TileAction.Setup)); return@launch
                }
                if (isLocked || !tileCommandStillMatches(wanted.action, fresh.action, wanted.session, fresh.session)) return@launch
                if (wanted.action == TileAction.Connect) {
                    // Android may change ownership. Only ask here, never from onStartListening.
                    val consent = VpnService.prepare(app)
                    if (consent != null) {
                        show(VpnPermissionActivity.forUserGesture(app, consent) { accepted ->
                            if (accepted && runCatching { VpnService.prepare(app) == null }.getOrDefault(false))
                                runCatching { TileConnectionService.submit(app, TileAction.Connect) }
                        })
                        return@launch
                    }
                }
                TileConnectionService.submit(app, wanted.action, wanted.session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // For example an OEM refused a background FGS start. Show the real UI rather
                // than marking success, bypassing policy, or retrying behind the user's back.
                runCatching { show(tileScreen(app, false)) }
            } catch (_: LinkageError) {
                runCatching { show(tileScreen(app, false)) }
            } finally {
                AndroidHost.release(lease)
                gate.leave()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val gate = TileTapGate(SystemClock::elapsedRealtime)
    }
}
