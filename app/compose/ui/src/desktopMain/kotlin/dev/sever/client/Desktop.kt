package dev.sever.client

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.awt.SystemTray
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

private object LunarisIcon : Painter() {
    override val intrinsicSize: Size = Size(64f, 64f)
    override fun DrawScope.onDraw() {
        val scale = size.minDimension
        drawCircle(Color(0xFF46347D), scale / 2)
        drawCircle(Color(0xFFE8DDFF), scale * 0.28f)
        drawCircle(Color(0xFF46347D), scale * 0.24f, Offset(size.width * 0.58f, size.height * 0.42f))
        val star = Path().apply {
            moveTo(scale * 0.65f, scale * 0.22f)
            lineTo(scale * 0.69f, scale * 0.30f)
            lineTo(scale * 0.77f, scale * 0.34f)
            lineTo(scale * 0.69f, scale * 0.37f)
            lineTo(scale * 0.65f, scale * 0.45f)
            lineTo(scale * 0.61f, scale * 0.37f)
            lineTo(scale * 0.53f, scale * 0.34f)
            lineTo(scale * 0.61f, scale * 0.30f)
            close()
        }
        drawPath(star, Color(0xFFE8DDFF))
    }
}

fun main() {
    val bundled = System.getProperty("compose.application.resources.dir")
        ?: System.getenv("LUNARIS_COMPOSE_RESOURCES")
    if (bundled != null) {
        System.setProperty("lunaris.native.library", File(bundled, "lunaris_backend.dll").absolutePath)
    }
    if (NativeEngine.runBackgroundCommand()) return
    val directory = File(System.getenv("LUNARIS_DATA_DIR") ?: File(System.getenv("LOCALAPPDATA"), "SeverVPN").path)
    val assets = File(bundled.orEmpty(), "assets")
    val client = NativeEngine.client(directory.absolutePath, assets.absolutePath)

    application {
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
        if (traySupported) Tray(LunarisIcon, state = trayState, tooltip = "Lunaris client",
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
            state = windowState, visible = visible, title = "Lunaris client", icon = LunarisIcon
        ) {
            LunarisApp(client, platform, System::currentTimeMillis, openSettings, visible && !windowState.isMinimized)
        }
    }
}
