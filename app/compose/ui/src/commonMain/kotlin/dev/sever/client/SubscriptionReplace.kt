package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

internal data class SubscriptionUrlPreview(
    val ticket: String, val before: Int, val after: Int, val retained: Int,
    val removed: Int, val added: Int, val rejected: Int, val duplicates: Int,
) {
    companion object {
        fun read(result: JsonElement): SubscriptionUrlPreview {
            val obj = result as? JsonObject ?: error("invalid response")
            fun count(key: String) = (obj[key] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
                ?: error("invalid response")
            val ticket = obj.text("ticket")?.takeIf { it.length in 1..128 } ?: error("invalid response")
            val before = count("before")
            val after = count("after").also { check(it > 0) }
            val retained = count("retained")
            val removed = count("removed")
            val added = count("added")
            check(retained <= minOf(before, after) && before - retained == removed && after - retained == added)
            return SubscriptionUrlPreview(ticket, before, after, retained, removed, added, count("rejected"), count("duplicates"))
        }
    }
}

// A native or platform exception can include a URL. Never display raw text from this workflow.
internal fun subscriptionReplacementError(error: Throwable): String {
    val safe = listOf(
        "Проверка устарела. Проверьте ссылку ещё раз.",
        "Нужна ссылка на обычную подписку HTTP или HTTPS.",
        "Подписка уже удалена.",
        "Эту ссылку уже использует другая подписка.",
        "Это уже текущая ссылка подписки.",
        "По новой ссылке нет поддерживаемых серверов.",
        "Не удалось загрузить список. Проверьте ссылку и интернет.",
        "Провайдер отклонил это устройство. Проверьте доступ к подписке.",
        "Замена затрагивает текущее подключение. Отключите VPN и попробуйте ещё раз.",
        "Дождитесь окончания подключения или отключения VPN.",
        "Не удалось сохранить новую ссылку. Старая подписка не изменена.",
    )
    return safe.firstOrNull { error.message?.contains(it) == true }
        ?: "Ответ не получен. Проверьте состояние подписки и повторите попытку."
}

private class ReplacementDraft {
    var url by mutableStateOf("")
    var reveal by mutableStateOf(false)
    var checking by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var preview by mutableStateOf<SubscriptionUrlPreview?>(null)
    var problem by mutableStateOf<String?>(null)
}

/** Can also be placed in compact subscription lists. The old token is never read for display. */
@Composable
internal fun SubscriptionReplaceAction(subscription: JsonObject, model: LunarisModel, label: String = "Заменить ссылку") {
    val id = subscription.text("id") ?: return
    if (subscription.text("kind") != "http") return
    var draft by remember(id) { mutableStateOf<ReplacementDraft?>(null) }
    val scope = rememberCoroutineScope()
    val close = {
        val current = draft
        if (current != null && !current.saving) {
            draft = null
            current.preview?.let { model.discardSubscriptionReplacement(id, it.ticket) }
        }
    }
    ChromeButton(label, { draft = ReplacementDraft() }, glyph = Glyph.Link,
        enabled = id !in model.subscriptionUpdates && "all" !in model.subscriptionUpdates)
    ChromeDialogHost(draft, close) { d ->
        val checked = d.preview
        ChromeDialog("Заменить ссылку", Glyph.Link, close,
            when { d.saving -> "Сохраняем…"; d.checking -> "Проверяем…"; checked != null -> "Заменить"; else -> "Проверить" },
            onConfirm = {
                if (draft === d && !d.checking && !d.saving) {
                    d.problem = null
                    if (checked == null) {
                        d.checking = true
                        scope.launch {
                            try {
                                val result = model.previewSubscriptionReplacement(id, d.url.trim())
                                if (draft === d) d.preview = result
                                else model.discardSubscriptionReplacement(id, result.ticket)
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { if (draft === d) d.problem = subscriptionReplacementError(e) }
                            finally { d.checking = false }
                        }
                    } else {
                        d.saving = true
                        scope.launch {
                            try {
                                val count = model.applySubscriptionReplacement(id, checked.ticket)
                                draft = null
                                model.notify("Ссылка заменена. Серверов: " + count + ".")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                d.preview = null
                                d.problem = subscriptionReplacementError(e)
                            } finally { d.saving = false }
                        }
                    }
                }
            },
            cancel = if (d.saving) null else "Отмена",
            enabled = !d.saving && !d.checking && (checked != null || d.url.isNotBlank()),
        ) {
            subscription.text("name")?.takeIf { it.isNotBlank() }?.let { Caption("Подписка: " + it) }
            if (checked == null) {
                val count = subscription.number("count")?.toInt() ?: 0
                Caption("Сейчас серверов: " + count + ". Сначала проверим новую ссылку. До вашего подтверждения подписка не изменится.")
                OutlinedTextField(d.url, {
                    d.url = it.take(25001)
                    d.problem = null
                }, Modifier.fillMaxWidth(), label = { Text("Новая ссылка подписки") }, singleLine = true,
                    enabled = !d.checking, isError = d.problem != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (d.reveal) VisualTransformation.None else PasswordVisualTransformation())
                if (d.url.isNotBlank()) ChromeButton(if (d.reveal) "Скрыть ссылку" else "Показать ссылку",
                    { d.reveal = !d.reveal })
                if (model.settings.flag("send_hwid")) Caption("При проверке HTTPS-провайдер получит ID установки для своего адреса и модель устройства.")
            } else {
                Text("Серверов сейчас: " + checked.before + ". По новой ссылке: " + checked.after + ".")
                if (checked.rejected > 0 || checked.duplicates > 0) Caption(
                    "Пропущено: неподдерживаемых записей " + checked.rejected + ", повторов " + checked.duplicates + ".")
                Caption("Сохранятся вместе с настройками: " + checked.retained + ". Новых серверов: " + checked.added + ".")
                if (checked.removed > 0) Text("Исчезнут из подписки: " + checked.removed +
                    ". У новой ссылки больше нет этих серверов.", color = MaterialTheme.colorScheme.error)
                Caption("Подключение не перезапустится.")
                if (!d.saving) ChromeButton("Изменить ссылку", {
                    model.discardSubscriptionReplacement(id, checked.ticket)
                    d.preview = null
                })
            }
            d.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** The Lite connection screen has no subscriptions tab. Share the same transactional editor
 * with the searchable connection settings instead of sending people to the full-edition UI. */
@Composable
internal fun SubscriptionReplaceSettingsEntry(state: JsonObject, model: LunarisModel) {
    val subscriptions = state.objects("subscriptions").filter { it.text("kind") == "http" }
    when (subscriptions.size) {
        0 -> Caption("Пока нет HTTP(S)-подписок, для которых можно заменить ссылку.")
        1 -> SubscriptionReplaceAction(subscriptions.single(), model, "Заменить ссылку подписки")
        else -> {
            var choosing by remember { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ChromeButton(if (choosing) "Скрыть список подписок" else "Заменить ссылку подписки",
                    { choosing = !choosing }, glyph = Glyph.Link)
                if (choosing) {
                    Caption("Выберите подписку:")
                    subscriptions.forEach { sub -> key(sub.text("id")) {
                        val name = sub.text("name")?.takeIf { it.isNotBlank() } ?: "Подписка"
                        SubscriptionReplaceAction(sub, model, name + " · серверов: " + (sub.number("count")?.toInt() ?: 0))
                    } }
                }
            }
        }
    }
}
