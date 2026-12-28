package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Composable
internal fun LiteServerDialog(model: LunarisModel, snapshot: JsonObject, close: () -> Unit, onImport: () -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    val profiles = snapshot.objects("profiles")
    val preference = liteDisplayPreference(snapshot, model.settings.text("latency_method"))
    val measuring = snapshot.flag("measuring")
    val available = !model.busy && !model.togglePending && !snapshot.flag("auto_selecting") &&
        snapshot.text("status") !in listOf("connecting", "disconnecting")
    val results = remember(profiles, search) {
        val query = search.trim()
        if (query.isEmpty()) profiles else profiles.filter {
            val name = it.text("name").orEmpty()
            name.contains(query, ignoreCase = true) ||
                liteServerLabel(name)?.country?.contains(query, ignoreCase = true) == true
        }
    }
    val targets = remember(results) { results.filter { it.text("protocol") in liteProbeProtocols } }
    ChromeDialog("Серверы", Glyph.Servers, close, "Готово", close, scrollBody = false) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 530.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { ChromeField(search, { search = it }, "Страна или сервер", Modifier.fillMaxWidth(), search = true) }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChromeButton(if (measuring) "Остановить" else "Проверить сервера", {
                        if (measuring) model.command("cancel_measure")
                        else model.command("measure", buildJsonObject {
                            put("keys", strings(targets.mapNotNull { it.text("key") }))
                            if (targets.any { it.text("protocol") == "qwdtt" }) put("method", "proxy")
                        })
                    }, glyph = if (measuring) Glyph.Close else Glyph.Speed,
                        enabled = if (measuring) !model.busy else available && targets.isNotEmpty())
                    if (measuring) {
                        val total = (snapshot.number("measure_total") ?: 1.0).coerceAtLeast(1.0)
                        val fraction = ((snapshot.number("measure_completed") ?: 0.0) / total).toFloat()
                        LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, Modifier.weight(1f))
                    }
                }
            }
            item {
                if (snapshot.text("status") == "connected") Caption("Смена сервера перезапустит подключение.")
                if (model.settings.flag("auto_server")) Caption("При выборе вручную автовыбор отключится.")
            }
            if (results.isEmpty()) item { Text("Серверы не найдены") }
            items(results, key = { it.text("key").orEmpty() }) { profile ->
                val key = profile.text("key").orEmpty()
                val selected = key == snapshot.text("selected")
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .chromeSelect(selected, available, Role.RadioButton) {
                        model.command("select", arg("key", key))
                        close()
                    }.heightIn(min = 50.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    ChromeRadio(selected)
                    ServerName(profile.text("name").orEmpty(), modifier = Modifier.weight(1f))
                    val method = liteProbeMethod(profile, preference)
                    val result = liteProfileLatencyResult(snapshot, key, method)
                    LiteProfileLatencyMark(liteResultTint(method, result))
                }
            }
            item {
                ChromeButton("Добавить подписку", { close(); onImport() }, glyph = Glyph.Plus, enabled = available)
            }
        }
    }
}
