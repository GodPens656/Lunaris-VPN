package dev.sever.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun ConnectionCard(
    model: LunarisModel, state: JsonObject, profile: JsonObject?, desktop: Boolean, canToggle: Boolean,
    hall: HallScene?, onServers: () -> Unit, onImport: () -> Unit,
) {
    val look = LocalChrome.current
    val status = state.text("status")
    val choosing = state.flag("auto_selecting")
    val empty = state.array("profiles").isEmpty()
    val caption = statusLabels[status] ?: "Отключено"
    val atlas = rememberAtlasScene(hall?.landmark, hall?.pixelMode == true)
    // Show normal connection status/controls on the bundled hall until verified art is visible.
    val visibleHall = if (hall?.landmark != null && atlas.art == null) hall.copy(landmark = null, flag = null) else hall
    val docked = visibleHall?.nature != null || dockPower(visibleHall?.landmark?.region)
    val desktopScene = desktop && docked
    val backdrop = if (desktopScene) rememberGlassBackdrop(12.dp) else null
    val showStats = !empty || status == "connected"
    val stats: @Composable () -> Unit = {
        SessionStats(state.obj("stats"), profile?.text("protocol") == "zapret2")
    }
    var sitesOpen by rememberSaveable { mutableStateOf(false) }
    val controls: @Composable (GlassBackdrop?) -> Unit = { glass ->
        ServerShortcut(profile, choosing, empty, model.settings.flag("auto_server"), onServers, onImport, glass)
        DiagnosticButtons(model, state, profile, sitesOpen, glass) {
            sitesOpen = !sitesOpen
            if (sitesOpen && desktop) model.checkSite()
        }
    }
    val compactControls: @Composable (GlassBackdrop?) -> Unit = { glass ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { controls(glass) }
    }
    ChromeSurface(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val bannerWidth = maxWidth
            val compact = maxWidth < (if (hall == null || desktopScene) 480.dp else 700.dp) * LocalDensity.current.fontScale
            val landmark = visibleHall?.landmark != null
            // Stacked controls need their own space below a narrow 16:9 picture.
            val overlayStats = desktopScene && !(landmark && compact)
            val statusWidth = if (compact && hall != null) maxWidth * 0.65f else maxWidth
            val statusLabel: @Composable () -> Unit = {
                Row(Modifier.widthIn(max = statusWidth).semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val tone = connectionTone(status)
                    Box(Modifier.size(19.dp).background(tone.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(10.dp).background(tone, CircleShape))
                    }
                    val titleSize = if (docked) 16.sp else if (compact) 22.sp else 28.sp
                    BasicText(caption, style = LocalTextStyle.current.copy(
                        color = LocalContentColor.current, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.6).sp,
                        fontSize = titleSize, lineHeight = if (docked) 21.sp else if (compact) 26.sp else 32.sp),
                        autoSize = if (hall != null) TextAutoSize.StepBased(12.sp, titleSize) else null,
                        maxLines = if (hall != null) 1 else Int.MAX_VALUE)
                }
            }
            val power: @Composable () -> Unit = {
                PowerOrb(status, canToggle, model::toggleConnection,
                    size = if (compact) 102.dp else (maxWidth / 5).coerceIn(108.dp, 136.dp), caption = caption)
            }
            Column(Modifier.fillMaxWidth()) {
                ConnectionBanner(look, compact, visibleHall, backdrop, atlas.art) {
                    if (docked) {
                        // Statistics share the 16:9 frame on desktop. Reserve their
                        // measured height first and dock the power button just above them.
                        val controlArea = if (landmark) Modifier.weight(1f) else {
                            val height = if (compact) (bannerWidth * (204f / 384f)).coerceIn(165.dp, 238.dp)
                                else (bannerWidth * (242f / 822f)).coerceIn(206.dp, 292.dp)
                            Modifier.heightIn(min = height)
                        }
                        val inset = if (compact) 14.dp else 20.dp
                        val diameter = if (compact) 62.dp else 72.dp
                        Box(controlArea.fillMaxWidth().testTag("panorama-controls")) {
                            if (!compact || powerPhase(status).needsBannerMessage) {
                                Column(Modifier.align(if (compact) Alignment.TopStart else Alignment.CenterStart)
                                    .padding(start = inset, end = diameter + inset * 2, top = inset, bottom = inset)
                                    .widthIn(max = 340.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (powerPhase(status).needsBannerMessage) statusLabel()
                                    if (!compact) controls(backdrop)
                                }
                            }
                            PowerControl(status, caption, canToggle, model::toggleConnection, diameter,
                                Modifier.align(Alignment.BottomEnd).padding(end = inset, bottom = inset))
                        }
                        if (overlayStats) {
                            if (compact) compactControls(backdrop)
                            if (showStats) {
                                val shade = LocalChrome.current.base
                                Box(Modifier.fillMaxWidth().drawWithCache {
                                    val fade = 16.dp.toPx()
                                    val gradient = Brush.verticalGradient(
                                        0f to Color.Transparent, .32f to shade.copy(alpha = .70f),
                                        1f to shade.copy(alpha = .86f), startY = -fade, endY = size.height)
                                    onDrawBehind {
                                        drawRect(gradient, Offset(0f, -fade), Size(size.width, size.height + fade))
                                    }
                                }) { stats() }
                            }
                        }
                    } else if (compact) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            statusLabel()
                            power()
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(if (hall == null) 0.54f else 0.38f).padding(start = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                statusLabel()
                                controls(backdrop)
                            }
                            if (hall != null) Spacer(Modifier.weight(0.16f))
                            Box(Modifier.weight(0.46f), contentAlignment = Alignment.Center) { power() }
                        }
                    }
                }
                AtlasDownloadStrip(atlas)
                if (compact && !overlayStats) compactControls(null)
                if (sitesOpen) {
                    HorizontalDivider()
                    SiteCheck(model, desktop)
                }
                if (showStats && !overlayStats) {
                    HorizontalDivider()
                    stats()
                }
            }
        }
    }
}

@Composable
private fun ConnectionBanner(
    look: Chrome, compact: Boolean, hall: HallScene?, backdrop: GlassBackdrop?, art: LoadedLandmark?, content: @Composable ColumnScope.() -> Unit,
) {
    if (hall == null) {
        Column((if (look.theme == "simple") Modifier else Modifier.horizon(look, compact)).testTag("connection-banner"), content = content)
        return
    }
    val panorama = hall.landmark != null || hall.nature != null
    // Keep controls legible over dusk artwork without tinting the panorama itself.
    val banner = remember(look, hall.dark, panorama) {
        val darkSurface = panorama || hall.dark
        look.copy(dark = darkSurface, theme = if (!darkSurface && look.theme == "amoled") "material" else look.theme)
    }
    Box(Modifier.testTag("connection-banner")) {
        val background = Modifier.matchParentSize().captureBackdrop(backdrop)
        if (hall.nature != null) NatureBackground(hall.nature, hall.pixelMode, background)
        else LandmarkOrHallBackground(hall, compact, background, art)
        CompositionLocalProvider(LocalChrome provides banner, LocalContentColor provides banner.ink) {
            if (panorama) {
                val px = LocalDensity.current.density
                val captionStyle = LocalTextStyle.current.copy(shadow = androidx.compose.ui.graphics.Shadow(
                    androidx.compose.ui.graphics.Color(0xD9000000), androidx.compose.ui.geometry.Offset(0f, px), 2f * px))
                val frame = if (hall.landmark != null) Modifier.fillMaxWidth().aspectRatio(LANDMARK_ASPECT_RATIO) else Modifier
                CompositionLocalProvider(LocalTextStyle provides captionStyle) { Column(frame, content = content) }
            } else Column(content = content)
        }
    }
}

@Composable
private fun ServerShortcut(
    profile: JsonObject?, choosing: Boolean, empty: Boolean, auto: Boolean, onServers: () -> Unit, onImport: () -> Unit,
    backdrop: GlassBackdrop?,
) {
    val look = LocalChrome.current
    if (empty) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption("Для подключения добавьте подписку или ссылку на сервер.")
            ChromeButton("Добавить сервер", onImport, glyph = Glyph.Plus, primary = true)
        }
        return
    }
    val shape = RoundedCornerShape(11.dp)
    val pane = Modifier.fillMaxWidth().clip(shape)
    val surface = if (backdrop == null) pane else pane.frostedBackdrop(backdrop)
        .background(look.base.copy(alpha = .68f)).border(1.dp, look.ink.copy(alpha = .2f), shape)
    Row(surface.chromeClick(role = Role.Button, onClick = onServers).heightIn(min = 48.dp)
        .then(if (backdrop == null) Modifier else Modifier.padding(horizontal = 12.dp, vertical = 8.dp)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f, fill = backdrop != null)) {
            ServerName(when {
                choosing -> "Подбираем сервер…"
                profile != null -> profile.text("name").orEmpty()
                auto -> "Автовыбор сервера"
                else -> "Выбрать сервер"
            }, fontSize = 16.sp)
            val protocol = profile?.text("protocol")?.uppercase()
            val details = if (profile == null) "Перейти к списку серверов"
                else listOfNotNull(protocol, if (auto) "Автовыбор" else "Выбран вручную").joinToString(" · ")
            Caption(details)
        }
        LineIcon(Glyph.Arrow, 18.dp, look.accentInk)
    }
}

@Composable
private fun DiagnosticButtons(
    model: LunarisModel, state: JsonObject, profile: JsonObject?, sitesOpen: Boolean,
    backdrop: GlassBackdrop?, toggleSites: () -> Unit,
) {
    val latency = state.obj("latency").obj(profile?.text("key").orEmpty())
    val measuring = state.flag("measuring")
    val enabled = !model.busy && !measuring && state.text("status") !in listOf("connecting", "disconnecting")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (profile != null) {
            ChromeButton(latency.text("label") ?: if (measuring) "Замер…" else "Задержка",
                { model.command("measure", json("selected" to JsonPrimitive(true))) },
                Modifier.semantics { contentDescription = "Проверить задержку выбранного сервера" },
                glyph = Glyph.Speed, enabled = enabled, backdrop = backdrop)
        }
        ChromeButton(if (sitesOpen) "Скрыть проверку" else "Проверка сайтов", toggleSites,
            glyph = if (sitesOpen) Glyph.Close else Glyph.Globe, backdrop = backdrop)
    }
}

@Composable
private fun SiteCheck(model: LunarisModel, desktop: Boolean) {
    var address by rememberSaveable { mutableStateOf("") }
    val results = model.siteResults.orEmpty().filterIsInstance<JsonObject>()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!desktop) {
            Caption("Оставьте поле пустым, чтобы проверить стандартные сайты.")
            ChromeField(address, { address = it.take(2048) }, "Домен или URL")
        }
        ChromeButton(when {
            model.siteChecking -> "Проверяем…"
            desktop -> "Проверить ещё раз"
            else -> "Проверить"
        }, { model.checkSite(address.trim()) }, enabled = !model.siteChecking, glyph = Glyph.Refresh)
        if (!model.siteChecking) results.forEach { result ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(result.text("domain").orEmpty(), Modifier.weight(1f), fontSize = 13.sp,
                    fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val label = result.number("milliseconds")?.let { (kotlin.math.round(it * 10) / 10).toString() + " мс" }
                    ?: result.number("status")?.let { "HTTP " + it.toInt() }
                    ?: if (result.text("error") == "timeout") "Тайм-аут" else "Сайт недоступен"
                Caption(label)
            }
        }
    }
}

@Composable
private fun SessionStats(stats: JsonObject, zapret: Boolean) {
    val seconds = stats.number("duration")?.toInt() ?: 0
    val sessionTime = listOf(seconds / 3600, seconds % 3600 / 60, seconds % 60)
        .joinToString(":") { it.toString().padStart(2, '0') }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
        val scale = LocalDensity.current.fontScale
        val compact = maxWidth < 480.dp * scale
        val stacked = !zapret && maxWidth < 310.dp * scale
        @Composable
        fun Metric(label: String, value: String, glyph: Glyph) {
            val look = LocalChrome.current
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LineIcon(glyph, if (compact) 13.dp else 16.dp, look.accentInk)
                    Text(label, color = look.muted, fontSize = if (compact) 11.sp else 13.sp, lineHeight = 17.sp)
                }
                Text(value, fontWeight = FontWeight.SemiBold, fontSize = if (compact) 16.sp else 21.sp,
                    lineHeight = 24.sp, letterSpacing = (-0.3).sp)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                if (!zapret) {
                    Metric("Получено", formatBytes(stats.number("download")), Glyph.Down)
                    VerticalDivider(Modifier.height(32.dp))
                    Metric("Отправлено", formatBytes(stats.number("upload")), Glyph.Up)
                    if (!stacked) VerticalDivider(Modifier.height(32.dp))
                }
                if (!stacked) Metric(if (compact) "Сеанс" else "Время сессии", sessionTime, Glyph.Clock)
            }
            if (stacked) Metric("Время сессии", sessionTime, Glyph.Clock)
        }
    }
}
