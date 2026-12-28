package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject

internal enum class CoreVersionStatus(val label: String) {
    Current("Актуальная версия"), Outdated("Есть новая версия"), Different("Версии различаются"),
    Missing("Не установлено"), Unknown("Не удалось сравнить"), Error("Не удалось проверить")
}

internal data class CoreVersionRow(
    val key: String, val name: String, val current: String?, val latest: String?,
    val status: CoreVersionStatus, val source: String?, val detail: String?,
)

internal fun JsonObject.coreVersionRows(): List<CoreVersionRow> = objects("results").mapNotNull { row ->
    val key = row.text("key")?.take(64) ?: return@mapNotNull null
    val name = row.text("name")?.takeIf { it.isNotBlank() }?.take(64) ?: return@mapNotNull null
    val current = row.text("current")?.takeIf { it.isNotBlank() }?.take(80)
    val latest = row.text("latest")?.takeIf { it.isNotBlank() }?.take(80)
    val status = when (row.text("status")) {
        "not_installed" -> CoreVersionStatus.Missing
        "error" -> CoreVersionStatus.Error
        "current" -> if (current != null && latest != null) CoreVersionStatus.Current else CoreVersionStatus.Unknown
        "outdated" -> if (current != null && latest != null) CoreVersionStatus.Outdated else CoreVersionStatus.Unknown
        "different" -> if (current != null && latest != null) CoreVersionStatus.Different else CoreVersionStatus.Unknown
        else -> CoreVersionStatus.Unknown
    }
    CoreVersionRow(key, name, if (status == CoreVersionStatus.Missing) null else current, latest,
        status, row.text("source")?.takeIf { it.isNotBlank() }?.take(80),
        row.text("detail")?.takeIf { it.isNotBlank() }?.take(220))
}.distinctBy { it.key }

@Composable
internal fun CoreVersionsDialog(model: LunarisModel) {
    val look = LocalChrome.current
    val result = model.snapshot?.obj("core_versions")
    val checking = model.coreVersionsChecking
    val rows = if (model.coreVersionsRequestFailed || model.coreVersionsRequesting) emptyList() else result?.coreVersionRows().orEmpty()
    ChromeDialog("Версии ядер", Glyph.Refresh, model::closeCoreVersions, "Закрыть", model::closeCoreVersions) {
        Caption("Сравнение с последними стабильными версиями из официальных источников. Ядра не скачиваются и не обновляются.")
        if (checking) {
            Text("Проверяем версии ядер…", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                fontSize = 14.sp, fontWeight = FontWeight.Medium)
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp).testTag("core-versions-progress"),
                color = look.accentInk, trackColor = look.line)
            Caption("Проверяем файлы на устройстве и последние релизы. Можно закрыть это окно.")
        } else {
            if (model.coreVersionsRequestFailed || result?.text("status") !in listOf("done", "error") || rows.isEmpty()) {
                Text("Не удалось получить версии ядер.", color = look.ink, fontWeight = FontWeight.Medium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Caption("Проверьте интернет или повторите попытку. Текущие ядра не изменены.")
            } else if (result?.text("status") == "error") {
                Caption("Проверка завершилась с ошибкой. Ниже только полученные сведения.")
            }
            rows.forEach { CoreVersionCard(it) }
            ChromeButton("Проверить ещё раз", model::checkCoreVersions, glyph = Glyph.Refresh,
                enabled = !model.resetPending)
        }
    }
}

@Composable
private fun CoreVersionCard(row: CoreVersionRow) {
    val look = LocalChrome.current
    val tone = when (row.status) {
        CoreVersionStatus.Current -> if (look.dark) Color(0xFF80E0B8) else Color(0xFF167663)
        CoreVersionStatus.Outdated, CoreVersionStatus.Different -> if (look.dark) Color(0xFFF9D293) else Color(0xFF815300)
        else -> look.muted
    }
    ChromeSurface(Modifier.fillMaxWidth().testTag("core-version-" + row.key), radius = 13.dp, color = look.field) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(row.name, color = look.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(8.dp).background(tone, CircleShape))
                Text(row.status.label, color = tone, fontWeight = FontWeight.Medium, fontSize = 13.sp)
            }
            Caption("На устройстве: " + (row.current ?: if (row.status == CoreVersionStatus.Missing) "Не установлено" else "Неизвестно"))
            Caption("Последняя стабильная: " + (row.latest ?: "Не удалось проверить"))
            row.source?.let { Caption(it) }
            row.detail?.let { Caption(it) }
        }
    }
}
