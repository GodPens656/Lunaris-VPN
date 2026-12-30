package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IpButton(model: LunarisModel, backdrop: GlassBackdrop?, enabled: Boolean, lite: Boolean = false) {
    var open by remember(model.snapshot?.text("status")) { mutableStateOf(false) }
    if (lite) {
        IconButton(onClick = { open = true }, enabled = enabled) {
            Text("IP", color = Color.White.copy(alpha = if (enabled) 1f else .5f), fontWeight = FontWeight.Bold)
        }
    } else ChromeButton("IP", { open = true }, enabled = enabled && !open, backdrop = backdrop)
    if (!open || !enabled) return
    var request by remember { mutableIntStateOf(0) }
    var details by remember(request) { mutableStateOf<JsonObject?>(null) }
    var loading by remember(request) { mutableStateOf(true) }
    LaunchedEffect(request) {
        details = model.publicIp()
        loading = false
    }
    val look = LocalChrome.current
    ModalBottomSheet(onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = look.base, contentColor = look.ink) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Heading("Внешний IP")
            val info = details
            when {
                loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = look.accent)
                    Text("Определяем IP и проверяем репутацию…")
                }
                info == null -> Text("Не удалось определить IP. Проверьте подключение и повторите попытку.")
                else -> IpReport(info)
            }
            Caption("IP и примерное местоположение — ipwho.is. Для оценки риска внешний IP передаётся proxycheck.io.")
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ChromeButton("Закрыть", { open = false }, Modifier.weight(1f))
                ChromeButton("Обновить", { request++ }, Modifier.weight(1f), primary = true, enabled = !loading)
            }
        }
    }
}

@Composable
private fun IpReport(info: JsonObject) {
    val report = info.obj("reputation")
    val risk = report.number("risk")?.toInt()
    val network = when (report.text("network")) {
        "Hosting" -> "Дата-центр"
        "Residential" -> "Домашняя сеть"
        "Wireless" -> "Беспроводная сеть"
        "Business" -> "Корпоративная сеть"
        else -> "Нет данных"
    }
    SelectionContainer { Text(info.text("ip").orEmpty(), fontSize = 21.sp, fontWeight = FontWeight.SemiBold) }
    val location = listOfNotNull(info.text("country"), info.text("region"), info.text("city")).distinct()
    if (location.isNotEmpty()) Text(location.joinToString(", "))
    val provider = listOfNotNull(info.text("isp"), info.text("asn")?.let { "AS$it" })
    if (provider.isNotEmpty()) Caption(provider.joinToString(" · "))
    HorizontalDivider()
    if (report.isEmpty()) {
        Text("Не удалось получить оценку IP. Попробуйте обновить данные позже.")
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        RiskGauge(risk)
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Caption("Тип сети")
            Heading(network)
            Caption("Чем выше балл, тем выше риск по оценке proxycheck.io.")
        }
    }
    HorizontalDivider()
    for ((key, label) in listOf("vpn" to "VPN", "proxy" to "Прокси", "tor" to "Tor", "attacks" to "Злоупотребления")) {
        val value = when (val raw = report.text(key)) {
            null -> "Нет данных"
            "false", "0" -> "Нет записей"
            "true" -> "Обнаружено"
            else -> "Записей — $raw"
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f))
            Text(value, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun RiskGauge(risk: Int?) {
    val look = LocalChrome.current
    val color = when {
        risk == null -> look.muted
        risk <= 25 -> Color(0xFF2FA582)
        risk <= 50 -> Color(0xFFCF9C2E)
        risk <= 75 -> Color(0xFFDE783A)
        else -> Color(0xFFE45865)
    }
    Box(Modifier.size(108.dp).clearAndSetSemantics {
        contentDescription = risk?.let { "Риск $it из 100" } ?: "Риск неизвестен"
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val stroke = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round)
            drawArc(look.muted.copy(alpha = .18f), 135f, 270f, false, style = stroke)
            if (risk != null) drawArc(color, 135f, 2.7f * risk, false, style = stroke)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Caption("Риск")
            Text(risk?.toString() ?: "—", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Caption("из 100")
        }
    }
}
