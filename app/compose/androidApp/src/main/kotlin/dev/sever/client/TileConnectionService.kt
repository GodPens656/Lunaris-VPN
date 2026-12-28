package dev.sever.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import dev.sever.vpn.NativeBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User-started temporary foreground ownership while the *existing* Rust engine selects a
 * server/core. No TUN, profiles, native runtime or VPN worker are created by this service.
 * Android can destroy the QS binding the instant the shade closes. Never entrust an
 * in-flight asynchronous auto-selection solely to that binding. No restart after a kill.
 */
class TileConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Mutex()
    private lateinit var bridge: NativeBridge
    private var latest = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        bridge = AndroidHost.acquire(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wanted = when (intent?.action) {
            CONNECT -> TileAction.Connect
            DISCONNECT -> TileAction.Disconnect
            CANCEL -> TileAction.Cancel
            else -> { stopSelfResult(startId); return START_NOT_STICKY }
        }
        val expectedSession = intent?.getStringExtra(EXPECTED_SESSION)
        latest = startId
        try {
            foreground(wanted == TileAction.Connect)
        } catch (_: Exception) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        scope.launch {
            try {
                val client = AndroidHost.client(applicationContext)
                val sent = serial.withLock {
                    if (latest != startId) return@withLock false
                    applyTileCommand(wanted,
                        current = { latest == startId },
                        read = {
                            client.prepareQuickTileCommand()
                            val fresh = readTile(applicationContext, bridge)
                            if (tileCommandStillMatches(wanted, fresh.action, expectedSession, fresh.session)) fresh.action
                            else TileAction.None
                        },
                        permissionReady = { VpnService.prepare(this@TileConnectionService) == null },
                        issue = { connect -> client.performQuickTileCommand(connect) })
                }
                // Rust's connect returns after scheduling its connector, not after TUN exists.
                // Keep the process available through selection even if the user closed the shade.
                // A stale task cannot issue STOP or pull down a newer connection. If the upper
                // bound is reached it only releases this coordinator, never the real VPN.
                if (sent && wanted == TileAction.Connect) withTimeoutOrNull(10 * 60_000L) {
                    while (latest == startId && isActive) {
                        val phase = client.quickTileSummary(refreshAfterTap = true).status
                        if (phase != "connecting") break
                        delay(700)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Native engine/service retains its own error. Do not retry or display fake state.
            } catch (_: LinkageError) {
                // The normal application can explain a missing native library.
            } finally {
                if (latest == startId) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun foreground(connect: Boolean) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Быстрое подключение VPN", NotificationManager.IMPORTANCE_LOW))
        val content = PendingIntent.getActivity(this, 31827, tileScreen(this, false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_qs_lunaris)
            .setContentTitle("Lunaris VPN")
            .setContentText(if (connect) "Готовим подключение…" else "Завершаем подключение…")
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false).setContentIntent(content)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (Build.VERSION.SDK_INT >= 31) note.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
        startForeground(31827, note.build())
    }

    override fun onDestroy() {
        scope.cancel()
        AndroidHost.release(this)
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "lunaris-tile-control"
        private const val CONNECT = "dev.sever.client.quick.CONNECT"
        private const val DISCONNECT = "dev.sever.client.quick.DISCONNECT"
        private const val EXPECTED_SESSION = "tile_service_session"
        private const val CANCEL = "dev.sever.client.quick.CANCEL"
        /** Only called as the result of an unlocked SystemUI tile tap or consent to that tap. */
        fun submit(app: Context, wanted: TileAction, expectedSession: String? = null) {
            val command = when (wanted) {
                TileAction.Connect -> CONNECT
                TileAction.Disconnect -> DISCONNECT
                TileAction.Cancel -> CANCEL
                else -> return
            }
            app.startForegroundService(Intent(app, TileConnectionService::class.java).setAction(command)
                .putExtra(EXPECTED_SESSION, expectedSession))
        }
    }
}
