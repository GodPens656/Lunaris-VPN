package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*

private val transportMuxLabels = linkedMapOf(
    "off" to "Выключен", "h2mux" to "h2mux", "smux" to "smux", "yamux" to "yamux", "xray" to "Mux.Cool (Xray)"
)

internal fun transportRangeValid(value: String, min: Int, max: Int): Boolean {
    if (value.isEmpty() || value.length > 13) return false
    val parts = value.split('-')
    if (parts.size !in 1..2 || parts.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return false
    val a = parts.first().toIntOrNull() ?: return false
    val b = parts.last().toIntOrNull() ?: return false
    return a in min..max && b in a..max
}

@Composable
internal fun ProfileTransportEditor(model: LunarisModel, state: JsonObject) {
    val profileKey = state.text("selected")
    val profile = state.objects("profiles").firstOrNull { it.text("key") == profileKey }
    if (profile == null || profileKey == null) {
        Caption("Выберите сервер на главном экране, чтобы изменить только его транспорт.")
        return
    }
    val caps = profile.obj("transport_support")
    if (caps.isEmpty() || model.settings.text("core") != state.obj("settings").text("core")) {
        Caption("Обновляем список доступных настроек…")
        return
    }
    // The atlas renders region-indicator pairs consistently, including on Windows.
    ServerName(profile.text("name").orEmpty(), fontSize = MaterialTheme.typography.titleSmall.fontSize)
    if (model.settings.flag("automatic_core")) {
        Caption("В режиме автоматического подбора Lunaris сам проверяет варианты с фрагментацией и мультиплексированием. Ручные настройки ниже сохраняются для ручного выбора ядра.")
        state.automaticCoreRecipe()?.let { Caption(it) }
    } else Caption("Изменения касаются только этого сервера и вступают в силу при следующем подключении.")
    val stored = model.settings.obj("profile_transports").obj(profileKey)
    key(profileKey, stored.toString()) {
        var mux by rememberSaveable { mutableStateOf(stored.text("mux") ?: "off") }
        var fragment by rememberSaveable { mutableStateOf(stored.flag("fragment")) }
        var size by rememberSaveable { mutableStateOf(stored.text("size") ?: "10-30") }
        var delay by rememberSaveable { mutableStateOf(stored.text("delay") ?: "2-8") }
        var streams by rememberSaveable { mutableStateOf(stored.text("streams") ?: "8") }
        var padding by rememberSaveable { mutableStateOf(stored.flag("padding")) }
        val isSing = mux in listOf("h2mux", "smux", "yamux")
        val usesNative = isSing || (mux == "off" && caps.flag("native_only"))
        val fragSupported = caps.flag(if (usesNative) "native_fragment" else "xray_fragment")
        val available = transportMuxLabels.filterKeys { it == "off" || (if (it == "xray") caps.flag("xray_mux") else caps.flag("sing_mux")) }
        val options = available.toList() + if (mux !in available)
            listOf(mux to (transportMuxLabels[mux].orEmpty() + " · несовместим")) else emptyList()
        val muxAvailable = mux in available
        val tunable = fragment && fragSupported && !usesNative
        val sizeValid = !tunable || transportRangeValid(size, 1, 16384)
        val delayValid = !tunable || transportRangeValid(delay, 0, 1000)
        val limit = streams.toIntOrNull()
        val streamsValid = mux == "off" || (limit != null && limit in 1..128)
        val ready = muxAvailable && (!fragment || fragSupported) && sizeValid && delayValid && streamsValid
        val reset = !fragment && mux == "off"

        ProfileTransportSwitch("Фрагментация первого TLS-сообщения", fragment, fragment || fragSupported) { fragment = it }
        if (!fragSupported) Caption(if (usesNative && caps.flag("xray_fragment"))
            "С этим MUX настройки TLS отличаются: для выбранного TLS-режима фрагментация sing-box недоступна."
            else caps.text("fragment_note").orEmpty())
        else if (fragment && usesNative) Caption("sing-box делит первое TLS-сообщение на записи. Размер и пауза в этом режиме не задаются.")
        if (tunable) {
            ProfileTransportField("Размер фрагмента, байт", size, !sizeValid, "10-30") { size = it }
            if (!sizeValid) Caption("Введите число или диапазон от 1 до 16384.")
            ProfileTransportField("Пауза, мс", delay, !delayValid, "2-8") { delay = it }
            if (!delayValid) Caption("Введите число или диапазон от 0 до 1000.")
        }
        Picker("Мультиплексирование", mux, options, enabled = options.size > 1) { mux = it }
        Caption(caps.text("mux_note").orEmpty())
        if (!muxAvailable) Caption("Сохранённый протокол не поддерживается выбранным ядром. Выключите MUX или выберите другой.")
        if (mux != "off") {
            ProfileTransportField("Потоков на соединение", streams, !streamsValid, "8", true) { streams = it }
            if (!streamsValid) Caption("Укажите целое число от 1 до 128.")
            if (isSing) ProfileTransportSwitch("Дополнять пакеты MUX (padding)", padding, true) { padding = it }
        }
        val next = if (reset) null else buildJsonObject {
            put("fragment", fragment)
            // Preserve a valid previous Xray range when a native engine cannot use it.
            put("size", if (transportRangeValid(size,1,16384)) size else stored.text("size") ?: "10-30")
            put("delay", if (transportRangeValid(delay,0,1000)) delay else stored.text("delay") ?: "2-8")
            put("mux", mux)
            put("streams", limit?.takeIf { it in 1..128 } ?: 8)
            put("padding", padding)
        }
        val dirty = if (next == null) stored.isNotEmpty() else next != stored
        Button(onClick = {
            val current = model.settings.obj("profile_transports").toMutableMap()
            if (next == null) current.remove(profileKey) else current[profileKey] = next
            model.save("profile_transports", JsonObject(current))
        }, enabled = ready && dirty) { Text("Сохранить для сервера") }
    }
}

@Composable
private fun ProfileTransportSwitch(label:String, value:Boolean, enabled:Boolean, update:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().chromeToggle(value, enabled=enabled) { update(it) }.heightIn(min=44.dp),
        verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(9.dp)) {
        Checkbox(value, onCheckedChange=null, enabled=enabled, modifier=Modifier.size(22.dp))
        Text(label, fontSize=13.sp, lineHeight=17.sp)
    }
}

@Composable
private fun ProfileTransportField(label:String,value:String,invalid:Boolean,hint:String,number:Boolean=false,update:(String)->Unit) {
    Caption(label)
    ChromeField(value, { if (it.length<=13) update(it) }, hint, invalid=invalid,
        keyboard=KeyboardOptions(keyboardType=if(number) KeyboardType.Number else KeyboardType.Text))
}
