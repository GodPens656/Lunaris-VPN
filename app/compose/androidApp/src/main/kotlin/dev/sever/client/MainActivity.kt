package dev.sever.client

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import dev.sever.vpn.NativeBridge
import org.json.JSONObject
import java.io.File
import java.util.Date

class MainActivity : ComponentActivity() {
    private lateinit var bridge: NativeBridge
    private var wallpaperVisible by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        bridge = NativeBridge(this)
        AndroidHost.attach(bridge)
        val candidates = listOf(File(filesDir, "sever"), File(filesDir.parentFile, "app_flutter/sever"),
            File(filesDir, "flet/sever"))
        val directory = candidates.firstOrNull { File(it, "state.enc").isFile } ?: candidates.first()
        val client = NativeEngine.client(directory.absolutePath, bridge = AndroidHost)
        val appearance = getSharedPreferences("compose-appearance", MODE_PRIVATE)
        val platform = object : AppPlatform {
            override val desktop = false
            override fun readAppearance() = appearance.getString("settings", null)
            override fun saveAppearance(value: String) { appearance.edit().putString("settings", value).apply() }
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
                        tutorial = tutorial.takeIf { wallpaperVisible })
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        wallpaperVisible = true
    }

    override fun onStop() {
        wallpaperVisible = false
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bridge.acceptIntent(intent)
    }

    override fun onDestroy() {
        AndroidHost.detach(bridge)
        bridge.close()
        super.onDestroy()
    }
}

// The Rust engine can outlive an Activity while the foreground VPN continues.
object AndroidHost {
    @Volatile private var bridge: NativeBridge? = null
    fun attach(value: NativeBridge) { bridge = value }
    fun detach(value: NativeBridge) { if (bridge === value) bridge = null }

    fun call(method: String, arguments: String): String {
        check(Looper.myLooper() != Looper.getMainLooper())
        return bridge?.call(method, arguments)
            ?: JSONObject().put("error", "Откройте интерфейс Lunaris client.").toString()
    }
}
