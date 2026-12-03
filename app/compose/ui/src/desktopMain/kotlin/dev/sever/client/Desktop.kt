package dev.sever.client

import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import dev.sever.client.resources.Res
import dev.sever.client.resources.lunaris_brand
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import org.jetbrains.compose.resources.painterResource

fun main() {
    val bundled = System.getProperty("compose.application.resources.dir")
        ?: System.getenv("LUNARIS_COMPOSE_RESOURCES")
    if (bundled != null) {
        System.setProperty("lunaris.native.library", File(bundled, "lunaris_backend.dll").absolutePath)
    }
    if (NativeEngine.runBackgroundCommand()) return
    val directory = File(NativeEngine.desktopDataDirectory())
    val assets = File(bundled.orEmpty(), "assets")
    val client = NativeEngine.client(directory.absolutePath, assets.absolutePath)

    application {
        val appIcon = painterResource(Res.drawable.lunaris_brand)
        val scope = rememberCoroutineScope()
        val windowState = rememberWindowState(width = 1080.dp, height = 790.dp)
        var visible by remember { mutableStateOf(true) }
        var minimizeToTray by remember { mutableStateOf(true) }
        var closeToTray by remember { mutableStateOf(true) }
        var openSettings by remember { mutableIntStateOf(0) }
        var exiting by remember { mutableStateOf(false) }
        val traySupported = remember { SystemTray.isSupported() }
        val appearance = File(directory, "compose-appearance.json")
        val platform = remember {
            object : AppPlatform {
                override val desktop = true
                override fun readAppearance() = runCatching { appearance.readText() }.getOrNull()
                override fun saveAppearance(value: String) {
                    runCatching { appearance.parentFile.mkdirs(); appearance.writeText(value) }
                }
                override fun copySubscriptionLink(link: String) {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(link), null)
                }
                override fun dateTime(epochSeconds: Double): String = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
                    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(epochSeconds.toLong()))
                override fun minimize() { if (traySupported) visible = false }
                override fun reveal() { visible = true; windowState.isMinimized = false }
                override fun windowPreferences(minimize: Boolean, close: Boolean) {
                    minimizeToTray = minimize
                    closeToTray = close
                }
            }
        }
        val quit: () -> Unit = {
            if (!exiting) {
                exiting = true
                scope.launch {
                    runCatching { client.request("shutdown") }
                    exitApplication()
                }
            }
        }
        val trayState = rememberTrayState()
        fun launch(method: String, args: JsonObject = json()) {
            scope.launch {
                runCatching { client.request(method, args) }.onFailure { error ->
                    val message = error.message ?: "Не удалось выполнить операцию"
                    trayState.sendNotification(Notification("Lunaris client", message, Notification.Type.Error))
                }
            }
        }
        LaunchedEffect(windowState.isMinimized, minimizeToTray) {
            if (windowState.isMinimized && minimizeToTray && traySupported) visible = false
        }
        if (traySupported) Tray(appIcon, state = trayState, tooltip = "Lunaris client",
            onAction = platform::reveal, menu = {
                Item("Открыть", onClick = platform::reveal)
                Separator()
                Item("Подключить", onClick = { launch("connect") })
                Item("Отключить", onClick = { launch("disconnect") })
                Item("Проверить задержку", onClick = { launch("measure", json("selected" to kotlinx.serialization.json.JsonPrimitive(true))) })
                Item("Обновить подписки", onClick = { launch("update_all") })
                Item("Настройки", onClick = { platform.reveal(); openSettings++ })
                Separator()
                Item("Выход", onClick = quit)
            })
        Window(
            onCloseRequest = { if (closeToTray && traySupported) visible = false else quit() },
            state = windowState, visible = visible, title = "Lunaris client", icon = appIcon
        ) {
            LunarisApp(client, platform, System::currentTimeMillis, openSettings, visible && !windowState.isMinimized)
        }
    }
}
