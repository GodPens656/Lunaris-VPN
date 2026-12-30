package dev.sever.client

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject

// Reports deliberately never retain or interpolate arbitrary diagnostics or profile data.
// This tracker retains only typed, allowlisted facts from engine snapshots in memory.
private val errorCodes = setOf("no_target", "no_servers", "no_eligible_servers", "servers_unreachable",
    "requires_hybrid", "concord_reality_unsupported", "no_compatible_core", "all_cores_failed",
    "https_failed", "device_settings", "system_proxy", "port_busy",
    "timeout", "permission_denied", "service_incompatible", "disconnect_failed", "traffic_blocked", "unknown")

internal fun connectionErrorCode(state: JsonObject): String =
    state.text("connection_error_code")?.takeIf { it in errorCodes } ?: "unknown"

private fun safeVersion(value: String?): String? =
    value?.takeIf { it.length <= 28 && Regex("v?[0-9]{1,4}(\\.[0-9]{1,4}){2}(\\+[0-9]{1,6})?").matches(it) }

private fun safeCore(value: String?): String? = when (value) {
    "sing-box-only", "sing_box", "singbox" -> "sing-box"
    "sing-box", "hybrid" -> "sing-box / Xray"
    "mihomo" -> "Mihomo"
    "concord" -> "Concord"
    "xray" -> "Xray"
    else -> null
}

private fun safeStage(state: JsonObject): String? {
    if (state.flag("core_selecting")) return when (state.text("automatic_core_stage")) {
        "Проверяем sing-box…" -> "Подбор ядра: sing-box"
        "Проверяем sing-box с фрагментацией…" -> "Подбор ядра: sing-box + фрагментация"
        "Проверяем sing-box с MUX…" -> "Подбор ядра: sing-box + MUX"
        "Проверяем Mihomo…" -> "Подбор ядра: Mihomo"
        "Проверяем Mihomo с MUX…" -> "Подбор ядра: Mihomo + MUX"
        "Проверяем Concord…" -> "Подбор ядра: Concord"
        "Проверяем sing-box / Xray…" -> "Подбор ядра: sing-box / Xray"
        "Проверяем sing-box / Xray с фрагментацией…" -> "Подбор ядра: sing-box / Xray + фрагментация"
        "Проверяем sing-box / Xray с MUX…" -> "Подбор ядра: sing-box / Xray + MUX"
        "Проверяем сохранённую конфигурацию…" -> "Проверка сохранённой конфигурации"
        else -> "Подбор ядра"
    }
    if (state.flag("auto_selecting")) return "Подбор сервера"
    return null
}

internal data class ConnectionAttemptReport(
    private val os: String,
    private val app: String?,
    private val mode: String,
    private val requested: String?,
    private val core: String?,
    private val versions: List<Pair<String, String>>,
    private val stages: List<String>,
    private val outcome: String,
    private val code: String?,
) {
    fun text(): String = buildString {
        appendLine("Lunaris VPN · отчёт о подключении")
        appendLine("Платформа: " + os)
        appendLine("Версия приложения: " + (app ?: "неизвестна"))
        appendLine("Режим: " + mode)
        appendLine("Выбор ядра: " + (requested ?: "неизвестен"))
        core?.let { appendLine("Подтверждённое ядро: " + it) }
        if (versions.isNotEmpty()) appendLine("Версии ядер: " + versions.joinToString(", ") { (name, version) -> "$name $version" })
        if (stages.isNotEmpty()) {
            appendLine("Наблюдавшиеся этапы (часть быстрых проверок могла не попасть в отчёт):")
            stages.forEach { appendLine("• " + it) }
        }
        append("Результат: " + outcome)
        code?.let {
            append("\nКод ошибки: " + it)
            append("\nПричина по данным клиента: " + liteConnectionFailure(it))
        }
    }
}

private fun attemptFacts(state: JsonObject, stages: List<String>, outcome: String, code: String?): ConnectionAttemptReport {
    val os = when (state.text("platform")) {
        "android" -> "Android"
        "windows" -> "Windows"
        else -> "неизвестна"
    }
    val settings = state.obj("settings")
    val mode = when {
        os == "Android" || settings.text("mode") == "tun" -> "Туннель"
        settings.text("mode") == "proxy" -> "Системный прокси"
        else -> "неизвестен"
    }
    val coreVersions = state.obj("cores")
    // These are the bundled version declarations, not a new local scan or Internet version check.
    val versions = listOf("sing-box" to "sing-box", "mihomo" to "Mihomo", "xray" to "Xray")
        .mapNotNull { (key, name) -> safeVersion(coreVersions.text(key))?.let { name to it } }
    val concordPackage = state.obj("concord_install")
    val concord = if (concordPackage.text("status") == "installed") {
        val version = concordPackage.text("version")
        safeVersion(version) ?: version?.takeIf {
            it.length <= 28 && Regex("FlClash [0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3} \\([0-9a-f]{7}\\)").matches(it)
        }
    } else null
    return ConnectionAttemptReport(os, safeVersion(state.text("version")), mode,
        if (state.flag("automatic_core")) "Автоматический" else safeCore(settings.text("core")),
        if (outcome == "Подключено") safeCore(state.text("effective_core")) else null,
        versions + listOfNotNull(concord?.let { "Concord" to it }), stages.toList(), outcome, code)
}

internal class ConnectionAttemptTracker {
    private var running = false
    private var stages = emptyList<String>()
    // Do not store snapshots: only an immutable report assembled from explicit known fields.
    var last: ConnectionAttemptReport? = null
        private set

    fun begin(state: JsonObject) {
        running = true
        stages = listOf("Запуск подключения")
        last = attemptFacts(state, stages, "Подключение выполняется", null)
    }

    fun observe(previous: JsonObject?, next: JsonObject) {
        val before = previous?.text("status")
        val status = next.text("status")
        if (status == "connecting") {
            if (!running) begin(next)
            val observed = safeStage(next)
            if (observed != null && observed != stages.lastOrNull())
                stages = (stages + observed).takeLast(12)
            last = attemptFacts(next, stages, "Подключение выполняется", null)
        } else if (status == "error" && (running || before != "error" ||
                previous?.let(::connectionErrorCode) != connectionErrorCode(next))) {
            // The engine may report an immediate failure without an intermediate connecting snapshot.
            last = attemptFacts(next, if (running) stages else if (before == "connected") listOf("Работа соединения") else emptyList(),
                "Ошибка", connectionErrorCode(next))
            running = false
            stages = emptyList()
        } else if (status == "connected" && (running || before != "connected")) {
            last = attemptFacts(next, if (running) stages else emptyList(), "Подключено", null)
            running = false
            stages = emptyList()
        } else if (status == "disconnected" && running) {
            last = attemptFacts(next, stages, "Подключение завершилось без соединения", null)
            running = false
            stages = emptyList()
        }
    }

    fun commandFailed(state: JsonObject) {
        if (!running) return
        last = attemptFacts(state, stages, "Не удалось выполнить подключение", "unknown")
        running = false
        stages = emptyList()
    }
}

@Composable
internal fun ConnectionReportDialog(report: String, close: () -> Unit, copy: () -> Unit) {
    ChromeDialog("Отчёт о последней попытке", Glyph.Log, close, "Скопировать", copy, cancel = "Закрыть") {
        Caption("Перед отправкой проверьте содержимое. Отчёт не включает адреса серверов, ссылки, параметры профиля, имя устройства и необработанный журнал.")
        Text(report, Modifier.testTag("connection-report-preview"), fontSize = 13.sp, lineHeight = 19.sp)
        Caption("Версии встроенных ядер указаны по данным приложения. Дополнительная проверка не запускается.")
    }
}
