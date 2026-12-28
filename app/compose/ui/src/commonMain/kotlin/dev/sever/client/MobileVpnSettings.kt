package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

data class MobileVpnSettings(
    val showSpeed: Boolean = true, val holdWakeLock: Boolean = true,
    val bypassEnabled: Boolean = false, val excludedPackages: Set<String> = emptySet(),
    val guardOnFailure: Boolean = false,
)

data class LaunchableVpnApp(val id: String, val label: String)

interface MobileVpnControls {
    fun read(): MobileVpnSettings
    fun save(value: MobileVpnSettings)
    suspend fun restoreDefaults() {
        val defaults = MobileVpnSettings()
        save(defaults)
        check(read() == defaults)
    }
    fun releaseBlocker()
    suspend fun apps(): List<LaunchableVpnApp>
}

@Composable
internal fun MobileVpnSettingsPanel(platform: MobileVpnControls) {
    var values by remember(platform) { mutableStateOf(platform.read()) }
    var choose by remember { mutableStateOf(false) }
    fun save(next: MobileVpnSettings) { platform.save(next); values = next }
    SettingsTarget("mobile-speed") {
        MobileCheck("Скорость в уведомлении", values.showSpeed) { save(values.copy(showSpeed = it)) }
    }
    Caption("Показывать скорость отправки и загрузки через VPN.")
    SettingsTarget("mobile-wake") {
        MobileCheck("Не усыплять процессор при работе VPN", values.holdWakeLock) { save(values.copy(holdWakeLock = it)) }
    }
    Caption("Экран может погаснуть. Расход батареи может увеличиться.")
    SettingsTarget("mobile-apps") {
        MobileCheck("Исключать приложения из VPN", values.bypassEnabled) { save(values.copy(bypassEnabled = it)) }
    }
    if (values.bypassEnabled) {
        TextButton(onClick = { choose = true }) { Text("Выбрать приложения · " + values.excludedPackages.size) }
        Caption("Выбранные приложения будут выходить в интернет напрямую.")
    }
    SettingsTarget("mobile-guard") {
        MobileCheck("Kill-switch при сбое VPN", values.guardOnFailure) { save(values.copy(guardOnFailure = it)) }
    }
    Caption("Если оборвётся работающий туннель VLESS, Trojan или Hysteria2, Lunaris заблокирует трафик до переподключения или снятия блокировки здесь или в уведомлении. Сам Lunaris и выбранные исключения не блокируются. Это не системная защита Android: при остановке службы, отзыве разрешения или перезагрузке блокировка прекращается.")
    SettingsTarget("mobile-unblock") {
        TextButton(onClick = platform::releaseBlocker) { Text("Снять аварийную блокировку") }
    }
    Caption("Эта кнопка не отключает работающий VPN.")
    Caption("Изменения вступят в силу при следующем подключении.")
    if (choose) MobileAppPicker(platform, values.excludedPackages, { choose = false }) {
        save(values.copy(excludedPackages = it)); choose = false
    }
}

@Composable
private fun MobileCheck(label: String, value: Boolean, change: (Boolean) -> Unit) =
    MobileCheck(label, value, change, null)

@Composable
private fun MobileCheck(label: String, value: Boolean, change: (Boolean) -> Unit, detail: String?) {
    Row(Modifier.fillMaxWidth().toggleable(value = value, role = Role.Checkbox, onValueChange = change)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Checkbox(value, onCheckedChange = null)
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (detail != null) Caption(detail)
        }
    }
}

private val manualPackage = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

@Composable
private fun MobileAppPicker(platform: MobileVpnControls, original: Set<String>, dismiss: () -> Unit,
                            confirm: (Set<String>) -> Unit) {
    var selected by remember { mutableStateOf(original) }
    var listed by remember { mutableStateOf<List<LaunchableVpnApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    LaunchedEffect(platform) {
        try { listed = platform.apps() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true; listed = emptyList() }
    }
    val rows = remember(listed, selected, term) {
        val installed = listed.orEmpty()
        (installed + (selected - installed.map { it.id }.toSet()).sorted().map { LaunchableVpnApp(it, it) })
            .filter { it.id.contains(term, true) || it.label.contains(term, true) }
    }
    val manual = term.length <= 255 && manualPackage.matches(term) && term !in selected &&
        listed.orEmpty().none { it.id == term }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Без VPN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(query, { query = it.take(255) }, label = { Text("Название или имя пакета") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                if (listed == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Caption("Android не вернул список. Можно ввести имя пакета вручную.")
                if (manual) {
                    TextButton(onClick = { selected = selected + term; query = "" }, enabled = selected.size < 512) {
                        Text("Добавить пакет вручную")
                    }
                    Caption("Пакет должен быть установлен и виден Android.")
                }
                if (rows.isEmpty() && listed != null && !manual) Caption("Приложения не найдены.")
                if (selected.size >= 512) Caption("Можно исключить до 512 приложений.")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                    items(rows, key = { it.id }) { row ->
                        MobileCheck(row.label, row.id in selected, { checked ->
                            if (!checked) selected = selected - row.id
                            else if (selected.size < 512) selected = selected + row.id
                        }, if (row.id != row.label) row.id else null)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { confirm(selected) }) { Text("Готово") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } },
    )
}
