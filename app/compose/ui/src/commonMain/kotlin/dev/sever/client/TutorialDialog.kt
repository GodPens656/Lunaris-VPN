package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class TourStep(
    val title: String, val section: String, val glyph: Glyph, val instruction: String, val tip: String,
)

private val steps = mapOf(
    TutorialPage.Import to TourStep("Добавьте профиль", "Подписки → Добавить", Glyph.Link,
        "Вставьте ссылку на подписку от вашего VPN-провайдера и нажмите «Добавить».",
        "Если у вас ссылка на один сервер, откройте «Серверы» → «Импорт» → «Вручную»."),
    TutorialPage.Server to TourStep("Выберите сервер", "Серверы", Glyph.Servers,
        "Найдите нужный сервер в списке и нажмите на его название.",
        "Не видите сервер? В поле «Источник» выберите «Все источники» и очистите поиск."),
    TutorialPage.Connection to TourStep("Включите VPN", "Подключение", Glyph.Power,
        "Нажмите кнопку питания. На пейзаже она находится справа внизу. Когда соединение установлено, замок на кнопке закроется.",
        "Чтобы отключиться, нажмите ту же кнопку ещё раз."),
    TutorialPage.Appearance to TourStep("Настройте внешний вид", "Настройки → Кастомизация", Glyph.Moon,
        "Откройте «Кастомизацию», чтобы выбрать фон, тему или шрифт. Сюда же ведёт значок луны на главном экране.",
        "Пройти обучение снова можно в «Настройки» → «Обучение». В Lite-режиме откройте значок луны."),
)

@Composable
internal fun TutorialHost(session: TutorialSession, available: Boolean) {
    ChromeDialogHost(session.page.takeIf { available }, session::closeForNow) { shown ->
        if (shown == TutorialPage.Invite) {
            ChromeDialog("Пройти обучение?", Glyph.Globe, session::decline, "Да", {
                if (session.page == TutorialPage.Invite) session.start()
            }, cancel = "Нет") {
                Text("Четыре коротких шага: от добавления первого сервера до подключения. Обучение не включает VPN и не меняет настройки.")
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .chromeToggle(session.dontRemind, Role.Checkbox, onChange = session::checkDontRemind)
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(session.dontRemind, onCheckedChange = null)
                    Text("Не напоминать")
                }
                Caption("Если нажать «Нет» без галочки, предложение появится при следующем запуске.")
                SaveNotice(session.saveFailed)
            }
        } else key(shown) {
            val step = steps.getValue(shown)
            val last = shown == TutorialPage.Appearance
            ChromeDialog(step.title, step.glyph, { session.back(shown) }, if (last) "Готово" else "Далее",
                { session.next(shown) }, cancel = if (shown == TutorialPage.Import) null else "Назад") {
                Caption("Шаг ${shown.ordinal} из ${steps.size} · ${step.section}",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Text(step.instruction, fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium)
                Caption(step.tip)
                SaveNotice(session.saveFailed)
                TextButton(onClick = session::closeForNow) { Text("Выйти из обучения") }
            }
        }
    }
}

@Composable
private fun SaveNotice(failed: Boolean) {
    if (failed) Text("Не удалось сохранить выбор. Повторите попытку или закройте окно до следующего запуска.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
}
