package dev.sever.client

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun LazyListScope.settings(
    model: LunarisModel, state: JsonObject, platform: AppPlatform, now: () -> Long, openAppearance: () -> Unit,
    openTutorial: (() -> Unit)?, requestReset: () -> Unit, openReserve: () -> Unit,
    query: String = "", changeQuery: (String) -> Unit = {},
) {
    val searching = settingSearchActive(query)
    val matches = findSettingEntries(query, platform.desktop, platform.mobileVpnControls != null, openTutorial != null)
    fun visible(id: String) = !searching || matches.any { it.section == id }
    fun hits(id: String) = matches.filter { it.section == id }
    // Give saved form drafts (including offscreen fields) a fresh identity after a successful reset.
    fun settingItem(id: String, body: @Composable LazyItemScope.() -> Unit) {
        if (visible(id) && (id != "settings-note" || !searching))
            item(key = "settings:${model.settingsGeneration}:$id", content = body)
    }
    // Search shares the first item's stable key so existing list navigation remains valid.
    item(key = "settings:${model.settingsGeneration}:appearance") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSearchHeader(query, changeQuery, matches)
            if (visible("appearance"))
                SettingsPanel("Оформление", Glyph.Moon, "Тема, обои, шрифт и навигация", openAppearance, Glyph.Arrow)
        }
    }
    if (openTutorial != null) settingItem("tutorial") {
        SettingsPanel("Обучение", Glyph.Globe, "Как добавить сервер и подключиться к VPN", openTutorial, Glyph.Arrow)
    }
    settingItem("connection") {
        SettingsSection(query, hits("connection"), "Подключение", Glyph.Shield, "Ядро, IPv6 и проверка соединения") {
            if (platform.desktop) SettingPicker(model, "Режим", "mode", connectionModes)
            SettingsTarget("core") { ConnectionCorePicker(model, state) }
            SettingPicker(model, "Тип подключения qWDTT", "qwdtt_mode",
                listOf("auto" to "Автоматически", "wg" to "WG · WireGuard", "raw" to "Raw"))
            SettingPicker(model, "Маскировка qWDTT · VK Teams", "qwdtt_teams_obfs",
                listOf("profile" to "Из профиля", "audio" to "Аудио", "video" to "Видео", "unified" to "Микс"))
            Caption("Изменения вступят в силу при следующем подключении qWDTT.")
            if (platform.desktop) {
                TextSetting(model, "Порт прокси", "mixed_port", numeric = true)
                TextSetting(model, "Порт управления", "api_port", numeric = true)
            }
            Toggle(model, "Поддержка IPv6", "ipv6")
            Toggle(model, "Проверять HTTPS при подключении", "verify_connection")
            SettingsTarget("probe-method") {
                ProbeMethodPicker(model, "Метод проверки серверов",
                    enabled = !state.flag("auto_selecting") || state.text("status") != "connecting", showHelp = true)
            }
            TextSetting(model, "Тайм-аут проверки сервера, с", "server_timeout_secs", numeric = true,
                help = "От 1 до 30 секунд, по умолчанию 5. При ускоренном автовыборе время ожидания Proxy GET зависит от задержки TCP/UDP и не превышает этот предел.")
            TextSetting(model, "Адрес проверки HTTPS", "probe_url")
            Toggle(model, "Пинг при запуске", "ping_on_start")
            Caption("Один раз проверяет обычные VPN-серверы выбранным методом после обновления подписок. Не подключает VPN. Без сети проверка пропускается.")
            SettingPicker(model, "Расход памяти ядра", "core_memory", listOf(
                "system" to "Автоматически", "balanced" to "Сбалансированный · 128 МиБ", "low" to "Экономный · 64 МиБ"))
            Caption(if (platform.desktop)
                "Мягкий ориентир для каждого основного Go-ядра, а не предел памяти приложения. Действует при следующем подключении. Экономный режим проверяет серверы при запуске по одному."
                else "Ориентир для sing-box и отдельного процесса Xray, не предел всего приложения. Встроенный Mihomo не поддерживает этот лимит. При меньшем бюджете одновременно проверяется меньше серверов.")
            if (model.settings.text("core") == "concord" && !model.settings.flag("automatic_core"))
                Caption("Concord написан на Rust: ограничение памяти для Go-ядер к нему не применяется.")
            if (platform.desktop) {
                TextSetting(model, "Путь к sing-box (необязательно)", "core_path")
                TextSetting(model, "Путь к Mihomo (необязательно)", "mihomo_path")
                Caption("При первом подключении через TUN или zapret 2 Windows запросит разрешение на установку общей службы Lunaris.")
            }
        }
    }
    settingItem("profile_transport") {
        SettingsSection(query, hits("profile_transport"), "Транспорт сервера", Glyph.Servers, "Фрагментация TLS и мультиплексирование") {
            ProfileTransportEditor(model, state)
        }
    }
    settingItem("routing") {
        SettingsSection(query, hits("routing"), "Маршрутизация", Glyph.Routing, "Домены, которые открываются без VPN") {
            Toggle(model, "Напрямую для доменов .ru, .su и .рф", "bypass_russian_domains")
            SettingsTarget("bypass_domains") {
                var entry by rememberSaveable { mutableStateOf(model.settings.strings("bypass_domains").joinToString("\n")) }
                Caption("Свои домены в обход VPN")
                ChromeField(entry, {
                    entry = it
                    model.save("bypass_domains", strings(it.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()), true)
                }, "example.com\nпример.рф", minLines = 5, maxLines = 7, invalid = "bypass_domains" in model.settingsErrors)
                Caption(model.settingsErrors["bypass_domains"]
                    ?: "По одному домену на строку, без https:// и путей. Домен и его поддомены будут открываться напрямую.")
            }
        }
    }
    if (platform.desktop) settingItem("desktop-app-exclusions") {
        SettingsSection(query, hits("desktop-app-exclusions"), "Приложения и защита", Glyph.Shield, "Исключения программ для TUN на Windows") {
            SettingsTarget("windows-apps") { WindowsAppExclusions(model, platform, state.text("status") in listOf("connected", "connecting")) }
        }
    }
    platform.mobileVpnControls?.let { mobile ->
        settingItem("mobile-vpn") {
            SettingsSection(query, hits("mobile-vpn"), "VPN на Android", Glyph.Shield, "Уведомление, батарея и защита трафика") {
                MobileVpnSettingsPanel(mobile)
            }
        }
    }
    settingItem("servers") {
        SettingsSection(query, hits("servers"), "Серверы", Glyph.Servers, "Автоподбор, резерв и исключения") {
            Toggle(model, "Автоподбор VPN-сервера", "auto_server")
            Toggle(model, "Ускоренный автовыбор", "fast_auto_server")
            Caption("При автовыборе ядра первым проверяется Mihomo. Перед Proxy GET основные серверы проверяются по TCP, Hysteria2 — по UDP. Резервные проверяются только при неудаче основных.")
            Toggle(model, "Не сменять автовыбранный сервер, если он работает", "keep_working_auto_server")
            Toggle(model, "Подбирать сервер заново при смене сети", "auto_server_on_network_change")
            if (model.settings.flag("auto_server_on_network_change")) {
                Caption("В новой сети автоподбор снова проверит основные серверы выбранного источника, даже если текущий работает.")
            }
            TextSetting(model, "Интервал автоподбора, минуты", "auto_server_minutes", numeric = true,
                help = "Как часто проверять серверы выбранного источника при включённом автоподборе. От 1 до 10 080 минут.")
            Toggle(model, "Автосортировка по пингу", "auto_sort_ping")
            SettingsTarget("server-reserve") { ReserveSettingsEntry(state, openReserve) }
            val sourceNames = state.objects("subscriptions").associate { it.text("id") to it.text("name") }
            Exclusions(model, "Исключения автоподбора", "server_exclusions", state.objects("profiles").map {
                it.text("key").orEmpty() to (it.text("name").orEmpty() + " · " + (sourceNames[it.text("source_id")] ?: "Вручную"))
            }) { name, modifier ->
                ServerName(name, fontSize = LocalTextStyle.current.fontSize, fontWeight = FontWeight.Normal, modifier = modifier)
            }
        }
    }
    if (platform.desktop) settingItem("tray") {
        SettingsSection(query, hits("tray"), "Окно и трей", Glyph.Tray, "Сворачивание и закрытие окна") {
            Toggle(model, "Сворачивать в трей", "minimize_to_tray")
            Toggle(model, "Оставлять в трее при закрытии окна", "close_to_tray")
        }
    }
    settingItem("dns") {
        SettingsSection(query, hits("dns"), "DNS", Glyph.Globe, "Выбор сервиса, протокол и Bootstrap DNS") {
            val cloudflare = model.settings.flag("cloudflare_dns")
            val automatic = model.settings.flag("auto_dns")
            val presets = state.objects("dns_presets").filter { cloudflare || it.text("id") != "cloudflare" }.map { entry ->
                // Older backends only supplied the resolver IP.
                if ("bootstrap_dns" in entry) entry
                else JsonObject(entry + ("bootstrap_dns" to entry.getValue("dns_server")))
            }
            val keys = listOf("dns_server", "bootstrap_dns", "dns_tls_name")
            var custom by remember { mutableStateOf(false) }
            val preset = presets.firstOrNull { preset -> keys.all { model.settings.text(it) == preset.text(it) } }
            Toggle(model, "Включить Cloudflare DNS", "cloudflare_dns")
            SettingsTarget("dns-selection") { Toggle(model, "Автоподбор DNS", "auto_dns") }
            state.text("active_dns")?.let { active ->
                val label = state.objects("dns_presets").find { it.text("id") == active }?.text("label")
                Caption("DNS текущего сеанса · ${label ?: active}")
            }
            if (!automatic) {
                Picker("DNS-сервис", if (custom) "custom" else preset?.text("id") ?: "custom",
                    presets.map { it.text("id").orEmpty() to it.text("label").orEmpty() } + ("custom" to "Свой вариант")) { id ->
                    custom = id == "custom"
                    presets.find { it.text("id") == id }?.let { entry ->
                        model.save(JsonObject(keys.associateWith { JsonPrimitive(entry.text(it).orEmpty()) }))
                    }
                }
            }
            SettingPicker(model, "Протокол DNS", "dns_kind", listOf("https" to "HTTPS", "tls" to "TLS", "udp" to "UDP"))
            if (automatic) {
                Caption("При подключении выбирается самый быстрый DNS вне списка исключений. Bootstrap DNS задаётся отдельно.")
                TextSetting(model, "Bootstrap DNS", "bootstrap_dns")
            } else if (custom || preset == null) {
                TextSetting(model, "IP-адрес DNS", "dns_server")
                TextSetting(model, "Bootstrap DNS", "bootstrap_dns")
                TextSetting(model, "TLS-имя DNS", "dns_tls_name")
            }
            if (state.text("status") in listOf("connected", "connecting")) {
                Caption("Изменения DNS вступят в силу при следующем подключении.")
            }
            Exclusions(model, "Исключения автоподбора DNS", "dns_exclusions",
                presets.filterNot { it.flag("manual_only") }.map { it.text("id").orEmpty() to it.text("label").orEmpty() })
        }
    }
    settingItem("subscription-updates") {
        SettingsSection(query, hits("subscription-updates"), "Обновление подписок", Glyph.Link, "При запуске и по расписанию") {
            Toggle(model, "Отправлять HWID", "send_hwid")
            Caption("Случайный стабильный ID установки, отдельный для каждого адреса провайдера, и модель устройства. Передаются только при загрузке HTTPS-подписок. Серийный номер, имя компьютера и другие личные данные не отправляются. Некоторые подписки требуют HWID. При отключении оба параметра не отправляются со следующего обновления.")
            SettingsTarget("subscription-replace") { SubscriptionReplaceSettingsEntry(state, model) }
            Toggle(model, "Обновлять подписки при запуске", "update_on_start")
            TextSetting(model, "Интервал обновления подписок, минуты", "update_minutes", numeric = true,
                help = "0 отключает автоматическое обновление.")
        }
    }
    settingItem("app-updates") {
        SettingsSection(query, hits("app-updates"), "Обновление приложения", Glyph.Refresh, "Версия " + state.text("version").orEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsTarget("app-update") {
                    ChromeButton(if (model.updateChecking) "Проверяем…" else "Проверить обновление",
                        { model.checkUpdates(true, now()) }, enabled = !model.updateChecking)
                }
                SettingsTarget("core-versions") {
                    ChromeButton("Проверить версии ядер", model::openCoreVersions,
                        glyph = Glyph.Refresh, enabled = !model.resetPending)
                }
            }
        }
    }
    settingItem("reset-settings") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ChromeButton("Сбросить настройки по умолчанию", requestReset, glyph = Glyph.Refresh,
                enabled = model.canResetSettings)
            if (!model.canResetSettings && !model.resetPending) Caption(resetUnavailableHint)
        }
    }
    settingItem("settings-note") { Caption("Настройки сохраняются автоматически.", Modifier.padding(top = 5.dp)) }
}

@Composable
private fun SettingsSection(query: String, matches: List<SettingSearchEntry>, title: String, glyph: Glyph, summary: String,
    content: @Composable ColumnScope.() -> Unit) {
    var ordinaryOpen by rememberSaveable { mutableStateOf(false) }
    var searchOpen by remember(query) { mutableStateOf(true) }
    val searching = settingSearchActive(query)
    val open = if (searching) searchOpen else ordinaryOpen
    val navigation = remember { SettingsSearchNavigation() }
    val angle by animateFloatAsState(if (open) 180f else 0f, tween(190))
    SettingsPanel(title, glyph, summary, {
        if (searching) searchOpen = !searchOpen else ordinaryOpen = !ordinaryOpen
    }, Glyph.Chevron, angle, open) {
        AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            CompositionLocalProvider(LocalSettingsSearchNavigation provides navigation.takeIf { searching }) {
                Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (searching) SettingsMatchLinks(matches, navigation)
                    content()
                }
            }
        }
    }
}

@Composable
private fun SettingsPanel(title: String, glyph: Glyph, summary: String, action: () -> Unit, indicator: Glyph,
    rotation: Float = 0f, expanded: Boolean? = null, content: @Composable () -> Unit = {}) {
    val look = LocalChrome.current
    ChromeSurface(Modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.fillMaxWidth().semantics {
                if (expanded != null) stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто"
            }.chromeClick(role = Role.Button, onClick = action)
                .heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(38.dp).background(look.accent.copy(alpha = 0.12f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center) {
                    LineIcon(glyph, color = look.accentInk)
                }
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                    Caption(summary)
                }
                Box(Modifier.graphicsLayer { rotationZ = rotation }) {
                    LineIcon(indicator, 17.dp, look.muted)
                }
            }
            content()
        }
    }
}

@Composable
private fun SettingPicker(model: LunarisModel, label: String, key: String,
    options: List<Pair<String, String>>, enabled: Boolean = true) = SettingsTarget(key) {
    Picker(label, model.settings.text(key).orEmpty(), options, enabled = enabled) { model.save(key, JsonPrimitive(it)) }
}

@Composable
private fun Toggle(model: LunarisModel, label: String, key: String, enabled: Boolean = true) = SettingsTarget(key) {
    val checked = model.settings.flag(key)
    Row(Modifier.fillMaxWidth().chromeToggle(checked, enabled = enabled) { model.save(key, JsonPrimitive(it)) }
        .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(22.dp))
        Text(label, fontSize = 13.sp, lineHeight = 17.sp)
    }
}

@Composable
private fun TextSetting(model: LunarisModel, label: String, key: String, numeric: Boolean = false, help: String? = null) = SettingsTarget(key) {
    var invalidNumber by remember(key) { mutableStateOf<String?>(null) }
    val value = invalidNumber ?: model.settings.text(key).orEmpty()
    val error = if (invalidNumber != null) "Введите целое число." else model.settingsErrors[key]
    Caption(label)
    ChromeField(value, {
        val next: JsonElement? = if (numeric) it.toIntOrNull()?.let(::JsonPrimitive) else JsonPrimitive(it)
        invalidNumber = if (next == null) it else null
        if (next != null) model.save(key, next, true)
    }, "", invalid = error != null, keyboard = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text))
    if (error != null) Text(error, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
    else if (help != null) Caption(help)
}

@Composable
private fun Exclusions(
    model: LunarisModel, label: String, key: String, options: List<Pair<String, String>>,
    nameContent: @Composable (String, Modifier) -> Unit = { name, modifier -> Text(name, modifier) },
) = SettingsTarget(key) {
    val selected = model.settings.strings(key).filter { id -> key != "dns_exclusions" || options.any { it.first == id } }
    fun change(id: String, exclude: Boolean) {
        if (key == "server_exclusions") {
            // Operate on this row only: subscription refresh can add other excluded servers meanwhile.
            model.command("set_server_exclusion", json("key" to JsonPrimitive(id), "excluded" to JsonPrimitive(exclude)))
        } else {
            val current = model.settings.strings(key)
            model.save(key, strings(if (exclude) (current + id).distinct() else current - id))
        }
    }
    Picker(label, "", options.filterNot { it.first in selected }, optionContent = { nameContent(it, Modifier) }) {
        change(it, true)
    }
    selected.forEach { id ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            nameContent(options.firstOrNull { it.first == id }?.second ?: "Нет в текущем списке", Modifier.weight(1f))
            TextButton(onClick = { change(id, false) }) { Text("Убрать") }
        }
    }
}
