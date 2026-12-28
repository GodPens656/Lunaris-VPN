package dev.sever.client

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import dev.sever.vpn.NativeBridge
import java.io.File
import java.util.Date

class MainActivity : ComponentActivity() {
    private lateinit var bridge: NativeBridge
    private var wallpaperVisible by mutableStateOf(false)
    private var tileServerRequest by mutableStateOf(0)

    // Exported navigation is deliberately passive: it cannot connect, stop the VPN or alter settings.
    private fun takeTileNavigation(source: Intent?) {
        if (source?.action == android.service.quicksettings.TileService.ACTION_QS_TILE_PREFERENCES) {
            tileServerRequest++
            source.action = null
        }
    }
    private lateinit var importQr: ImportQrActions

    private fun processShare(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND || source.type != "text/plain") return
        val candidate = runCatching { source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
        val accepted = candidate?.let(::supportedImportShare)
        if (accepted != null) bridge.enqueueSharedImport(accepted)
        source.removeExtra(Intent.EXTRA_TEXT) // do not duplicate on Activity re-creation
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tileServerRequest = savedInstanceState?.getInt("tile_server_navigation") ?: 0
        enableEdgeToEdge()
        importQr = ImportQrActions(this)
        bridge = AndroidHost.forActivity(this)
        takeTileNavigation(intent)
        processShare(intent)
        val client = AndroidHost.client(this)
        val appearance = getSharedPreferences("compose-appearance", MODE_PRIVATE)
        val platform = object : AppPlatform {
            override val desktop = false
            override val mobileVpnControls: MobileVpnControls = AndroidMobileVpnControls(this@MainActivity)
            override fun readAppearance() = appearance.getString("settings", null)
            override fun saveAppearance(value: String) { appearance.edit().putString("settings", value).apply() }
            override suspend fun storeAppearanceDefaults(value: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                check(appearance.edit().putString("settings", value).commit())
            }
            override fun readImportClipboard(): String? = runCatching {
                getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
            }.getOrNull()
            override val canReadImportQr = true
            override val canCaptureImportQr = true
            override fun readImportQr(camera: Boolean, result: (String?) -> Unit) = importQr.request(camera, result)
            override fun copySubscriptionLink(link: String) {
                val clip = ClipData.newPlainText("Ссылка подписки", link)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }
            override fun dateTime(epochSeconds: Double): String {
                val date = Date((epochSeconds * 1000).toLong())
                return DateFormat.getDateFormat(this@MainActivity).format(date) + " " +
                    DateFormat.getTimeFormat(this@MainActivity).format(date)
            }
        }
        val tutorial = ViewModelProvider(this)[TutorialViewModel::class.java].session
        setContentView(ComposeView(this).apply {
            setContent {
                WithAtlasPacks(File(noBackupFilesDir, "panoramas")) {
                    LunarisApp(client, platform, System::currentTimeMillis, animateWallpaper = wallpaperVisible,
                        tutorial = tutorial.takeIf { wallpaperVisible }, tileServerRequest = tileServerRequest,
                        liteSystemBars = {
                            DisposableEffect(window) {
                                val bars = WindowCompat.getInsetsController(window, window.decorView)
                                val status = bars.isAppearanceLightStatusBars
                                val navigation = bars.isAppearanceLightNavigationBars
                                bars.isAppearanceLightStatusBars = false
                                bars.isAppearanceLightNavigationBars = false
                                onDispose {
                                    bars.isAppearanceLightStatusBars = status
                                    bars.isAppearanceLightNavigationBars = navigation
                                }
                            }
                        })
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        bridge.attachActivity(this)
        wallpaperVisible = true
    }

    override fun onStop() {
        wallpaperVisible = false
        bridge.detachActivity(this)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tile_server_navigation", tileServerRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeTileNavigation(intent)
        bridge.acceptIntent(intent)
        processShare(intent)
    }

    override fun onDestroy() {
        if (::importQr.isInitialized) importQr.close()
        bridge.detachActivity(this)
        AndroidHost.release(this)
        super.onDestroy()
    }
}
