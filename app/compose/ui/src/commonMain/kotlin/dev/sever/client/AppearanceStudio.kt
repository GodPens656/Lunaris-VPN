package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private enum class StudioSection(val id: String, val title: String, val glyph: Glyph) {
    Mode("mode", "Режим и макет", Glyph.Settings),
    Theme("theme", "Тема", Glyph.Moon),
    Backgrounds("backgrounds", "Фоны", Glyph.Globe),
    Text("text", "Шрифты и значки", Glyph.Log),
    Motion("motion", "Анимации", Glyph.Refresh),
}

@Composable
internal fun AppearanceStudio(
    appearance: Appearance, desktop: Boolean, time: FloatState, flag: CountryFlag?,
    change: ((Appearance) -> Appearance) -> Unit, dismiss: () -> Unit,
    openTutorial: (() -> Unit)?, openLiteSettings: (() -> Unit)?,
    resetOpen: Boolean = false, changeReset: (Boolean) -> Unit = {},
) {
    val look = LocalChrome.current
    val interactive = LocalDialogInteractive.current
    var sectionId by rememberSaveable { mutableStateOf(StudioSection.Backgrounds.id) }
    val section = StudioSection.entries.firstOrNull { it.id == sectionId } ?: StudioSection.Backgrounds
    val holder = rememberSaveableStateHolder()
    fun update(transform: (Appearance) -> Appearance) {
        if (interactive && !resetOpen) change(transform)
    }
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center) {
        val scale = LocalDensity.current.fontScale
        val wide = desktop && maxWidth >= 920.dp * scale.coerceIn(1f, 1.15f) && maxHeight >= 530.dp
        val short = maxHeight < 540.dp
        val margin = if (wide) 18.dp else if (desktop) 8.dp else 0.dp
        val radius = if (desktop) 22.dp else 0.dp
        ChromeSurface(Modifier.padding(margin).widthIn(max = 1240.dp).fillMaxWidth()
            .heightIn(max = 900.dp).fillMaxHeight().testTag("appearance-studio"),
            radius = radius, color = look.popup.copy(alpha = 1f), highlights = false) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = if (wide) 22.dp else 14.dp, vertical = if (short) 6.dp else 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!wide) Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
                        .semantics { contentDescription = if (resetOpen) "Отменить сброс оформления" else "Назад" }
                        .chromeClick(enabled = interactive, role = Role.Button) { if (resetOpen) changeReset(false) else dismiss() },
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.graphicsLayer { rotationZ = 180f }) { LineIcon(Glyph.Arrow, 20.dp, look.accentInk) }
                    } else Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                        .background(look.accent.copy(alpha = .14f)), contentAlignment = Alignment.Center) {
                        LineIcon(Glyph.Moon, 23.dp, look.accentInk)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Оформление", Modifier.semantics { heading() }, color = look.ink,
                            fontSize = if (wide) 24.sp else 20.sp, lineHeight = 27.sp,
                            fontWeight = FontWeight.SemiBold)
                        if (wide) Caption("Настраивайте внешний вид и сразу смотрите результат")
                    }
                    if (wide) ChromeIconButton(Glyph.Close, "Закрыть студию",
                        { if (resetOpen) changeReset(false) else dismiss() }, enabled = interactive)
                }
                HorizontalDivider(color = look.line)
                if (resetOpen) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Сбросить оформление?", Modifier.semantics { heading() }, color = look.ink,
                                fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                            Text("Вернутся тема, фоны, шрифт, анимации и вид интерфейса по умолчанию для этой редакции.",
                                color = look.ink, fontSize = 14.sp, lineHeight = 20.sp)
                            Caption("Серверы, подписки, подключение, маршрутизация и другие настройки VPN останутся без изменений.")
                        }
                    }
                    HorizontalDivider(color = look.line)
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { changeReset(false) }, enabled = interactive) { Text("Отмена") }
                        Button(onClick = {
                            if (interactive) { change { Appearance() }; changeReset(false) }
                        }, enabled = interactive) { Text("Сбросить") }
                    }
                } else {
                    var shortPreview by rememberSaveable { mutableStateOf(false) }
                    val controls: @Composable (Modifier) -> Unit = { modifier ->
                        holder.SaveableStateProvider(section.id) {
                            Column(modifier.testTag("studio-controls").verticalScroll(rememberScrollState()).padding(
                                horizontal = if (wide) 20.dp else 14.dp, vertical = if (short) 6.dp else 14.dp),
                                verticalArrangement = Arrangement.spacedBy(11.dp)) {
                                if (short && shortPreview) StudioLivePreview(appearance, false, time, flag,
                                    Modifier.fillMaxWidth().testTag("studio-preview"))
                                StudioSectionControls(section, appearance, desktop, flag, ::update)
                            }
                        }
                    }
                    if (wide) {
                        Row(Modifier.weight(1f).fillMaxWidth()) {
                            Column(Modifier.weight(.21f).fillMaxHeight()
                                .padding(horizontal = 10.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                StudioSection.entries.forEach { tab ->
                                    StudioCategory(tab, tab == section, Modifier.fillMaxWidth(), compact = false) { sectionId = tab.id }
                                }
                                Spacer(Modifier.weight(1f))
                                openTutorial?.let { link ->
                                    TextButton(onClick = link, enabled = interactive) {
                                        LineIcon(Glyph.Globe, 16.dp, look.accentInk); Spacer(Modifier.width(6.dp))
                                        Text("Обучение", color = look.ink, fontSize = 13.sp)
                                    }
                                }
                            }
                            VerticalDivider(color = look.line)
                            controls(Modifier.weight(.43f).fillMaxHeight())
                            VerticalDivider(color = look.line)
                            Column(Modifier.weight(.36f).fillMaxHeight().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                StudioLivePreview(appearance, desktop, time, flag, Modifier.fillMaxWidth().testTag("studio-preview"))
                                Caption("Пример интерфейса. Предпросмотр не меняет выбранный сервер и не запускает VPN.")
                            }
                        }
                    } else {
                        // Short landscape windows keep the preview as an expandable strip,
                        // not a fixed canvas taking away the settings area.
                        if (short) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Предпросмотр", Modifier.weight(1f), color = look.ink,
                                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                TextButton(onClick = { shortPreview = !shortPreview }) { Text(if (shortPreview) "Скрыть" else "Показать") }
                            }
                        }
                        if (!short) Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
                            .heightIn(max = 180.dp)) {
                            StudioLivePreview(appearance, false, time, flag, Modifier.fillMaxWidth().testTag("studio-preview"))
                        }
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StudioSection.entries.forEach { tab ->
                                StudioCategory(tab, tab == section, compact = true) { sectionId = tab.id }
                            }
                        }
                        HorizontalDivider(color = look.line)
                        controls(Modifier.weight(1f).fillMaxWidth())
                    }
                    HorizontalDivider(color = look.line)
                    if (wide) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (openLiteSettings != null) TextButton(onClick = openLiteSettings, enabled = interactive) {
                                LineIcon(Glyph.Settings, 16.dp, look.accentInk); Spacer(Modifier.width(6.dp)); Text("Настройки подключения")
                            } else Caption("Изменения сохраняются автоматически.")
                            Spacer(Modifier.weight(1f))
                            StudioResetButton { changeReset(true) }
                            Button(onClick = dismiss, modifier = Modifier.widthIn(min = 120.dp).heightIn(min = 46.dp).testTag("studio-done"),
                                enabled = interactive) { Text("Готово") }
                        }
                    } else {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (short) 4.dp else 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.spacedBy(0.dp)) {
                                if (openLiteSettings != null) TextButton(onClick = openLiteSettings, enabled = interactive) {
                                    Text("Настройки подключения", fontSize = 12.sp)
                                }
                                if (openTutorial != null) TextButton(onClick = openTutorial, enabled = interactive) {
                                    Text("Обучение", fontSize = 12.sp)
                                }
                                StudioResetButton { changeReset(true) }
                            }
                            if (!short) Caption("Сохраняется автоматически")
                            Button(onClick = dismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("studio-done"),
                                enabled = interactive) { Text("Готово") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioCategory(tab: StudioSection, selected: Boolean, modifier: Modifier = Modifier,
    compact: Boolean, select: () -> Unit) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(12.dp)
    Row(modifier.clip(shape).background(if (selected) look.accent.copy(alpha = .15f) else Color.Transparent)
        .then(if (selected) Modifier.border(1.dp, look.accent.copy(alpha = .55f), shape) else Modifier)
        .testTag("studio-category-${tab.id}").chromeSelect(selected, role = Role.Tab, onClick = select)
        .heightIn(min = if (compact) 44.dp else 52.dp).padding(horizontal = 11.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        LineIcon(tab.glyph, 18.dp, if (selected) look.accentInk else look.muted)
        Text(tab.title, color = if (selected) look.accentInk else look.ink,
            fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StudioResetButton(reset: () -> Unit) {
    TextButton(onClick = reset, modifier = Modifier.testTag("studio-reset"),
        enabled = LocalDialogInteractive.current) {
        LineIcon(Glyph.Refresh, 15.dp, LocalChrome.current.muted)
        Spacer(Modifier.width(5.dp))
        Text("Сбросить оформление", fontSize = 12.sp, color = LocalChrome.current.ink)
    }
}

@Composable
private fun StudioHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, color = LocalChrome.current.ink,
        fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun StudioSubheading(title: String) {
    Text(title, color = LocalChrome.current.ink, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun StudioSectionControls(section: StudioSection, a: Appearance, desktop: Boolean, flag: CountryFlag?,
    change: ((Appearance) -> Appearance) -> Unit) {
    when (section) {
        StudioSection.Mode -> {
            StudioHeading("Режим и макет")
            Caption("Выберите, как будет выглядеть главный экран.")
            StudioGrid(listOf("standard", "lite")) { mode, modifier ->
                val lite = mode == "lite"
                StudioTile(if (lite) "Lite" else "Обычный", selected = a.liteMode == lite, modifier = modifier,
                    select = { change { it.copy(liteMode = lite) } }) { StudioModeIllustration(lite) }
            }
            if (!a.liteMode) {
                HorizontalDivider(color = LocalChrome.current.line)
                StudioSubheading("Навигация")
                Picker("Положение панели навигации", a.navigation, navigationOptions) { value ->
                    change { it.copy(navigation = value) }
                }
                StudioSwitch("Мини-кнопка подключения", a.showQuickConnect) { value -> change { it.copy(showQuickConnect = value) } }
            } else Caption("В Lite нет панели навигации и мини-кнопки. Их настройки сохраняются для обычного режима.")
        }
        StudioSection.Theme -> StudioThemeControls(a, change)
        StudioSection.Backgrounds -> StudioBackgroundControls(a, desktop, flag, change)
        StudioSection.Text -> {
            StudioHeading("Шрифты и значки")
            StudioSwitch("Пиксельный режим", a.pixelMode) { value -> change { it.copy(pixelMode = value) } }
            Caption("Пиксельные пейзажи и шрифт Minecraft · Monocraft.")
            if (a.pixelMode) Caption("Шрифт Minecraft · Monocraft выбран в пиксельном режиме. Ваш обычный шрифт сохранён.")
            else Picker("Шрифт", a.font, fontOptions) { value -> change { it.copy(font = value) } }
            StudioSubheading("Размер текста")
            StudioOptions(a.fontScale, fontSizes) { value -> change { it.copy(fontScale = value) } }
            HorizontalDivider(color = LocalChrome.current.line)
            StudioSubheading("Значки")
            StudioOptions(a.icons, iconOptions) { value -> change { it.copy(icons = value) } }
        }
        StudioSection.Motion -> {
            StudioHeading("Анимации")
            StudioSwitch("Анимации переходов и диалогов", a.animateTransitions) { value ->
                change { it.copy(animateTransitions = value) }
            }
            val lunar = if (a.liteMode) a.liteLake else a.moonCard || a.wallpaper == WallpaperMode.Moon
            val water = lunar || (!a.liteMode && if (a.showHall) a.showLandmarks else a.nature.supportsWaterMotion)
            if (water) StudioSwitch("Анимация воды", a.animateLandmarks) { value -> change { it.copy(animateLandmarks = value) } }
            else Caption("Анимация воды доступна для подходящих пейзажей. Ваш выбор сохранён.")
            HorizontalDivider(color = LocalChrome.current.line)
            StudioSubheading("Сезонное оформление")
            Picker("Новогоднее оформление", a.newYear.id, NewYearMode.entries.map { it.id to it.title }) { id ->
                change { it.copy(newYear = NewYearMode.entries.first { mode -> mode.id == id }) }
            }
        }
    }
}

@Composable
private fun StudioThemeControls(a: Appearance, change: ((Appearance) -> Appearance) -> Unit) {
    StudioHeading("Тема")
    val themes = listOf("glass" to "Фиолетовое", "material" to "Material", "amoled" to "AMOLED", "simple" to "Simple")
    StudioGrid(themes) { (id, label), modifier ->
        StudioTile(label, a.theme == id, modifier, select = { change { it.copy(theme = id) } }) {
            StudioThemeIllustration(id)
        }
    }
    StudioSubheading("Цветовая схема")
    StudioOptions(a.scheme, listOf("system" to "Как на устройстве", "light" to "Светлая", "dark" to "Тёмная"),
        enabled = a.theme != "amoled") { value -> change { it.copy(scheme = value) } }
    if (a.theme == "amoled") Caption("AMOLED всегда использует тёмную схему.")
    StudioSubheading("Акцентный цвет")
    AccentSwatches(a, change)
    HorizontalDivider(color = LocalChrome.current.line)
    Picker("Эффект", a.glass.id, GlassEffect.entries.map { it.id to it.title }) { id ->
        change { it.copy(glass = GlassEffect.entries.first { effect -> effect.id == id }) }
    }
}

@Composable
private fun StudioBackgroundControls(a: Appearance, desktop: Boolean, flag: CountryFlag?,
    change: ((Appearance) -> Appearance) -> Unit) {
    val look = LocalChrome.current
    val frozen = remember { mutableFloatStateOf(3f) }
    StudioHeading("Фон окна")
    if (a.liteMode) {
        StudioSwitch("Лунный пейзаж в Lite", a.liteLake) { value -> change { it.copy(liteLake = value) } }
    }
    if (!a.liteMode || !a.liteLake) {
        val wallpaper = a.effectiveWallpaper
        val options = WallpaperMode.entries.filterNot { a.liteMode && it == WallpaperMode.Moon }
        // Keep the principal four visual choices above the intensity and card controls.
        // If a less common wallpaper is already selected, it remains visible here.
        val main = listOf(WallpaperMode.Moon, WallpaperMode.Aurora, WallpaperMode.Waves, WallpaperMode.Stars)
            .filter { it in options }.let { candidates ->
                (if (wallpaper in candidates) candidates else (candidates.take(3) + wallpaper))
                    .distinct().let { shown -> (shown + options.filterNot { it in shown }).take(4) }
            }
        var expandedWallpapers by rememberSaveable { mutableStateOf(false) }
        StudioGrid(if (expandedWallpapers) main + options.filterNot { it in main } else main) { mode, modifier ->
            StudioTile(mode.title, wallpaper == mode, modifier, compact = !desktop,
                select = { if (mode != wallpaper) change { it.copy(wallpaper = mode) } }) {
                Box(Modifier.fillMaxWidth().height(if (desktop) 64.dp else 52.dp).background(look.base)) {
                    Wallpaper(mode, 1f, frozen)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { expandedWallpapers = !expandedWallpapers }) {
                Text(if (expandedWallpapers) "Скрыть дополнительные" else "Все обои (${options.size})",
                    color = look.accentInk, fontSize = 12.sp)
                Spacer(Modifier.width(6.dp))
                Box(Modifier.graphicsLayer { rotationZ = if (expandedWallpapers) 180f else 0f }) {
                    LineIcon(Glyph.Chevron, 14.dp, look.accentInk)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StudioSubheading("Интенсивность обоев")
            Spacer(Modifier.weight(1f))
            Text("${a.intensity}%", color = look.accentInk, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        }
        Slider(a.intensity.toFloat(), { value -> change { it.copy(intensity = value.roundToInt()) } },
            valueRange = 10f..100f, enabled = wallpaper != WallpaperMode.Off)
        if (!a.liteMode) StudioSwitch("Показывать флаг на фоне", a.showFlag) { value -> change { it.copy(showFlag = value) } }
    } else Caption("Другие обои доступны после отключения лунного пейзажа Lite.")
    if (!a.liteMode) {
        HorizontalDivider(color = look.line)
        StudioHeading("Карточка подключения")
        val card = if (a.moonCard) "moon" else if (a.showHall && a.showLandmarks) "country" else if (a.showHall) "hall" else "nature"
        StudioOptions(card, listOf("country" to "По стране сервера", "hall" to "Ратуша с флагом",
            "moon" to "Лунный пейзаж на карточке", "nature" to "Природный пейзаж")) { choice ->
            change { current -> when (choice) {
                "moon" -> current.copy(moonCard = true)
                "country" -> current.copy(moonCard = false, showHall = true, showLandmarks = true)
                "hall" -> current.copy(moonCard = false, showHall = true, showLandmarks = false)
                else -> current.copy(moonCard = false, showHall = false)
            } }
        }
        when (card) {
            "country" -> {
                Caption("Пейзаж определяется по флагу в названии сервера. Для остальных стран остаётся ратуша.")
                StudioPanoramaGallery(a, desktop, Modifier.fillMaxWidth(), flag = flag)
            }
            "hall" -> Caption("Ратуша с флагом выбранного сервера.")
            "moon" -> LiteLandscape(wide = true, lake = true, light = 1f, animateWater = false,
                modifier = Modifier.fillMaxWidth().aspectRatio(2.6f).clip(RoundedCornerShape(12.dp)))
            else -> {
                Picker("Пейзаж на карточке подключения", a.nature.id, NatureLandscape.entries.map { it.id to it.title }) { id ->
                    change { it.copy(nature = NatureLandscape.entries.first { scene -> scene.id == id }) }
                }
                if (a.nature != NatureLandscape.Default) NatureBackground(a.nature, a.pixelMode,
                    Modifier.fillMaxWidth().aspectRatio(2.5f).clip(RoundedCornerShape(12.dp)))
            }
        }
    } else Caption("В Lite используется отдельный главный экран. Настройки карточки обычного режима сохранены.")
}

@Composable
private fun StudioSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .chromeToggle(checked, Role.Switch, enabled = LocalDialogInteractive.current, onChange = change)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.weight(1f), color = LocalChrome.current.ink, fontSize = 13.sp, lineHeight = 18.sp)
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun StudioOptions(value: String, options: List<Pair<String, String>>, enabled: Boolean = true, select: (String) -> Unit) {
    val look = LocalChrome.current
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (id, label) ->
            val selected = value == id
            val shape = RoundedCornerShape(12.dp)
            Row(Modifier.clip(shape).background(if (selected) look.accent.copy(alpha = .14f) else look.field)
                .border(1.dp, if (selected) look.accentInk else look.line, shape)
                .chromeSelect(selected, enabled = enabled && LocalDialogInteractive.current, role = Role.RadioButton) { select(id) }
                .heightIn(min = 44.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selected) StudioCheck(look.accentInk)
                Text(label, fontSize = 13.sp, lineHeight = 17.sp, color = if (!enabled) look.muted else if (selected) look.accentInk else look.ink)
            }
        }
    }
}

@Composable
private fun <T> StudioGrid(items: List<T>, content: @Composable (T, Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 235.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) 1 else 2
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { item -> content(item, Modifier.weight(1f)) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun StudioTile(title: String, selected: Boolean, modifier: Modifier, compact: Boolean = false, select: () -> Unit,
    illustration: @Composable () -> Unit) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(12.dp)
    Column(modifier.clip(shape).background(look.field).border(if (selected) 1.5.dp else 1.dp,
        if (selected) look.accentInk else look.line, shape)
        .chromeSelect(selected, enabled = LocalDialogInteractive.current, role = Role.RadioButton, onClick = select)
        .padding(if (compact) 5.dp else 6.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))) {
            illustration()
            if (selected) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp)
                .background(look.primary, CircleShape), contentAlignment = Alignment.Center) { StudioCheck(look.onPrimary) }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 29.dp else 37.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = if (selected) look.accentInk else look.ink,
                fontSize = 13.sp, lineHeight = 17.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StudioCheck(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(size.width * .20f, size.height * .52f), Offset(size.width * .41f, size.height * .73f), stroke)
        drawLine(color, Offset(size.width * .41f, size.height * .73f), Offset(size.width * .82f, size.height * .27f), stroke)
    }
}

@Composable
private fun StudioThemeIllustration(theme: String) {
    val current = LocalChrome.current
    val dark = current.dark || theme == "amoled"
    val accent = if (theme == "glass") Color(if (dark) 0xFFAA9AFF else 0xFF5941B2) else Color(if (dark) 0xFF56D4AF else 0xFF167663)
    val sample = Chrome(theme, dark, accent, GlassEffect.Off)
    Box(Modifier.fillMaxWidth().height(70.dp).background(sample.base)) {
        Row(Modifier.fillMaxSize().padding(7.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Column(Modifier.width(30.dp).fillMaxHeight().background(sample.panel, RoundedCornerShape(5.dp)).padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(4) { i -> Box(Modifier.fillMaxWidth().height(5.dp).background(
                    if (i == 0) accent.copy(alpha = .75f) else sample.muted.copy(alpha = .3f), RoundedCornerShape(2.dp))) }
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.fillMaxWidth().weight(1f).background(sample.panel, RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(25.dp).border(2.dp, accent, CircleShape), contentAlignment = Alignment.Center) {
                        LineIcon(Glyph.Power, 15.dp, accent)
                    }
                }
                Box(Modifier.fillMaxWidth().height(9.dp).background(sample.field, RoundedCornerShape(3.dp)))
            }
        }
    }
}

@Composable
private fun StudioModeIllustration(lite: Boolean) {
    val look = LocalChrome.current
    Box(Modifier.fillMaxWidth().height(78.dp).background(look.base)) {
        if (lite) {
            LiteLandscape(wide = true, lake = true, light = 1f, animateWater = false, modifier = Modifier.matchParentSize())
            Box(Modifier.align(Alignment.Center).size(28.dp).background(Color(0xB2141830), CircleShape)
                .border(1.5.dp, Color(0xFFCAAFFF), CircleShape), contentAlignment = Alignment.Center) {
                LineIcon(Glyph.Power, 16.dp, Color(0xFFE0D4FF))
            }
        } else StudioThemeIllustration(look.theme)
    }
}

private val studioAccents = listOf(
    "#9B80F4" to "Лавандовый", "#5E9DF5" to "Синий", "#56D4AF" to "Мятный",
    "#E49CC2" to "Розовый", "#FFB76A" to "Тёплый", "#C7CDD4" to "Нейтральный"
)

@Composable
private fun AccentSwatches(a: Appearance, change: ((Appearance) -> Appearance) -> Unit) {
    val look = LocalChrome.current
    val default = if (look.violet) if (look.dark) Color(0xFFAA9AFF) else Color(0xFF5941B2)
        else if (look.dark) Color(0xFF56D4AF) else Color(0xFF167663)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        (listOf("" to "По умолчанию") + studioAccents).forEach { (hex, label) ->
            val color = if (hex.isEmpty()) default else Color(0xFF000000 or hex.removePrefix("#").toLong(16))
            val selected = a.accent.equals(hex, ignoreCase = true)
            Box(Modifier.size(46.dp).clip(CircleShape).border(if (selected) 2.dp else 1.dp,
                if (selected) look.accentInk else look.line, CircleShape).semantics {
                    contentDescription = "Акцент: $label"
                    if (selected) stateDescription = "Выбран"
                }.chromeSelect(selected, enabled = LocalDialogInteractive.current, role = Role.RadioButton) {
                    change { it.copy(accent = hex) }
                }.padding(4.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxSize().background(color, CircleShape), contentAlignment = Alignment.Center) {
                    if (selected) StudioCheck(if (color.luminance() > .35f) Color(0xFF16161C) else Color.White)
                }
            }
        }
    }
    var draft by rememberSaveable(a.accent) { mutableStateOf(a.accent) }
    val valid = draft.isEmpty() || Regex("#?[0-9A-Fa-f]{6}").matches(draft)
    ChromeField(draft, { input ->
        if (input.length <= 7) {
            draft = input
            if (input.isEmpty() || Regex("#?[0-9A-Fa-f]{6}").matches(input)) {
                val canonical = if (input.isEmpty()) "" else "#" + input.removePrefix("#").uppercase()
                change { it.copy(accent = canonical) }
            }
        }
    }, "#6244B4", invalid = !valid, keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii))
    Caption(if (valid) "Свой цвет · HEX" else "Введите 6 шестнадцатеричных цифр, например #6244B4.")
}

