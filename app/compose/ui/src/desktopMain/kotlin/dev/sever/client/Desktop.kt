package dev.sever.client

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.jetbrains.compose.resources.painterResource

fun main() {
    val bundled = System.getProperty("compose.application.resources.dir")
        ?: System.getenv("LUNARIS_COMPOSE_RESOURCES")
    if (bundled != null) {
        System.setProperty("lunaris.native.library", File(bundled, "lunaris_backend.dll").absolutePath)
    }
    if (NativeEngine.runBackgroundCommand()) return
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val activation = if (windows) WindowsWindow.claimInstance() else -1
    if (activation == 0) return
    val directory = File(NativeEngine.desktopDataDirectory())
    val tutorial = desktopTutorial(directory)
    val assets = File(bundled.orEmpty(), "assets")
    val client = NativeEngine.client(directory.absolutePath, assets.absolutePath)

    application {
        val appIcon = painterResource(Res.drawable.lunaris_brand)
        val scope = rememberCoroutineScope()
        val windowState = rememberWindowState(width = 1080.dp, height = 790.dp)
        var visible by remember { mutableStateOf(true) }
        var bringToFront by remember { mutableStateOf(false) }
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
                override fun reveal() {
                    if (exiting) return
                    windowState.isMinimized = false
                    visible = true
                    bringToFront = true
                }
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
        val trayController = remember { DesktopTrayController() }
        fun launch(method: String, args: JsonObject = json()) {
            scope.launch {
                runCatching { client.request(method, args) }.onFailure { error ->
                    val message = error.message ?: "Не удалось выполнить операцию"
                    trayController.notify("Lunaris client", message, error = true)
                }
            }
        }
        LaunchedEffect(windowState.isMinimized, minimizeToTray) {
            if (windowState.isMinimized && minimizeToTray && traySupported) visible = false
        }
        if (activation > 0) {
            LaunchedEffect(platform) {
                while (isActive) {
                    if (withContext(Dispatchers.IO) { WindowsWindow.waitForActivation() }) platform.reveal()
                }
            }
        }
        if (traySupported) DesktopTray(
            icon = appIcon,
            controller = trayController,
            readAppearance = platform::readAppearance,
            fetchSnapshot = { client.request("snapshot") as? JsonObject },
            onOpen = platform::reveal,
            onConnect = { launch("connect") },
            onDisconnect = { launch("disconnect") },
            onMeasure = { launch("measure", json("selected" to kotlinx.serialization.json.JsonPrimitive(true))) },
            onUpdateSubscriptions = { launch("update_all") },
            onSettings = { platform.reveal(); openSettings++ },
            onQuit = quit,
        )
        Window(
            onCloseRequest = { if (closeToTray && traySupported) visible = false else quit() },
            state = windowState, visible = visible, title = "Lunaris client", icon = appIcon
        ) {
            val frame = if (windows) rememberWindowsFrame(window) else 0L
            LaunchedEffect(window, frame, visible, bringToFront) {
                if (visible && bringToFront && (!windows || frame != 0L)) {
                    while (!window.isShowing || window.isMinimized) delay(16)
                    window.toFront()
                    if (windows) WindowsWindow.foreground(frame)
                    bringToFront = false
                }
            }
            WithAtlasPacks(File(directory, "panoramas")) {
                LunarisApp(
                    client, platform, System::currentTimeMillis, openSettings, visible && !windowState.isMinimized,
                    tutorial = tutorial.takeIf { visible && !windowState.isMinimized },
                ) { dark, background, foreground ->
                    LaunchedEffect(frame, dark, background, foreground) {
                        if (frame != 0L) WindowsWindow.style(frame, dark, background.toArgb(), foreground.toArgb())
                    }
                }
            }
        }
    }
}
