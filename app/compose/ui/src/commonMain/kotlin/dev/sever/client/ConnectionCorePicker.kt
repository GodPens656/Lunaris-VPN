package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.*

internal enum class ConcordPhase { Missing, Downloading, Installed, Failed, Unavailable }
internal data class ConcordTransfer(
    val phase: ConcordPhase,
    val received: Long,
    val total: Long,
    val cancelling: Boolean,
    val version: String?,
    val message: String?
)

internal fun JsonObject.concordTransfer(): ConcordTransfer? {
    val record = this["concord_install"] as? JsonObject ?: return null // old native library
    fun bytes(key: String) = (record[key] as? JsonPrimitive)?.longOrNull?.coerceIn(0L, 1_099_511_627_776L) ?: 0L
    val phase = if (record["supported"] == JsonPrimitive(false)) ConcordPhase.Unavailable else when (record.text("status")) {
        "not_installed" -> ConcordPhase.Missing
        "downloading" -> ConcordPhase.Downloading
        "installed" -> ConcordPhase.Installed
        "error" -> ConcordPhase.Failed
        else -> ConcordPhase.Unavailable // never start a download or activate unknown native states
    }
    return ConcordTransfer(phase, bytes("received"), bytes("total"), record.flag("cancelling"),
        record.text("version")?.take(48),
        (if (phase == ConcordPhase.Unavailable) record.text("reason") else record.text("error"))
            ?.trim()?.takeIf { it.isNotEmpty() }?.take(240))
}

internal const val concordUnavailableHint = "Для этой версии приложения или устройства Concord недоступен."

// Only the non-secret profile capability and confirmed engine state are used. A
// planned hybrid route must never be shown as an established VPN connection.
internal fun encryptedVlessDisclosure(state: JsonObject, current: String): String? {
    val key = state.text("selected") ?: return null
    val profile = state.objects("profiles").firstOrNull { it.text("key") == key } ?: return null
    if (profile.text("protocol") != "vless" || !profile.flag("vless_encryption")) return null
    if (state.text("status") == "connected" && state.text("active") == key && state.text("effective_core") == "sing-box") {
        return "VLESS Encryption: сейчас соединение обрабатывает Xray в связке sing-box / Xray."
    }
    return when {
        current == "sing-box-only" && state.text("planned_core") == "sing-box" ->
            "Для VLESS Encryption выбранного сервера при подключении используется Xray в связке sing-box / Xray. Ваш выбор «sing-box» сохраняется."
        current == "sing-box" ->
            "VLESS Encryption выбранного сервера обрабатывает Xray в связке sing-box / Xray."
        else -> null
    }
}

internal const val CONCORD_SPIDERX_HINT =
    "Concord: при отказе проверки REALITY путь spiderX не используется. Для Xray настройка сохранена."

internal fun concordSpiderXDisclosure(state: JsonObject, current: String): String? {
    val key = state.text("selected") ?: return null
    val profile = state.objects("profiles").firstOrNull { it.text("key") == key } ?: return null
    if (profile.text("protocol") != "vless" || !profile.flag("concord_spiderx_hint")) return null
    val confirmed = state.text("status") == "connected" && state.text("active") == key &&
        state.text("effective_core") == "concord"
    val recipe = state.obj("automatic_core_config")
    val planned = current == "auto" && recipe.text("profile_key") == key && recipe.text("core") == "concord"
    // The note describes behavior of that core, not a claim about a manually
    // selected session currently running while its next settings have changed.
    return CONCORD_SPIDERX_HINT.takeIf { confirmed || planned || current == "concord" }
}

internal fun LunarisModel.selectedCoreForDisclosure() =
    if (settings.flag("automatic_core")) "auto" else settings.text("core").orEmpty()

@Composable
internal fun ConnectionCorePicker(model: LunarisModel, state: JsonObject) {
    val options = listOf("auto" to "Автоматически", "sing-box" to "sing-box / Xray",
        "sing-box-only" to "sing-box", "mihomo" to "Mihomo")
    val transfer = state.concordTransfer()
    val automatic = model.settings.flag("automatic_core")
    val current = if (automatic) "auto" else model.settings.text("core").orEmpty()
    val choiceLabel = when {
        transfer == null -> null
        transfer.phase == ConcordPhase.Unavailable -> "Concord · недоступно"
        transfer.phase == ConcordPhase.Installed -> "Concord"
        transfer.phase == ConcordPhase.Downloading || model.concordCommand == "install" -> "Concord · скачивается"
        else -> "Concord · скачать" + if (transfer.total > 0) " (" + atlasMiB(transfer.total) + " МиБ)" else ""
    }
    Picker("Ядро", current, if (choiceLabel == null) options else options + ("concord" to choiceLabel),
        modifier = Modifier.testTag("connection-core-picker"), enabled = !model.resetPending) { selected ->
        when (selected) {
            "concord" -> model.chooseConcord()
            "auto" -> model.save("automatic_core", JsonPrimitive(true))
            else -> model.save("core", JsonPrimitive(selected))
        }
    }

    val pending = model.concordCommand
    val error = model.concordRequestError
    val active = pending != null || transfer?.phase == ConcordPhase.Downloading
    if (active || error != null || transfer?.phase == ConcordPhase.Failed) {
        val downloading = transfer?.phase == ConcordPhase.Downloading
        val total = transfer?.total ?: 0L
        val received = transfer?.received ?: 0L
        val cancel = pending == "cancel" || transfer?.cancelling == true
        val title = when {
            cancel -> "Отменяем скачивание…"
            pending == "install" && !downloading -> "Начинаем скачивание Concord…"
            active && total > 0 && received >= total -> "Проверяем файлы Concord…"
            active -> "Скачиваем Concord"
            else -> "Не удалось установить Concord"
        }
        val text = when {
            error != null -> error
            !active -> transfer?.message ?: "Проверьте интернет и свободное место. Затем повторите попытку."
            !downloading -> "Настройки подключения пока не меняются."
            total > 0 -> atlasMiB(minOf(received, total)) + " из " + atlasMiB(total) + " МиБ"
            received > 0 -> "Получено " + atlasMiB(received) + " МиБ"
            else -> "Подготовка загрузки…"
        }
        Column(Modifier.fillMaxWidth().testTag("concord-transfer"),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = LocalChrome.current.ink, fontSize = 14.sp, lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold)
                    Caption(text)
                }
                if (!cancel && (active || (transfer != null && transfer.phase != ConcordPhase.Unavailable))) {
                    TextButton(onClick = if (active) model::cancelConcord else ({ model.chooseConcord() }),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("concord-transfer-action"),
                        enabled = !model.resetPending) {
                        Text(if (active) "Отменить" else "Повторить", color = LocalChrome.current.accentInk)
                    }
                }
            }
            if (active) {
                val bar = Modifier.fillMaxWidth().height(4.dp).testTag("concord-progress")
                if (downloading && total > 0) LinearProgressIndicator(
                    progress = { (received.toDouble() / total).toFloat().coerceIn(0f, 1f) },
                    modifier = bar, color = LocalChrome.current.accentInk, trackColor = LocalChrome.current.line)
                else LinearProgressIndicator(modifier = bar, color = LocalChrome.current.accentInk, trackColor = LocalChrome.current.line)
            }
        }
    } else if (transfer != null) {
        when {
            transfer.phase == ConcordPhase.Unavailable -> Caption(transfer.message ?: concordUnavailableHint)
            current == "concord" && transfer.phase != ConcordPhase.Installed ->
                Caption("Сохранённое ядро Concord недоступно. Выберите его ещё раз, чтобы скачать, или укажите другое ядро.")
            transfer.phase == ConcordPhase.Installed ->
                Caption("Concord" + (transfer.version?.let { " " + it } ?: "") + " установлен на этом устройстве.")
            else -> Caption("Concord не входит в установщик. При выборе он скачается один раз и сохранится на устройстве.")
        }
    }
    if (automatic) {
        Caption("Lunaris проверяет совместимые варианты подключения и запоминает рабочий для выбранного сервера. Новые ядра автоматически не скачиваются.")
        state.automaticCoreRecipe()?.let { Caption(it) }
    } else if (current == "sing-box-only") {
        Caption("Обычные VLESS, Trojan и Hysteria2 обрабатывает sing-box. Для VLESS Encryption и Mux.Cool используется Xray, для qWDTT — своё ядро.")
    }
    encryptedVlessDisclosure(state, current)?.let { Caption(it) }
    concordSpiderXDisclosure(state, current)?.let { Caption(it) }
}