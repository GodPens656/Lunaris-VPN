package dev.sever.client

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun LiteConnectionScreen(
    model: LunarisModel, profile: JsonObject?, presentation: LiteConnectionPresentation,
    canToggle: Boolean, lake: Boolean, desktop: Boolean, animateWallpaper: Boolean, snackbars: SnackbarHostState,
    minimize: (() -> Unit)?, openAppearance: () -> Unit, onImport: () -> Unit,
    openConnectionSettings: () -> Unit, onReport: () -> Unit, now: () -> Long, tileServerRequest: Int = 0,
) {
    val snapshot = model.snapshot
    val status = snapshot?.text("status")
    val phase = powerPhase(status)
    val animate = moonMotionEnabled()
    val light = moonLight(phase, animate)
    val retryStartup = snapshot == null && model.startupError != null
    var serversOpen by rememberSaveable { mutableStateOf(false) }
    var recoveryOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(status) { if (status != "error") recoveryOpen = false }
    val empty = snapshot?.array("profiles")?.isEmpty() == true
    val openServers = {
        if (empty) onImport() else serversOpen = true
    }
    var handledTileNavigation by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(tileServerRequest, snapshot != null) {
        if (tileServerRequest > 0 && tileServerRequest != handledTileNavigation && snapshot != null) {
            handledTileNavigation = tileServerRequest
            openServers()
        }
    }
    val backdrop = if (lake && LocalChrome.current.effect == GlassEffect.Full) rememberGlassBackdrop(18.dp) else null
    BoxWithConstraints(Modifier.fillMaxSize()) {
        LiteLandscape(maxWidth >= maxHeight * .82f, lake, light, animate && LocalLandmarkMotion.current,
            Modifier.matchParentSize().captureBackdrop(backdrop))
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val compact = maxHeight < 500.dp
            // At landscape phone heights a separate recovery card would consume the
            // moon's minimum 48dp touch target. Keep the primary controls in place.
            val compactRecovery = maxHeight < 350.dp && maxWidth >= 400.dp
            if (LocalNewYear.current.enabled) {
                NewYearDecor(Modifier.matchParentSize().padding(top = if (compact) 50.dp else 64.dp),
                    garland = !compact, shallow = maxHeight < 680.dp)
            } else if (lake && animateWallpaper && animate) LiteComets()
            val bottomInset = if (compact) 6.dp else if (maxHeight < 660.dp) 16.dp else 28.dp
            val inline = compact && maxWidth >= 500.dp
            val inset = if (maxWidth < 360.dp || compact) 12.dp else 20.dp
            Column(Modifier.fillMaxSize().padding(horizontal = inset),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(if (compact) 2.dp else 16.dp))
                LiteHeader(model, minimize, openAppearance, openConnectionSettings, desktop)
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val room = maxHeight
                    val short = room < 230.dp
                    val gap = (room * .09f).coerceIn(2.dp, 72.dp)
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(if (short) 2.dp else gap))
                        LiteStatus(presentation, phase, snapshot, short)
                        Spacer(Modifier.height(if (short) 0.dp else gap * .5f))
                        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                            val baseSize = minOf(room * .29f, maxWidth * .42f, maxHeight / 1.5f, 226.dp)
                                .coerceAtLeast(48.dp)
                            val size = if (desktop) (baseSize * .8f).coerceAtLeast(48.dp) else baseSize
                            val topPadding = baseSize * .22f + (baseSize - size) / 2
                            if (compactRecovery && status == "error") {
                                ChromeButton("Исправить", { recoveryOpen = true },
                                    Modifier.align(Alignment.TopStart).padding(top = topPadding)
                                        .widthIn(max = (maxWidth / 2 - size / 2 - 12.dp).coerceAtLeast(72.dp)),
                                    glyph = Glyph.Shield)
                            }
                            Box(Modifier.padding(top = topPadding)) {
                                LiteMoon(phase, presentation.caption, size, light, animate, canToggle || retryStartup) {
                                    if (retryStartup) model.retry() else {
                                        val leaving = status == "connected" || status == "connecting"
                                        model.toggleConnection(liteConnectionFailure(if (leaving) "disconnect_failed" else null))
                                    }
                                }
                            }
                        }
                    }
                }
                if (snapshot != null && status == "error" && !compactRecovery) {
                    ChromeSurface(Modifier.fillMaxWidth(), radius = 14.dp) {
                        Box(Modifier.padding(10.dp)) {
                            ConnectionRecoveryPanel(model, snapshot, onImport, openServers, openConnectionSettings, onReport, now,
                                showMessage = false)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                LiteServerPanel(model, profile, inline, backdrop, openServers)
                Spacer(Modifier.height(bottomInset))
            }
            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
    }
    val close = { serversOpen = false }
    ChromeDialogHost(Unit.takeIf { serversOpen && snapshot != null }, close) {
        if (snapshot != null) LiteServerDialog(model, snapshot, close, onImport)
    }
    val closeRecovery = { recoveryOpen = false }
    ChromeDialogHost(Unit.takeIf { recoveryOpen && status == "error" }, closeRecovery) {
        ChromeDialog("Восстановление подключения", Glyph.Shield, closeRecovery, "Закрыть", closeRecovery) {
            if (snapshot != null) ConnectionRecoveryPanel(model, snapshot,
                { closeRecovery(); onImport() }, { closeRecovery(); openServers() },
                { closeRecovery(); openConnectionSettings() }, { closeRecovery(); onReport() },
                now)
        }
    }
}

@Composable
private fun LiteHeader(model: LunarisModel, minimize: (() -> Unit)?, openAppearance: () -> Unit,
    openConnectionSettings: () -> Unit, desktop: Boolean) {
    val snapshot = model.snapshot
    val source = snapshot?.text("server_source")
    val subscriptions = snapshot?.objects("subscriptions").orEmpty().filter { it.text("kind") == "http" }
    val id = if (source == "all" && subscriptions.isNotEmpty()) "all"
        else subscriptions.find { it.text("id") == source }?.text("id")
    val updating = if (id == "all") model.subscriptionUpdates.isNotEmpty()
        else id != null && (id in model.subscriptionUpdates || "all" in model.subscriptionUpdates)
    val refreshLabel = when {
        updating && id == "all" -> "Обновляем подписки…"
        updating -> "Обновляем подписку…"
        id == "all" -> "Обновить все подписки"
        else -> "Обновить подписку"
    }
    @Composable
    fun Action(glyph: Glyph, label: String, enabled: Boolean = true, click: () -> Unit) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(Color(0x15FFFFFF))
            .border(1.dp, Color(0x2AFFFFFF), CircleShape).semantics { contentDescription = label }
            .chromeClick(enabled, Role.Button, click), contentAlignment = Alignment.Center) {
            LineIcon(glyph, 21.dp, Color.White.copy(alpha = if (enabled) 1f else .50f))
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val fontScale     = LocalDensity.current.fontScale
        val actions = if (minimize != null) 5 else 4
        val fullBrand = maxWidth >= (actions * 55 + 158 * fontScale).dp
        val compactBadge = maxWidth >= (actions * 55 + 40 * fontScale).dp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (fullBrand) {
                    FestiveIcon { LineIcon(Glyph.Moon, 27.dp, Color.White) }
                    Text("Lunaris", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp,
                        letterSpacing = (-.6).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (compactBadge) {
                    val badge = RoundedCornerShape(8.dp)
                    Text("Lite", Modifier.background(Color(0x22D4C7FF), badge).border(1.dp, Color(0x33FFFFFF), badge)
                        .padding(horizontal = 8.dp, vertical = 2.dp), color = Color(0xFFE2DEFF), fontSize = 12.sp,
                        lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IpButton(model, null, snapshot?.text("status") in listOf("connected", "disconnected", "error"), lite = true)
            Action(Glyph.Refresh, refreshLabel, id != null && !updating) {
                if (id != null) model.updateSubscription(id) {
                    model.notify(if (id == "all") "Подписки обновлены." else "Подписка обновлена.")
                }
            }
            Action(Glyph.Gear, "Настройки подключения", click = openConnectionSettings)
            if (minimize != null) Action(Glyph.Tray, "Свернуть в трей", click = minimize)
            Action(appearanceHeaderGlyph(desktop, lite = true), "Оформление", click = openAppearance)
        }
    }
}

@Composable
private fun LiteStatus(state: LiteConnectionPresentation, phase: PowerPhase, snapshot: JsonObject?, short: Boolean) {
    val dot = when {
        state.failure -> Color(0xFFFFADB3)
        phase.working -> Color(0xFFFFDD94)
        phase == PowerPhase.Online -> Color(0xFF69EBC1)
        else -> Color(0xFFC6C8DE)
    }
    val stable = state.stable
    val large = stable && !short
    Column(Modifier.widthIn(max = 490.dp).heightIn(min = if (short) 0.dp else 68.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(19.dp).background(dot.copy(alpha = .2f), CircleShape), contentAlignment = Alignment.Center) {
                Box(Modifier.size(9.dp).background(dot, CircleShape))
            }
            Text(state.caption, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White,
                fontSize = if (large) 28.sp else if (short) 14.sp else 17.sp,
                lineHeight = if (large) 36.sp else if (short) 18.sp else 23.sp,
                fontWeight = FontWeight.SemiBold, letterSpacing = if (large) (-.7).sp else 0.sp,
                textAlign = TextAlign.Center, maxLines = if (state.failure) 6 else 3, overflow = TextOverflow.Ellipsis)
        }
        if (stable && (!short || phase == PowerPhase.Online)) {
            val connected = phase == PowerPhase.Online
            val seconds = snapshot?.obj("stats")?.number("duration")?.toInt()?.coerceAtLeast(0) ?: 0
            val time = listOf(seconds / 3600, seconds % 3600 / 60, seconds % 60)
                .joinToString(":") { it.toString().padStart(2, '0') }
            Text(if (connected) time else "Нажмите, чтобы подключиться",
                Modifier.padding(top = if (short) 0.dp else 5.dp), color = Color(0xFFDFE2FF),
                fontSize = if (short) 12.sp else if (connected) 16.sp else 14.sp,
                lineHeight = if (short) 16.sp else 22.sp, letterSpacing = if (connected) 1.sp else 0.sp,
                textAlign = TextAlign.Center, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun LiteServerPanel(
    model: LunarisModel, profile: JsonObject?, inline: Boolean, backdrop: GlassBackdrop?, openServers: () -> Unit,
) {
    val snapshot = model.snapshot
    val auto = model.settings.flag("auto_server")
    val enabled = snapshot != null && !model.busy && !model.togglePending && !snapshot.flag("auto_selecting") &&
        snapshot.text("status") !in listOf("connecting", "disconnecting")
    val shape = RoundedCornerShape(25.dp)
    val pane = Modifier.widthIn(max = if (inline) 680.dp else 438.dp).fillMaxWidth().clip(shape)
    val glass = if (backdrop != null) pane.frostedBackdrop(backdrop) else pane
    val narrow = LocalDensity.current.fontScale > 1.1f
    @Composable
    fun Server(modifier: Modifier) {
        val name = profile?.text("name")
        val label = remember(name) { liteServerLabel(name) }
        val flag = label?.server?.flagAt(0)
        val subtitle = if (flag != null) label.server.drop(4).trimStart() else label?.server
        val title = label?.country ?: when {
            snapshot == null -> "Серверы"
            snapshot.array("profiles").isEmpty() -> "Добавить подписку"
            label == null -> "Выбрать сервер"
            else -> null
        }
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                .chromeClick(enabled, Role.Button, openServers).heightIn(min = 60.dp).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                if (flag != null) FlagThumbnail(flag, Modifier.size(32.dp, 22.dp).clip(RoundedCornerShape(5.dp)))
                else LineIcon(Glyph.Globe, 23.dp, Color(0xFFD8CCFF))
                Column(Modifier.weight(1f)) {
                    if (title != null) Text(title, color = Color.White,
                        fontSize = if (narrow) 14.sp else 16.sp, lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        ServerName(subtitle, if (title == null) Color.White else Color(0xFFCDCEE3),
                            if (title == null) 15.sp else 13.sp, FontWeight.Medium, maxLines = 1)
                    }
                }
                LineIcon(Glyph.Arrow, 16.dp, Color(0xFFC4BFDB))
            }
            LiteLatencyButton(snapshot, profile, model, Modifier.widthIn(max = 90.dp))
        }
    }
    @Composable
    fun Auto(modifier: Modifier) {
        Row(modifier.clip(RoundedCornerShape(14.dp)).chromeToggle(auto, Role.Switch, enabled) { checked ->
            if (checked && snapshot?.array("profiles")?.isNotEmpty() == true) model.command("select_auto_server")
            else model.save("auto_server", JsonPrimitive(checked))
        }.heightIn(min = 50.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LineIcon(Glyph.Speed, 18.dp, Color(0xFFCCBEFF))
            Text(if (inline) "Автовыбор" else "Автовыбор сервера", Modifier.weight(1f), color = Color(0xFFEBE8FF),
                fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
            val position by animateFloatAsState(if (auto) 1f else 0f,
                if (LocalScreenTransitions.current) tween(160) else snap(), label = "lite-auto")
            Box(Modifier.size(46.dp, 26.dp).background(
                lerp(Color(0xFF54546D), Color(0xFF9476FF), position), CircleShape).padding(3.dp)) {
                Box(Modifier.offset(x = 20.dp * position).size(20.dp).background(Color.White, CircleShape))
            }
        }
    }
    Column(glass.background(Brush.linearGradient(listOf(Color(0xDF292742), Color(0xEE12122D))))
        .border(1.dp, Color(0x46DDD6FF), shape).padding(horizontal = 10.dp, vertical = 7.dp)) {
        if (inline) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Server(Modifier.weight(1f))
                Auto(Modifier.width(198.dp))
            }
        } else {
            Server(Modifier.fillMaxWidth())
            HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), color = Color(0x21FFFFFF))
            Auto(Modifier.fillMaxWidth())
        }
        snapshot?.let { concordSpiderXDisclosure(it, model.selectedCoreForDisclosure()) }?.let {
            HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), color = Color(0x21FFFFFF))
            Text(it, Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                color = Color(0xFFDFE2FF), fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}
