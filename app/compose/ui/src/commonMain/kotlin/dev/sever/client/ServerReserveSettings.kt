package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*

private const val reserveExplanation =
    "Автоподбор использует резерв, только если не работает ни один основной сервер выбранного источника."
private const val protocolDefaults = "По умолчанию в резерве Hysteria2 и qWDTT."

internal data class ReserveOption(val key: String, val name: String, val protocol: String,
    val origin: String, val reserve: Boolean, val overridden: Boolean, val excluded: Boolean)

internal data class ReserveCatalog(val source: String, val sourceName: String, val options: List<ReserveOption>) {
    val availableReserve get() = options.count { it.reserve && !it.excluded }
}

// The backend alone owns protocol defaults and explicit exceptions. Never infer priority
// from a name, and never expose the profile's raw key as a label (it may contain an endpoint).
internal fun reserveCatalog(state: JsonObject): ReserveCatalog {
    val source = state.text("server_source") ?: "manual"
    val names = (state.objects("subscriptions") + state.objects("builtin_sources"))
        .associate { it.text("id") to it.text("name") }
    fun sourceName(id: String) = when (id) {
        "all" -> "Все источники"
        "manual" -> "Вручную"
        else -> names[id]?.takeIf(String::isNotBlank) ?: "Выбранный источник"
    }
    val exclusions = state.obj("settings").strings("server_exclusions").toSet()
    val options = state.objects("profiles").mapNotNull { p ->
        val origin = p.text("source_id") ?: "manual"
        if (source != "all" && origin != source) return@mapNotNull null
        val id = p.text("key")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val reserve = (p["auto_reserve"] as? JsonPrimitive)?.booleanOrNull ?: return@mapNotNull null
        val protocol = when (val type = p.text("protocol").orEmpty()) {
            "hysteria2" -> "Hysteria2"
            "qwdtt" -> "qWDTT"
            "trojan" -> "Trojan"
            else -> type.uppercase()
        }
        ReserveOption(id, p.text("name")?.takeIf(String::isNotBlank) ?: "Без названия", protocol,
            sourceName(origin), reserve, (p["auto_reserve_override"] as? JsonPrimitive)?.booleanOrNull != null, id in exclusions)
    }
    return ReserveCatalog(source, sourceName(source), options)
}

@Composable
internal fun ReserveSettingsEntry(state: JsonObject, open: () -> Unit) {
    val catalog = remember(state) { reserveCatalog(state) }
    HorizontalDivider(color = LocalChrome.current.line)
    Text("Резервные серверы", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    Caption(reserveExplanation)
    Caption("Источник: ${catalog.sourceName} · Доступно в резерве: ${catalog.availableReserve}")
    ChromeButton("Настроить резерв", open, glyph = Glyph.Settings)
}

@Composable
internal fun ServerReserveDialog(model: LunarisModel, state: JsonObject, close: () -> Unit) {
    val catalog = remember(state) { reserveCatalog(state) }
    var query by rememberSaveable(catalog.source) { mutableStateOf("") }
    var reserveOnly by rememberSaveable(catalog.source) { mutableStateOf(false) }
    val visible = remember(catalog, reserveOnly, query) {
        val term = query.trim()
        catalog.options.filter {
            (!reserveOnly || it.reserve) && (it.name.contains(term, true) ||
                it.protocol.contains(term, true) || it.origin.contains(term, true))
        }
    }
    val enabled = !model.busy && !model.resetPending
    fun set(key: String, value: Boolean?) {
        model.command("set_server_reserve", buildJsonObject { put("key", key); put("reserve", value?.let(::JsonPrimitive) ?: JsonNull) })
    }
    // This editor can sit above the Lite settings dialog. Keep the labels underneath from bleeding through.
    ChromeDialog("Резервные серверы", Glyph.Servers, close, "Готово", close, scrollBody = false,
        surfaceColor = LocalChrome.current.popup.copy(alpha = 1f)) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 510.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Источник: ${catalog.sourceName}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Caption(protocolDefaults)
                    Caption("Отметьте резервные серверы. Остальные проверяются первыми. Исключённые серверы не участвуют ни в одной группе.")
                }
            }
            if (catalog.options.isNotEmpty()) item {
                Column {
                    ChromeField(query, { query = it }, "Название или протокол", Modifier.fillMaxWidth().padding(top = 6.dp), search = true)
                    Row(Modifier.fillMaxWidth().chromeToggle(reserveOnly, Role.Checkbox) { reserveOnly = it }
                        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Checkbox(reserveOnly, onCheckedChange = null, modifier = Modifier.size(22.dp))
                        Text("Только резервные", fontSize = 13.sp)
                    }
                }
            }
            if (visible.isEmpty()) item {
                Caption(when {
                    catalog.options.isEmpty() -> "В этом источнике нет серверов для автоподбора."
                    query.isNotBlank() -> "Совпадений нет. Измените запрос."
                    else -> "Резерв пуст. Снимите фильтр, чтобы добавить сервер."
                }, Modifier.padding(vertical = 8.dp))
            }
            items(visible, key = { it.key }) { server ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).semantics {
                        val group = if (server.reserve) "В резерве" else "Основной"
                        stateDescription = if (server.excluded) "$group · Исключён из автоподбора" else group
                    }.chromeToggle(server.reserve, Role.Checkbox, enabled) { set(server.key, it) }
                        .heightIn(min = 52.dp).padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Checkbox(server.reserve, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(22.dp))
                        Column(Modifier.weight(1f)) {
                            ServerName(server.name)
                            Caption(listOfNotNull(server.protocol.takeIf(String::isNotEmpty),
                                server.origin.takeIf { catalog.source == "all" },
                                "Исключён из автоподбора".takeIf { server.excluded }).joinToString(" · "))
                        }
                    }
                    if (server.overridden) ChromeIconButton(Glyph.Refresh, "Вернуть по умолчанию: ${server.name}",
                        { set(server.key, null) }, size = 48.dp, enabled = enabled)
                }
            }
        }
    }
}
