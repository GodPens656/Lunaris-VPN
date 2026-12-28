package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val WINDOWS_APP_PATHS = "desktop_excluded_app_paths"

@Composable
internal fun WindowsAppExclusions(model: LunarisModel, platform: AppPlatform, connected: Boolean) {
    val tun = model.settings.text("mode") == "tun"
    val selected = model.settings.strings(WINDOWS_APP_PATHS)
    Caption("Приложения без VPN")
    if (!tun) {
        Caption("Исключения программ доступны только в режиме TUN. Системный прокси не учитывает этот список. Сохранено: " + selected.size + ".")
    } else {
        Caption("Новые соединения выбранного .exe, перехваченные TUN, пойдут напрямую. Правило привязано к полному пути. Оно не отключает прокси в самой программе и не исключает системный DNS.")
        ChromeButton("Добавить приложение…", {
            platform.chooseWindowsExecutables { paths ->
                if (paths.isNotEmpty()) {
                    val updated = (model.settings.strings(WINDOWS_APP_PATHS) + paths).distinctBy { it.lowercase() }
                    model.save(WINDOWS_APP_PATHS, strings(updated))
                }
            }
        }, enabled = selected.size < 64)
        selected.forEach { path ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(path.substringAfterLast('\\'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Caption(path)
                }
                TextButton(onClick = { model.save(WINDOWS_APP_PATHS, strings(model.settings.strings(WINDOWS_APP_PATHS) - path)) },
                    modifier = Modifier.widthIn(min = 60.dp)) { Text("Убрать") }
            }
        }
        if (connected) Caption("Изменения списка вступят в силу при следующем подключении.")
    }
    Caption("На Windows постоянного Kill Switch пока нет: если служба или приложение закроется, интернет не блокируется.")
}
