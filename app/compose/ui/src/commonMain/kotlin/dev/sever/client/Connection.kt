package dev.sever.client

import androidx.compose.foundation.background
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
    var sitesOpen by rememberSaveable { mutableStateOf(false) }
    val controls: @Composable () -> Unit = {
        ServerShortcut(profile, choosing, empty, model.settings.flag("auto_server"), onServers, onImport)
        DiagnosticButtons(model, state, profile, sitesOpen) {
            sitesOpen = !sitesOpen
            if (sitesOpen && desktop) model.checkSite()
        }
    }
    ChromeSurface(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < (if (hall == null) 480.dp else 700.dp) * LocalDensity.current.fontScale
            val statusWidth = if (compact && hall != null) maxWidth * 0.65f else maxWidth
            val statusLabel: @Composable () -> Unit = {
                Row(Modifier.widthIn(max = statusWidth).semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val tone = connectionTone(status)
                    Box(Modifier.size(19.dp).background(tone.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(10.dp).background(tone, CircleShape))
                    }
                    val titleSize = if (compact) 22.sp else 28.sp
                    BasicText(caption, style = LocalTextStyle.current.copy(
                        color = LocalContentColor.current, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.6).sp,
                        fontSize = titleSize, lineHeight = if (compact) 26.sp else 32.sp),
                        autoSize = if (hall != null) TextAutoSize.StepBased(12.sp, titleSize) else null,
                        maxLines = if (hall != null) 1 else Int.MAX_VALUE)
                }
            }
            val power: @Composable () -> Unit = {
                PowerOrb(status, canToggle, model::toggleConnection,
                    size = if (compact) 102.dp else (maxWidth / 5).coerceIn(108.dp, 136.dp), caption = caption)
            }
            Column(Modifier.fillMaxWidth()) {
                ConnectionBanner(look, compact, hall) {
                    if (compact) {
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
                                controls()
                            }
                            if (hall != null) Spacer(Modifier.weight(0.16f))
                            Box(Modifier.weight(0.46f), contentAlignment = Alignment.Center) { power() }
                        }
                    }
                }
                if (compact) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) { controls() }
                }
                if (sitesOpen) {
                    HorizontalDivider()
                    SiteCheck(model, desktop)
                }
                if (!empty || status == "connected") {
                    HorizontalDivider()
                    SessionStats(state.obj("stats"), profile?.text("protocol") == "zapret2")
                }
            }
        }
    }
}

@Composable
private fun ConnectionBanner(look: Chrome, compact: Boolean, hall: HallScene?, content: @Composable () -> Unit) {
    if (hall == null) {
        Box(if (look.theme == "simple") Modifier else Modifier.horizon(look, compact)) { content() }
        return
    }
    val banner = remember(look, hall.dark) {
        look.copy(dark = hall.dark, theme = if (!hall.dark && look.theme == "amoled") "material" else look.theme)
    }
    Box {
        HallBackground(hall, compact, Modifier.matchParentSize())
        CompositionLocalProvider(LocalChrome provides banner, LocalContentColor provides banner.ink) { content() }
    }
}

@Composable
private fun ServerShortcut(
    profile: JsonObject?, choosing: Boolean, empty: Boolean, auto: Boolean, onServers: () -> Unit, onImport: () -> Unit,
) {
    val look = LocalChrome.current
    if (empty) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption("Для подключения добавьте подписку или ссылку на сервер.")
            ChromeButton("Добавить сервер", onImport, glyph = Glyph.Plus, primary = true)
        }
        return
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .chromeClick(role = Role.Button, onClick = onServers).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f, fill = false)) {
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
    model: LunarisModel, state: JsonObject, profile: JsonObject?, sitesOpen: Boolean, toggleSites: () -> Unit,
) {
    val latency = state.obj("latency").obj(profile?.text("key").orEmpty())
    val measuring = state.flag("measuring")
    val enabled = !model.busy && !measuring && state.text("status") !in listOf("connecting", "disconnecting")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (profile != null) {
            ChromeButton(latency.text("label") ?: if (measuring) "Замер…" else "Задержка",
                { model.command("measure", json("selected" to JsonPrimitive(true))) },
                Modifier.semantics { contentDescription = "Проверить задержку выбранного сервера" },
                glyph = Glyph.Speed, enabled = enabled)
        }
        ChromeButton(if (sitesOpen) "Скрыть проверку" else "Проверка сайтов", toggleSites,
            glyph = if (sitesOpen) Glyph.Close else Glyph.Globe)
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
