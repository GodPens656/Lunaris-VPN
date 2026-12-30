package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal data class SettingSearchEntry(
    val section: String,
    val target: String?,
    val label: String,
    val aliases: String = "",
    val platform: String = "all",
)

private fun entry(section: String, target: String?, label: String, aliases: String = "", platform: String = "all") =
    SettingSearchEntry(section, target, label, aliases, platform)

// A local, static UI index: never insert user-entered domains, paths, server names or secrets.
private val settingSearchIndex = listOf(
    entry("appearance", null, "Оформление", "внешний вид кастомизация тема фон обои шрифт иконки значки анимации режим lite лайт цвет"),
    entry("tutorial", null, "Обучение", "помощь инструкция как пользоваться настройка добавить vpn подключить"),
    entry("connection", null, "Подключение", "режим vpn впн"),
    entry("connection", "mode", "Режим", "туннель tun системный прокси тип подключения", "desktop"),
    entry("connection", "core", "Ядро", "ядра ядро автоподбор выбор ядра sing box sing-box xray mihomo concord", "all"),
    entry("connection", "qwdtt_mode", "Тип подключения qWDTT", "wireguard wg raw белые списки"),
    entry("connection", "qwdtt_teams_obfs", "Маскировка qWDTT · VK Teams", "аудио видео маскировка"),
    entry("connection", "mixed_port", "Порт прокси", "сокет socks http порт", "desktop"),
    entry("connection", "api_port", "Порт управления", "api", "desktop"),
    entry("connection", "ipv6", "Поддержка IPv6", "ip v6"),
    entry("connection", "server_timeout_secs", "Тайм-аут проверки сервера", "таймаут timeout пинг задержка секунды ожидание"),
    entry("connection", "verify_connection", "Проверять HTTPS при подключении", "проверка доступности интернета соединения"),
    entry("connection", "probe-method", "Метод проверки серверов", "пинг ping задержка скорость отклика proxy get проксигет incy icmp tcp"),
    entry("connection", "probe_url", "Адрес проверки HTTPS", "url адрес теста сети ping"),
    entry("connection", "ping_on_start", "Пинг при запуске", "ping автоматически проверять задержку запуск после открытия приложения"),
    entry("connection", "core_memory", "Расход памяти ядра", "память памятью озу ram экономия оперативная лимит"),
    entry("connection", "core_path", "Путь к sing-box", "файл ядра программа", "desktop"),
    entry("connection", "mihomo_path", "Путь к Mihomo", "файл ядра программа", "desktop"),
    entry("profile_transport", null, "Транспорт сервера", "протокол tls фрагментация мультиплексирование mux пакеты"),
    entry("routing", null, "Маршрутизация", "без vpn впн сайты домены исключения прокси напрямую"),
    entry("routing", "bypass_russian_domains", "Напрямую для доменов .ru, .su и .рф", "русские российские сайты без vpn впн"),
    entry("routing", "bypass_domains", "Свои домены в обход VPN", "сайт сайты сайтам адрес домен добавить убрать исключить исключение без vpn впн split tunnel"),
    entry("desktop-app-exclusions", "windows-apps", "Приложения без VPN", "приложение приложения программы exe исключение исключить без vpn впн напрямую split tunnel", "desktop"),
    entry("mobile-vpn", null, "VPN на Android", "приложение телефон защита батарея аккумулятор уведомление"),
    entry("mobile-vpn", "mobile-speed", "Скорость в уведомлении", "трафик скачать загрузка уведомления android шторка", "mobile"),
    entry("mobile-vpn", "mobile-wake", "Не усыплять процессор при работе VPN", "wake lock wakelock экран сон спящий режим батарея батареи батарею аккумулятор энергосбережение", "mobile"),
    entry("mobile-vpn", "mobile-apps", "Исключать приложения из VPN", "приложение приложения программа без vpn впн исключения напрямую split tunnel", "mobile"),
    entry("mobile-vpn", "mobile-guard", "Kill-switch при сбое VPN", "килл свитч kill switch защита интернет блокировка при обрыве", "mobile"),
    entry("mobile-vpn", "mobile-unblock", "Снять аварийную блокировку", "интернет не работает снять блок", "mobile"),
    entry("servers", null, "Серверы", "источник резервный сервер"),
    entry("servers", "auto_server", "Автоподбор VPN-сервера", "автовыбор автоматически быстрый сервер подключить лучший сервер"),
    entry("servers", "fast_auto_server", "Ускоренный автовыбор", "автоподбор быстрый mihomo задержка ядра"),
    entry("servers", "keep_working_auto_server", "Не сменять автовыбранный сервер, если он работает", "переключение сервер не менять стабильность"),
    entry("servers", "auto_server_on_network_change", "Подбирать сервер заново при смене сети", "wi-fi wifi мобильная сеть переключение"),
    entry("servers", "auto_server_minutes", "Интервал автоподбора, минуты", "таймер период проверка серверов"),
    entry("servers", "auto_sort_ping", "Автосортировка по пингу", "ping задержка сортировка быстрые сервера"),
    entry("servers", "server-reserve", "Резервные серверы", "запасные fallback hysteria2 qwdtt резерв"),
    entry("servers", "server_exclusions", "Исключения автоподбора", "исключить сервер не выбирать российский россия"),
    entry("tray", null, "Окно и трей", "свернуть приложение фоновый режим", "desktop"),
    entry("tray", "minimize_to_tray", "Сворачивать в трей", "значок область уведомлений windows", "desktop"),
    entry("tray", "close_to_tray", "Оставлять в трее при закрытии окна", "закрыть приложение фон windows", "desktop"),
    entry("dns", null, "DNS", "разрешение имен домены dns сервис"),
    entry("dns", "cloudflare_dns", "Включить Cloudflare DNS", "cloudflare 1.1.1.1"),
    entry("dns", "auto_dns", "Автоподбор DNS", "авто выбирать сервис подбор"),
    entry("dns", "dns-selection", "Выбор DNS-сервиса", "свой dns сервер ip адрес tls имя bootstrap dns"),
    entry("dns", "dns_kind", "Протокол DNS", "doh dot udp https tls"),
    entry("dns", "dns_exclusions", "Исключения автоподбора DNS", "отключить не выбирать dns"),
    entry("subscription-updates", null, "Обновление подписок", "подписки обновить"),
    entry("subscription-updates", "send_hwid", "Отправлять HWID", "идентификатор устройства модель телефона приватность конфиденциальность hardware id"),
    entry("subscription-updates", "subscription-replace", "Заменить ссылку подписки", "замена ссылки поменять изменить адрес адреса проверить новый url провайдер"),
    entry("subscription-updates", "update_on_start", "Обновлять подписки при запуске", "автоматически обновление подписки при открытии"),
    entry("subscription-updates", "update_minutes", "Интервал обновления подписок, минуты", "как часто период расписание"),
    entry("app-updates", null, "Обновление приложения", "версия клиента новая версия"),
    entry("app-updates", "app-update", "Проверить обновление", "апдейт новая версия приложения клиент скачать"),
    entry("app-updates", "core-versions", "Проверить версии ядер", "ядра актуальные новые версия ядра sing box xray mihomo concord"),
    entry("reset-settings", null, "Сбросить настройки по умолчанию", "восстановить заводские вернуть сброс reset")
)

private fun searchWords(value: String): List<String> =
    value.lowercase().replace('ё', 'е').map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("").split(' ').filter(String::isNotBlank)

internal fun settingSearchActive(query: String): Boolean = searchWords(query).isNotEmpty()

internal fun findSettingEntries(query: String, desktop: Boolean, mobile: Boolean, tutorial: Boolean): List<SettingSearchEntry> {
    val words = searchWords(query)
    if (words.isEmpty()) return emptyList()
    return settingSearchIndex.filter {
        (it.platform == "all" || it.platform == "desktop" && desktop || it.platform == "mobile" && mobile) &&
            (it.section != "mobile-vpn" || mobile) && (it.section != "tutorial" || tutorial)
    }.filter { entry ->
        val text = searchWords(entry.label + " " + entry.aliases).joinToString(" ")
        words.all { it in text }
    }
}

@Composable
internal fun SettingsSearchHeader(query: String, change: (String) -> Unit, matches: List<SettingSearchEntry>) {
    Column(Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChromeField(query, { change(it.take(160)) }, "Поиск настроек", Modifier.weight(1f).testTag("settings-search"), search = true)
            if (query.isNotEmpty()) Box(Modifier.size(48.dp).semantics { contentDescription = "Очистить поиск настроек" }
                .chromeClick(role = androidx.compose.ui.semantics.Role.Button) { change("") },
                contentAlignment = Alignment.Center) { LineIcon(Glyph.Close) }
        }
        if (settingSearchActive(query)) {
            if (matches.isEmpty()) {
                Text("Ничего не найдено", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Caption("Попробуйте «пинг», «батарея», «без VPN» или другое название настройки.")
            } else {
                Caption("Разделов: ${matches.map { it.section }.distinct().size}")
            }
        }
    }
}

// Active only while searching; the underlying control remains the single source of truth.
internal class SettingsSearchNavigation {
    val anchors = mutableMapOf<String, BringIntoViewRequester>()
}
internal val LocalSettingsSearchNavigation = staticCompositionLocalOf<SettingsSearchNavigation?> { null }

@Composable
internal fun SettingsTarget(id: String, body: @Composable () -> Unit) {
    val navigation = LocalSettingsSearchNavigation.current
    val requester = remember(id) { BringIntoViewRequester() }
    if (navigation != null) {
        DisposableEffect(navigation, id, requester) {
            navigation.anchors[id] = requester
            onDispose { if (navigation.anchors[id] === requester) navigation.anchors.remove(id) }
        }
    }
    val modifier = if (navigation == null) Modifier else Modifier.fillMaxWidth()
        .bringIntoViewRequester(requester).testTag("settings-target-$id")
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) { body() }
}

@Composable
internal fun SettingsMatchLinks(matches: List<SettingSearchEntry>, navigation: SettingsSearchNavigation) {
    val targets = matches.distinctBy { it.target }.filter { it.target != null }
    if (targets.isEmpty()) return
    val scope = rememberCoroutineScope()
    Caption("Перейти к настройке")
    for (entry in targets) {
        val target = entry.target ?: continue
        TextButton(onClick = {
            scope.launch { navigation.anchors[target]?.bringIntoView() }
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("settings-match-$target")) {
            Text(entry.label)
            Spacer(Modifier.width(6.dp))
            LineIcon(Glyph.Arrow, 16.dp)
        }
    }
}
