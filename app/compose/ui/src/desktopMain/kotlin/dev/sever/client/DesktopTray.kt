package dev.sever.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import javax.swing.SwingUtilities
import kotlinx.serialization.json.JsonObject

internal class DesktopTrayController {
    internal var trayIcon by mutableStateOf<TrayIcon?>(null)

    fun notify(title: String, message: String, error: Boolean = false) {
        val icon = trayIcon ?: return
        val type = if (error) TrayIcon.MessageType.ERROR else TrayIcon.MessageType.INFO
        SwingUtilities.invokeLater {
            runCatching { icon.displayMessage(title, message, type) }
        }
    }

    fun setTooltip(tooltip: String) {
        val icon = trayIcon ?: return
        SwingUtilities.invokeLater {
            runCatching { icon.toolTip = tooltip }
        }
    }
}

private data class TrayMenuAnchor(
    val x: Int,
    val y: Int,
    val openedAtMillis: Long = System.currentTimeMillis(),
)

private data class TrayStatus(
    val code: String = "disconnected",
    val serverName: String? = null,
    val hasProfiles: Boolean = false,
    val hasSubscriptions: Boolean = false,
    val hasSelected: Boolean = false,
    val measuring: Boolean = false,
) {
    val active: Boolean get() = code == "connected" || code == "connecting" || code == "disconnecting"
    val label: String
        get() = when (code) {
            "connected" -> "Подключено"
            "connecting" -> "Подключается…"
            "disconnecting" -> "Отключается…"
            "error" -> "Ошибка подключения"
            else -> "Отключено"
        }
}

@Composable
internal fun DesktopTray(
    icon: Painter,
    controller: DesktopTrayController,
    readAppearance: () -> String?,
    fetchSnapshot: suspend () -> JsonObject?,
    onOpen: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onMeasure: () -> Unit,
    onUpdateSubscriptions: () -> Unit,
    onSettings: () -> Unit,
    onQuit: () -> Unit,
) {
    var anchor by remember { mutableStateOf<TrayMenuAnchor?>(null) }
    var status by remember { mutableStateOf(TrayStatus()) }
    var appearanceRaw by remember { mutableStateOf<String?>(null) }
    var menuHeight by remember { mutableStateOf(346.dp) }

    val openAction by rememberUpdatedState(onOpen)

    DisposableEffect(icon) {
        val tray = runCatching { SystemTray.getSystemTray() }.getOrNull()
        val awtImage = icon.toAwtImage(Density(2f), LayoutDirection.Ltr, Size(64f, 64f))
        val trayIcon = TrayIcon(awtImage, "Lunaris client").apply {
            isImageAutoSize = true
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        anchor = null
                        openAction()
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (e.isPopupTrigger || SwingUtilities.isRightMouseButton(e)) {
                        anchor = TrayMenuAnchor(e.xOnScreen, e.yOnScreen)
                    }
                }

                override fun mousePressed(e: MouseEvent) {
                    if (e.isPopupTrigger) {
                        anchor = TrayMenuAnchor(e.xOnScreen, e.yOnScreen)
                    }
                }
            })
        }
        // Hiding the only window is safe only after the icon was actually installed.
        controller.trayIcon = tray?.let { systemTray -> runCatching { systemTray.add(trayIcon); trayIcon }.getOrNull() }
        onDispose {
            controller.trayIcon = null
            runCatching { tray?.remove(trayIcon) }
        }
    }

    LaunchedEffect(anchor) {
        if (anchor != null) {
            appearanceRaw = readAppearance()
            val snap = runCatching { fetchSnapshot() }.getOrNull()
            if (snap != null) {
                status = parseTrayStatus(snap)
                controller.setTooltip("Lunaris client · ${status.label}")
            }
        }
    }

    val currentAnchor = anchor ?: return
    val look = resolveTrayChrome(appearanceRaw, isSystemInDarkTheme())
    val menuWidth = 248.dp
    val position = remember(currentAnchor, menuHeight) {
        computeTrayMenuPosition(
            clickX = currentAnchor.x,
            clickY = currentAnchor.y,
            widthPx = menuWidth.value.toInt(),
            heightPx = menuHeight.value.toInt(),
        )
    }
    val popupState = rememberWindowState(
        position = WindowPosition(position.first.dp, position.second.dp),
        size = DpSize(menuWidth, menuHeight),
    )
    LaunchedEffect(position, menuHeight) {
        popupState.position = WindowPosition(position.first.dp, position.second.dp)
        popupState.size = DpSize(menuWidth, menuHeight)
    }

    fun dismiss() {
        anchor = null
    }

    Window(
        onCloseRequest = ::dismiss,
        state = popupState,
        title = "Lunaris",
        undecorated = true,
        transparent = true,
        resizable = false,
        alwaysOnTop = true,
        focusable = true,
        onPreviewKeyEvent = { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                dismiss()
                true
            } else {
                false
            }
        },
    ) {
        DisposableEffect(window, currentAnchor) {
            runCatching { window.type = java.awt.Window.Type.UTILITY }
            val listener = object : WindowFocusListener {
                override fun windowGainedFocus(e: WindowEvent?) = Unit
                override fun windowLostFocus(e: WindowEvent?) {
                    if (System.currentTimeMillis() - currentAnchor.openedAtMillis > 160L) {
                        SwingUtilities.invokeLater { dismiss() }
                    }
                }
            }
            window.addWindowFocusListener(listener)
            SwingUtilities.invokeLater {
                runCatching {
                    window.toFront()
                    window.requestFocus()
                }
            }
            onDispose {
                window.removeWindowFocusListener(listener)
            }
        }

        CompositionLocalProvider(LocalChrome provides look) {
            MaterialTheme(colorScheme = look.scheme()) {
                val density = LocalDensity.current
                TrayMenuCard(
                    icon = icon,
                    look = look,
                    status = status,
                    modifier = Modifier
                        .wrapContentHeight(align = Alignment.Top, unbounded = true)
                        .onSizeChanged { menuHeight = with(density) { it.height.toDp() } },
                    onOpen = { dismiss(); onOpen() },
                    onConnect = { dismiss(); onConnect() },
                    onDisconnect = { dismiss(); onDisconnect() },
                    onMeasure = { dismiss(); onMeasure() },
                    onUpdateSubscriptions = { dismiss(); onUpdateSubscriptions() },
                    onSettings = { dismiss(); onSettings() },
                    onQuit = { dismiss(); onQuit() },
                )
            }
        }
    }
}

@Composable
private fun TrayMenuCard(
    icon: Painter,
    look: Chrome,
    status: TrayStatus,
    modifier: Modifier,
    onOpen: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onMeasure: () -> Unit,
    onUpdateSubscriptions: () -> Unit,
    onSettings: () -> Unit,
    onQuit: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val surfaceColor = when {
        look.dark && look.theme == "amoled" -> Color(0xF50B0F0E)
        look.dark && look.violet -> Color(0xF5181B2C)
        look.dark -> Color(0xF513201C)
        look.violet -> Color(0xF8F5F6FF)
        else -> Color(0xF8F7FAF8)
    }
    val borderColor = when {
        look.dark && look.violet -> Color(0x47BFC0ED)
        look.dark -> Color(0x406A8E80)
        else -> Color(0x2E3A4A66)
    }
    val topSheen = Brush.verticalGradient(
        listOf(
            if (look.dark) look.accent.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.65f),
            Color.Transparent,
        ),
    )
    val statusColor = when (status.code) {
        "connected" -> if (look.dark) Color(0xFF5CE1B2) else Color(0xFF148A63)
        "connecting", "disconnecting" -> if (look.dark) Color(0xFFFFCA6B) else Color(0xFFC47A10)
        "error" -> if (look.dark) Color(0xFFFF7B89) else Color(0xFFC93B4B)
        else -> look.muted
    }
    val dividerColor = if (look.dark) Color(0x26FFFFFF) else Color(0x18000000)
    val dangerColor = if (look.dark) Color(0xFFFF7B89) else Color(0xFFC93B4B)

    Box(
        modifier
            .fillMaxWidth()
            .padding(6.dp)
            .clip(shape)
            .background(surfaceColor)
            .background(topSheen)
            .border(1.dp, borderColor, shape)
            .padding(vertical = 8.dp, horizontal = 8.dp),
    ) {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // Header with brand icon & live connection status
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Image(
                    painter = icon,
                    contentDescription = null,
                    modifier = Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Lunaris",
                            color = look.ink,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                        Text(
                            text = status.label,
                            color = statusColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!status.serverName.isNullOrBlank()) {
                        ServerName(
                            name = status.serverName,
                            color = look.muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }

            TrayDivider(dividerColor)

            TrayMenuItem(
                label = "Открыть",
                look = look,
                icon = { LineIcon(Glyph.Shield, 16.dp, it) },
                onClick = onOpen,
            )

            TrayDivider(dividerColor)

            TrayMenuItem(
                label = "Подключить",
                look = look,
                enabled = !status.active && (status.hasSelected || !status.hasProfiles),
                iconTint = if (look.dark) Color(0xFF5CE1B2) else Color(0xFF148A63),
                icon = { LineIcon(Glyph.Power, 16.dp, it) },
                onClick = onConnect,
            )
            TrayMenuItem(
                label = "Отключить",
                look = look,
                enabled = status.active && status.code != "disconnecting",
                iconTint = if (look.dark) Color(0xFFFFCA6B) else Color(0xFFC47A10),
                icon = { LineIcon(Glyph.Power, 16.dp, it) },
                onClick = onDisconnect,
            )
            TrayMenuItem(
                label = if (status.measuring) "Проверка задержки…" else "Проверить задержку",
                look = look,
                enabled = !status.measuring,
                icon = { LineIcon(Glyph.Speed, 16.dp, it) },
                onClick = onMeasure,
            )
            TrayMenuItem(
                label = "Обновить подписки",
                look = look,
                icon = { LineIcon(Glyph.Refresh, 16.dp, it) },
                onClick = onUpdateSubscriptions,
            )
            TrayMenuItem(
                label = "Настройки",
                look = look,
                icon = { LineIcon(Glyph.Settings, 16.dp, it) },
                onClick = onSettings,
            )

            TrayDivider(dividerColor)

            TrayMenuItem(
                label = "Выход",
                look = look,
                labelTint = dangerColor,
                iconTint = dangerColor,
                hoverFill = dangerColor.copy(alpha = if (look.dark) 0.16f else 0.11f),
                icon = { ExitGlyphIcon(16.dp, it) },
                onClick = onQuit,
            )
        }
    }
}

@Composable
private fun TrayDivider(color: Color) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .height(1.dp)
            .background(color),
    )
}

@Composable
private fun TrayMenuItem(
    label: String,
    look: Chrome,
    enabled: Boolean = true,
    labelTint: Color? = null,
    iconTint: Color? = null,
    hoverFill: Color? = null,
    icon: @Composable (Color) -> Unit,
    onClick: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val defaultHover = if (look.dark) {
        look.accent.copy(alpha = 0.22f)
    } else {
        look.accent.copy(alpha = 0.12f)
    }
    val bg by animateColorAsState(
        targetValue = if (hovered && enabled) (hoverFill ?: defaultHover) else Color.Transparent,
        animationSpec = tween(110),
    )
    val contentAlpha = if (enabled) 1f else 0.40f
    val textColor = (labelTint ?: look.ink).copy(alpha = contentAlpha)
    val glyphColor = (iconTint ?: if (hovered && enabled) look.accentInk else look.muted).copy(alpha = contentAlpha)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .clickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        icon(glyphColor)
        Text(
            text = label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ExitGlyphIcon(size: Dp, color: Color) {
    val paths = remember {
        listOf(
            "M10 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h4",
            "M15 16l4-4-4-4",
            "M19 12H9",
        ).map { PathParser().parsePathString(it).toPath() }
    }
    val stroke = Stroke(1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    Canvas(Modifier.size(size)) {
        val factor = this.size.minDimension / 24f
        scale(factor, factor, Offset.Zero) {
            paths.forEach { drawPath(it, color, style = stroke) }
        }
    }
}

private fun parseTrayStatus(snapshot: JsonObject): TrayStatus {
    val code = snapshot.text("status") ?: "disconnected"
    val selectedKey = snapshot.text("selected")
    val profiles = snapshot.objects("profiles")
    val selectedName = selectedKey?.let { key ->
        profiles.firstOrNull { it.text("key") == key }?.text("name")
    }
    return TrayStatus(
        code = code,
        serverName = selectedName,
        hasProfiles = profiles.isNotEmpty(),
        hasSubscriptions = snapshot.objects("subscriptions").isNotEmpty(),
        hasSelected = !selectedKey.isNullOrBlank(),
        measuring = snapshot.flag("measuring"),
    )
}

private fun resolveTrayChrome(rawAppearance: String?, systemDark: Boolean): Chrome {
    val appearance = Appearance.decode(rawAppearance)
    val theme = appearance.theme
    val scheme = appearance.scheme
    // Default to dark theme on Windows tray when scheme is "system" or "dark".
    val dark = when {
        theme == "amoled" -> true
        scheme == "light" -> false
        scheme == "dark" -> true
        else -> systemDark || isWindowsSystemDark()
    }
    val accentHex = appearance.accent.trim()
    val parsedAccent = parseHexColor(accentHex)
    val defaultAccent = when {
        theme == "glass" && dark -> Color(0xFF9A8CFF)
        theme == "glass" -> Color(0xFF5941B2)
        dark -> Color(0xFF57C9A0)
        else -> Color(0xFF1C7C62)
    }
    return Chrome(
        theme = theme,
        dark = dark,
        accent = parsedAccent ?: defaultAccent,
        effect = if (theme == "simple") GlassEffect.Off else GlassEffect.Light,
    )
}

private fun parseHexColor(hex: String): Color? {
    val clean = hex.removePrefix("#")
    if (clean.length != 6) return null
    val rgb = clean.toLongOrNull(16) ?: return null
    return Color((0xFF000000L or rgb).toInt())
}

private fun isWindowsSystemDark(): Boolean {
    // Windows taskbar & tray use dark mode by default on modern Windows 10/11 when SystemUsesLightTheme=0.
    // Querying without spawning a process isn't available in pure JVM; default to dark for sleek tray UI.
    return true
}

private fun computeTrayMenuPosition(
    clickX: Int,
    clickY: Int,
    widthPx: Int,
    heightPx: Int,
): Pair<Int, Int> {
    val ge = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment() }.getOrNull()
    val config = ge?.screenDevices
        ?.map { it.defaultConfiguration }
        ?.firstOrNull { it.bounds.contains(clickX, clickY) }
        ?: ge?.defaultScreenDevice?.defaultConfiguration

    if (config == null) {
        return Pair((clickX - widthPx / 2).coerceAtLeast(8), (clickY - heightPx - 8).coerceAtLeast(8))
    }
    val bounds = config.bounds
    val insets = runCatching { Toolkit.getDefaultToolkit().getScreenInsets(config) }.getOrNull()
    val left = bounds.x + (insets?.left ?: 0) + 8
    val top = bounds.y + (insets?.top ?: 0) + 8
    val right = bounds.x + bounds.width - (insets?.right ?: 0) - 8
    val bottom = bounds.y + bounds.height - (insets?.bottom ?: 0) - 8

    val preferredX = clickX - widthPx / 2
    val preferredY = if (clickY - heightPx - 10 >= top) {
        clickY - heightPx - 10
    } else {
        clickY + 10
    }
    val x = preferredX.coerceIn(left, (right - widthPx).coerceAtLeast(left))
    val y = preferredY.coerceIn(top, (bottom - heightPx).coerceAtLeast(top))
    return Pair(x, y)
}
