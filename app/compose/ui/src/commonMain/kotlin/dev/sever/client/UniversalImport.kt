package dev.sever.client

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal enum class ImportKind { Empty, Subscription, Qwdtt, Servers, Invalid }
internal data class ImportInput(val kind: ImportKind, val text: String, val error: String? = null)

// Keep the backend authoritative for validation. Only distinguish formats that require
// different backend APIs; specifically never send a mixed list to an HTTP downloader.
internal fun identifyImport(input: String): ImportInput {
    val value = input.trim().trimStart('\uFEFF').trim()
    if (value.isEmpty()) return ImportInput(ImportKind.Empty, value)
    if (value.length > 2 * 1024 * 1024) return ImportInput(ImportKind.Invalid, value, "Слишком много данных для импорта.")
    if (value.startsWith("{")) return ImportInput(ImportKind.Servers, value)
    val lines = value.lineSequence().map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
    fun subscriptionType(line: String): ImportKind? = when {
        line.startsWith("qwdtt:", true) -> ImportKind.Qwdtt
        line.startsWith("http://", true) || line.startsWith("https://", true) -> ImportKind.Subscription
        line.startsWith("lunaris://import://", true) || line.startsWith("lunaris://import//", true) ->
            if (Regex("(?i)^lunaris://import:?//qwdtt(?::|%3a)").containsMatchIn(line)) ImportKind.Qwdtt
            else ImportKind.Subscription
        else -> null
    }
    if (lines.size == 1) {
        val single = lines.single()
        subscriptionType(single)?.let { return ImportInput(it, single) }
        if (single.startsWith("lunaris:", true)) return ImportInput(ImportKind.Invalid, value, "Ссылка Lunaris не распознана.")
    }
    if (lines.any { subscriptionType(it) != null || it.startsWith("lunaris:", true) }) {
        return ImportInput(ImportKind.Invalid, value, "Добавляйте каждую ссылку подписки или qWDTT отдельно, не смешивая её со списком серверов.")
    }
    return ImportInput(ImportKind.Servers, value)
}

internal fun importSafeError(message: String): String {
    // All details stay in the local dialog; URLs or accidental credentials from a
    // malformed upstream response must never appear in notices or rejection text.
    if (message.length > 300 || message.contains("://") ||
        message.any { it == '\r' || it == '\n' } || message.contains(Regex("(?i)(?:password|token|uuid|secret)\\s*[:=]"))) {
        return "Не удалось обработать ссылку. Проверьте её формат или получите новую у провайдера."
    }
    return message.ifBlank { "Не удалось добавить серверы. Проверьте ссылку." }
}

internal data class ImportOutcome(
    val added: Int, val duplicates: Int, val rejected: List<Pair<Int, String>>, val subscription: Boolean = false,
)

internal fun importOutcome(result: JsonObject): ImportOutcome = ImportOutcome(
    result.number("imported")?.toInt() ?: 0,
    result.number("duplicates")?.toInt() ?: 0,
    result.objects("rejected").mapNotNull { row ->
        val line = row.number("line")?.toInt() ?: return@mapNotNull null
        line to importSafeError(row.text("reason").orEmpty())
    },
)

internal fun importConnectionTarget(snapshot: JsonObject): String? {
    val profiles = snapshot.objects("profiles")
    if (snapshot.obj("settings").flag("auto_server")) {
        val source = snapshot.text("server_source") ?: "manual"
        val scoped = profiles.any { source == "all" || (it.text("source_id") ?: "manual") == source }
        if (!scoped) return null
        val sourceName = when (source) {
            "all" -> "все источники"
            "manual" -> "добавленные вручную"
            else -> (snapshot.objects("subscriptions") + snapshot.objects("builtin_sources"))
                .firstOrNull { it.text("id") == source }?.text("name") ?: "выбранный источник"
        }
        return "автовыбор · $sourceName"
    }
    return profiles.firstOrNull { it.text("key") == snapshot.text("selected") }
        ?.text("name")?.takeIf { it.isNotBlank() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UniversalImportDialog(
    initialLink: String?, model: LunarisModel, platform: AppPlatform, dismiss: () -> Unit,
) {
    var input by remember(initialLink) { mutableStateOf(initialLink.orEmpty()) }
    var name by remember(initialLink) { mutableStateOf("") }
    var adding by remember(initialLink) { mutableStateOf(false) }
    var readingQr by remember(initialLink) { mutableStateOf(false) }
    var error by remember(initialLink) { mutableStateOf<String?>(null) }
    var savedEmpty by remember(initialLink) { mutableStateOf(false) }
    var outcome by remember(initialLink) { mutableStateOf<ImportOutcome?>(null) }
    val detected = remember(input) { identifyImport(input) }
    val result = outcome
    val success = (result?.added ?: 0) > 0
    val idle = model.snapshot?.text("status") in listOf("disconnected", "error")
    val targetName = model.snapshot?.let(::importConnectionTarget)
    val connect = success && idle && targetName != null
    val typeIsSubscription = detected.kind in listOf(ImportKind.Subscription, ImportKind.Qwdtt)
    fun updateText(value: String) {
        input = value
        error = null
        outcome = null
        savedEmpty = false
    }
    val enabled = LocalDialogInteractive.current && !adding && !readingQr && !model.busy && model.snapshot != null
    // A block that has been partially imported remains visible. Editing the input
    // clears the report rather than silently discarding user text.
    val confirm = when {
        connect -> "Подключиться"
        success || savedEmpty -> "Готово"
        adding -> "Добавляем…"
        else -> "Добавить"
    }
    ChromeDialog("Добавить серверы", Glyph.Plus, { if (!adding && !readingQr) dismiss() }, confirm, {
        when {
            connect -> { dismiss(); model.connectAfterImport() }
            success || savedEmpty -> dismiss()
            else -> {
                adding = true
                error = null
                outcome = null
                if (typeIsSubscription) {
                    model.importSubscription(json(
                        "url" to JsonPrimitive(detected.text),
                        "name" to JsonPrimitive(name),
                        "kind" to JsonPrimitive(if (detected.kind == ImportKind.Qwdtt) "qwdtt" else "http"),
                    ), onResult = { added ->
                        adding = false
                        outcome = ImportOutcome(added.number("count")?.toInt() ?: 0, 0, emptyList(), true)
                    }, onError = { message, saved ->
                        adding = false
                        error = message
                        savedEmpty = saved
                    })
                } else {
                    model.importServers(detected.text, onResult = {
                        adding = false
                        outcome = importOutcome(it)
                    }, onError = { value -> adding = false; error = value })
                }
            }
        }
    }, cancel = if (success) "Позже" else "Отмена",
        enabled = enabled && (success || savedEmpty || detected.kind in
            listOf(ImportKind.Subscription, ImportKind.Qwdtt, ImportKind.Servers))) {
        if (!success && !savedEmpty) {
            Caption("Вставьте ссылку от провайдера, одну или несколько ссылок серверов либо локальный JSON. Тип определится автоматически.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChromeButton("Вставить", {
                    val pasted = platform.readImportClipboard()
                    if (pasted.isNullOrBlank()) error = "Буфер обмена пуст."
                    else updateText(pasted)
                }, glyph = Glyph.Copy, enabled = enabled)
                fun requestQr(camera: Boolean) {
                    readingQr = true
                    platform.readImportQr(camera) { scanned ->
                        readingQr = false
                        if (scanned.isNullOrBlank()) error = "QR-код не прочитан. Попробуйте другое фото или вставьте ссылку."
                        else updateText(scanned)
                    }
                }
                if (platform.canReadImportQr) ChromeButton("QR из фото", { requestQr(false) }, enabled = enabled)
                if (platform.canCaptureImportQr) ChromeButton("Камера", { requestQr(true) }, enabled = enabled)
            }
            ChromeField(input, { if (enabled) updateText(it) }, "Вставьте ссылку или конфигурацию", minLines = 3, maxLines = 7,
                invalid = detected.error != null || error != null)
            when (detected.kind) {
                ImportKind.Subscription -> ChromeBadge("Подписка")
                ImportKind.Qwdtt -> ChromeBadge("qWDTT")
                ImportKind.Servers -> ChromeBadge("Ссылки или локальный JSON")
                else -> Unit
            }
            detected.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            if (typeIsSubscription) ChromeField(name, { name = it.take(100) }, "Название (необязательно)")
            if (detected.kind == ImportKind.Subscription && model.settings.flag("send_hwid")) {
                Caption("Если это HTTPS-подписка, провайдеру будут отправлены ID установки (HWID) и модель устройства. Это можно отключить в настройках.")
            }
        }
        if (success) {
            Heading("Серверов добавлено: ${result?.added}")
            Caption(if (connect) "Подключение: " + targetName + "."
                else if (idle) "Серверы сохранены. Выберите сервер в списке, чтобы подключиться."
                else "Серверы сохранены. Текущее подключение не изменено.")
            if (result?.rejected?.isNotEmpty() == true) {
                ChromeButton("Исправить оставшиеся ссылки", { outcome = null }, enabled = enabled)
            }
        } else if (result != null && result.added == 0) {
            Text("Новые серверы не добавлены.", color = MaterialTheme.colorScheme.error)
        }
        result?.let {
            if (it.duplicates > 0) Caption("Уже есть в клиенте: ${it.duplicates}")
            if (it.rejected.isNotEmpty()) {
                Caption("Не добавлено: ${it.rejected.size}")
                it.rejected.take(20).forEach { (line, reason) ->
                    Text("Строка $line: $reason", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
                if (it.rejected.size > 20) Caption("И ещё ${it.rejected.size - 20} строк с ошибками.")
                Caption("Исправьте текст или запросите новую ссылку. Уже добавленные серверы сохранены.")
            }
        }
        if (savedEmpty) Caption("Подписка сохранена без серверов. Повторите обновление в разделе «Подписки»; не нужно добавлять её заново.")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
    }
}
