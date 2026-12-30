package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject

internal enum class RecoveryStep(val label: String) {
    Import("Добавить подписку"), Servers("Выбрать другой сервер"), Retry("Повторить подключение"),
    Permission("Разрешить VPN"), Settings("Настройки подключения"), Service("Как исправить службу"),
    UpdateSubscription("Обновить подписку")
}

internal data class ConnectionRecovery(val message: String, val step: RecoveryStep, val updateSource: String? = null)

internal fun connectionRecovery(state: JsonObject, nowMillis: Long): ConnectionRecovery? {
    if (state.text("status") != "error") return null
    val code = connectionErrorCode(state)
    val profiles = state.objects("profiles")
    // For manual selection use the profile's actual source, even in All. For automatic
    // selection only a concrete selected source is sufficient evidence.
    val selectedProfile = profiles.firstOrNull { it.text("key") == state.text("selected") }
    val source = if (!state.obj("settings").flag("auto_server") && selectedProfile != null)
        selectedProfile.text("source_id")
    else state.text("server_source")
    val match = state.objects("subscriptions").firstOrNull { it.text("id") == source &&
        !source.isNullOrBlank() && source !in setOf("all", "manual") && it.text("kind") == "http" }
    val expired = match?.obj("userinfo")?.number("expire")?.let {
        it.isFinite() && it > 0 && it <= nowMillis / 1000.0
    } == true
    val expiryRelevant = expired && code !in setOf("https_failed", "device_settings", "system_proxy", "port_busy",
        "permission_denied", "service_incompatible",
        "traffic_blocked", "disconnect_failed", "requires_hybrid", "concord_reality_unsupported")
    val update = match?.text("id")?.takeIf {
        expiryRelevant || code == "no_servers" || code == "no_eligible_servers"
    }
    val canChoose = profiles.isNotEmpty()
    val missingStep = if (canChoose) RecoveryStep.Servers else RecoveryStep.Import
    val step = if (expiryRelevant) RecoveryStep.UpdateSubscription else when (code) {
        "no_servers", "no_target", "no_eligible_servers", "no_compatible_core", "all_cores_failed", "https_failed" -> missingStep
        "port_busy" -> RecoveryStep.Settings
        "permission_denied" -> if (state.text("platform") == "android") RecoveryStep.Permission else RecoveryStep.Retry
        "requires_hybrid", "concord_reality_unsupported" -> RecoveryStep.Settings
        "service_incompatible" -> if (state.text("platform") == "windows") RecoveryStep.Service else RecoveryStep.Retry
        else -> RecoveryStep.Retry
    }
    val message = if (expiryRelevant)
        "По данным подписки её срок действия истёк. Обновите подписку, чтобы получить текущие сведения; это не подтверждает причину ошибки."
    else when (code) {
        "no_eligible_servers" -> "Нет подходящих серверов для выбранного источника. Выберите другой сервер или проверьте настройки автоподбора."
        "servers_unreachable" -> "Выбранные серверы не отвечают. Проверьте подключение к интернету и попробуйте снова."
        "service_incompatible" -> "Проверьте установку службы Lunaris. Настройки VPN не будут изменены автоматически."
        "traffic_blocked" -> "VPN сообщает о блокировке трафика. Это действие не отключает защиту."
        "permission_denied" -> if (state.text("platform") == "android")
            "Нужно разрешение VPN в системном окне Android." else "Операционная система не выдала разрешение. Проверьте системный запрос."
        // Keep the existing known messages, with no arbitrary backend text.
        else -> liteConnectionFailure(code)
    }
    return ConnectionRecovery(message, step, update)
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionRecoveryPanel(
    model: LunarisModel, state: JsonObject, onImport: () -> Unit,
    onServers: () -> Unit, onSettings: () -> Unit, onReport: () -> Unit,
    now: () -> Long, showMessage: Boolean = true,
) {
    val recovery = connectionRecovery(state, now()) ?: return
    val enabled = !model.busy && !model.togglePending && !model.resetPending
    val updateSubscription: (String) -> Unit = { id ->
        val current = model.snapshot
        if (current != null && connectionRecovery(current, now())?.updateSource == id)
            model.updateSubscription(id) {
                val updated = model.snapshot?.objects("subscriptions")?.firstOrNull { it.text("id") == id }
                model.notify(if (updated == null || !updated.text("error").isNullOrBlank())
                    "Не удалось обновить подписку." else "Подписка обновлена. Теперь попробуйте подключиться.")
            }
    }
    val action: () -> Unit = when (recovery.step) {
        RecoveryStep.UpdateSubscription -> { { recovery.updateSource?.let(updateSubscription) } }
        RecoveryStep.Import -> onImport
        RecoveryStep.Servers -> onServers
        RecoveryStep.Settings -> onSettings
        RecoveryStep.Service -> onSettings
        else -> { { // An explicit new attempt, through the ordinary guarded VPN path.
            model.retryConnection(connectionErrorCode(state))
        } }
    }
    Column(Modifier.fillMaxWidth().testTag("connection-recovery"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (showMessage || recovery.step == RecoveryStep.UpdateSubscription) Caption(recovery.message)
        if (recovery.step == RecoveryStep.Service) Caption("Проверьте обновление клиента в настройках. При следующем подключении TUN Windows может запросить установку службы; разрешите её, если доверяете программе.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            ChromeButton(if (connectionErrorCode(state) == "disconnect_failed") "Повторить отключение" else recovery.step.label,
                action, primary = true, enabled = enabled &&
                    (recovery.step != RecoveryStep.UpdateSubscription ||
                        recovery.updateSource !in model.subscriptionUpdates && "all" !in model.subscriptionUpdates),
                modifier = Modifier.testTag("connection-recovery-primary"))
            recovery.updateSource?.takeUnless { recovery.step == RecoveryStep.UpdateSubscription }?.let { id ->
                ChromeButton("Обновить подписку", { updateSubscription(id) },
                    enabled = enabled && id !in model.subscriptionUpdates && "all" !in model.subscriptionUpdates)
            }
            if (connectionErrorCode(state) == "servers_unreachable" && state.objects("profiles").isNotEmpty())
                ChromeButton("Выбрать другой сервер", onServers, enabled = enabled)
            ChromeButton("Отчёт об ошибке", onReport, glyph = Glyph.Log)
        }
    }
}
