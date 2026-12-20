package dev.sever.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sever.client.resources.Res
import dev.sever.client.resources.lunaris_brand
import kotlinx.serialization.json.*
import org.jetbrains.compose.resources.painterResource
import kotlin.math.ceil
import kotlin.math.roundToInt

private enum class Page(val title: String, val icon: Glyph) {
    Home("Подключение", Glyph.Shield), Servers("Серверы", Glyph.Servers),
    Subscriptions("Подписки", Glyph.Link), Settings("Настройки", Glyph.Settings), Logs("Журнал", Glyph.Log)
}

internal val probeMethods = listOf("tcp" to "TCP/UDP", "icmp" to "ICMP", "proxy" to "PROXY GET")
internal val connectionModes = listOf("proxy" to "Системный прокси", "tun" to "TUN · весь трафик")
private val statusLabels = mapOf(
    "disconnected" to "Отключено", "connected" to "Подключено", "connecting" to "Подключается…",
    "disconnecting" to "Отключается…", "error" to "Ошибка подключения"
)
private val navigationOptions = listOf("auto" to "Автоматически", "top" to "Сверху", "bottom" to "Снизу",
    "left" to "Слева", "right" to "Справа")
private val fontOptions = listOf("system" to "Системный", "sans" to "Без засечек",
    "serif" to "С засечками", "mono" to "Моноширинный")
private val fontSizes = listOf("90", "100", "110", "120").map { it to "$it%" }
private val iconOptions = listOf("normal" to "Обычные", "thin" to "Тонкие", "bold" to "Утолщённые")

internal data class Appearance(
    val theme: String = "material",
    val scheme: String = "system",
    val accent: String = "",
    val wallpaper: WallpaperMode = WallpaperMode.Waves,
    val intensity: Int = 100,
    val glass: GlassEffect = GlassEffect.Full,
    val animateTransitions: Boolean = true,
    val showFlag: Boolean = false,
    val showQuickConnect: Boolean = true,
    val liteMode: Boolean = false,
    val navigation: String = "auto",
    val font: String = "system",
    val fontScale: String = "100",
    val icons: String = "normal",
) {
    fun encode() = json(
        "theme" to JsonPrimitive(theme), "scheme" to JsonPrimitive(scheme),
        "accent" to JsonPrimitive(accent), "wallpaper" to JsonPrimitive(wallpaper.id),
        "intensity" to JsonPrimitive(intensity / 100f), "glass" to JsonPrimitive(glass.id),
        "animate_transitions" to JsonPrimitive(animateTransitions), "show_flag" to JsonPrimitive(showFlag),
        "show_quick_connect" to JsonPrimitive(showQuickConnect), "navigation" to JsonPrimitive(navigation),
        "lite_mode" to JsonPrimitive(liteMode),
        "font" to JsonPrimitive(font), "font_scale" to JsonPrimitive(fontScale), "icons" to JsonPrimitive(icons),
    ).toString()

    companion object {
        private val defaults = Appearance()

        fun decode(value: String?): Appearance {
            val data = runCatching { Json.parseToJsonElement(value.orEmpty()).jsonObject }.getOrNull() ?: return defaults
            fun option(key: String, allowed: List<Pair<String, String>>, fallback: String) =
                data.text(key)?.takeIf { value -> allowed.any { it.first == value } } ?: fallback
            fun flag(key: String, fallback: Boolean) = (data[key] as? JsonPrimitive)?.booleanOrNull ?: fallback
            return defaults.copy(
                theme = data.text("theme") ?: defaults.theme,
                scheme = data.text("scheme") ?: defaults.scheme,
                accent = data.text("accent") ?: defaults.accent,
                wallpaper = WallpaperMode.entries.firstOrNull { it.id == data.text("wallpaper") } ?: defaults.wallpaper,
                intensity = data.number("intensity")?.takeIf { it.isFinite() }
                    ?.coerceIn(0.1, 1.0)?.times(100)?.roundToInt() ?: defaults.intensity,
                glass = GlassEffect.entries.firstOrNull { it.id == data.text("glass") } ?: defaults.glass,
                animateTransitions = flag("animate_transitions", defaults.animateTransitions),
                showFlag = flag("show_flag", defaults.showFlag),
                showQuickConnect = flag("show_quick_connect", defaults.showQuickConnect),
                liteMode = flag("lite_mode", defaults.liteMode),
                navigation = option("navigation", navigationOptions, defaults.navigation),
                font = option("font", fontOptions, defaults.font),
                fontScale = option("font_scale", fontSizes, defaults.fontScale),
                icons = option("icons", iconOptions, defaults.icons),
            )
        }
    }
}

@Composable
fun LunarisApp(
    client: Client,
    platform: AppPlatform,
    now: () -> Long,
    openSettings: Int = 0,
    animateWallpaper: Boolean = true,
    windowAppearance: @Composable (Boolean, Color, Color) -> Unit = { _, _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val model = remember(client) { LunarisModel(client, scope) }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var search by rememberSaveable { mutableStateOf("") }
    var appearance by remember(platform) { mutableStateOf(Appearance.decode(platform.readAppearance())) }
    var appearanceOpen by rememberSaveable { mutableStateOf(false) }
    var importMode by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val snackbars = remember { SnackbarHostState() }
    LaunchedEffect(model.retry) { model.poll(now) }
    LaunchedEffect(openSettings) { if (openSettings > 0) page = Page.Settings }
    LaunchedEffect(model.notice) {
        val message = model.notice ?: return@LaunchedEffect
        snackbars.showSnackbar(message)
        model.clearNotice(message)
    }
    LaunchedEffect(model.importLink) { if (model.importLink != null) platform.reveal() }
    SideEffect {
        if (model.snapshot != null) platform.windowPreferences(
            model.settings.flag("minimize_to_tray"), model.settings.flag("close_to_tray")
        )
    }

    val dark = appearance.theme == "amoled" || when (appearance.scheme) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    val violet = appearance.theme == "glass"
    val accent = accentColor(appearance.accent) ?: if (dark) {
        if (violet) Color(0xFFAA9AFF) else Color(0xFF399D83)
    } else {
        if (violet) Color(0xFF5941B2) else Color(0xFF167663)
    }
    val glass = appearance.glass
    val iconWidth = when (appearance.icons) { "thin" -> 1.15f; "bold" -> 2.15f; else -> 1.55f }
    val look = remember(appearance.theme, dark, accent, glass, iconWidth) {
        Chrome(appearance.theme, dark, accent, glass, iconWidth)
    }
    windowAppearance(look.dark, look.base, look.ink)
    val snapshot = model.snapshot
    val profiles = snapshot?.objects("profiles").orEmpty()
    val selected = snapshot?.text("selected")
    val profile = profiles.find { it.text("key") == selected }
    val selectedName = profile?.text("name")?.takeIf { appearance.showFlag && !appearance.liteMode }
    val flag = remember(selectedName) { selectedName?.let(::firstServerFlag) }
    val wallpaperTime = rememberWallpaperTime(animateWallpaper && appearance.wallpaper != WallpaperMode.Off)
    val status = snapshot?.text("status")
    val choosing = snapshot?.flag("auto_selecting") == true
    val hasTarget = profile != null || (model.settings.flag("auto_server") && profiles.isNotEmpty())
    val canToggle = snapshot != null && !model.togglePending && !model.busy && status != "disconnecting" &&
        (status == "connected" || status == "connecting" || (hasTarget && !choosing))
    val openAppearance = { appearanceOpen = true }
    val family = when (appearance.font) {
        "sans" -> FontFamily.SansSerif
        "serif" -> FontFamily.Serif
        "mono" -> FontFamily.Monospace
        else -> FontFamily.Default
    }
    val density = LocalDensity.current
    val fontDensity = remember(density, appearance.fontScale) {
        Density(density.density, density.fontScale * appearance.fontScale.toInt() / 100f)
    }
    val typography = remember(family) { Typography().withFontFamily(family) }
    MaterialTheme(colorScheme = look.scheme(), typography = typography, shapes = Shapes(
        small = RoundedCornerShape(11.dp), medium = RoundedCornerShape(17.dp),
        large = RoundedCornerShape(look.radius), extraLarge = RoundedCornerShape(28.dp)
    )) {
        CompositionLocalProvider(
            LocalChrome provides look, LocalContentColor provides look.ink, LocalDensity provides fontDensity,
            LocalScreenTransitions provides appearance.animateTransitions,
        ) {
            GlassScene(appearance.wallpaper, appearance.intensity / 100f, wallpaperTime, flag, platform.desktop) {
                val wide = maxWidth >= 680.dp
                val narrowSidebar = maxWidth <= 900.dp
                val sidePadding = if (wide) 32.dp else 14.dp
                val navigation = if (appearance.navigation == "auto") {
                    if (wide) "left" else "bottom"
                } else appearance.navigation
                if (appearance.liteMode) {
                    val caption = snapshot?.text("error")?.takeIf { status == "error" }
                        ?: when {
                            choosing -> "Подбираем сервер…"
                            snapshot == null -> model.startupError ?: "Загрузка…"
                            !hasTarget && status != "connected" -> "Сервер не выбран"
                            else -> statusLabels[status] ?: "Отключено"
                        }
                    val sidebar = if (navigation == "left" || navigation == "right") {
                        sidebarWidth(narrowSidebar, compact = !wide)
                    } else 0.dp
                    LiteConnectionScreen(platform.desktop, sidePadding, sidebar, status, caption, canToggle,
                        model, snackbars, openAppearance)
                    return@GlassScene
                }
                val mobileBottom = !platform.desktop && navigation == "bottom"
                val overlayBottom = mobileBottom && look.glass
                var bottomBarHeight by remember { mutableIntStateOf(0) }
                val overlayPadding = if (overlayBottom) with(LocalDensity.current) { bottomBarHeight.toDp() } else 0.dp
                val safeInsets = WindowInsets.safeDrawing
                val screenInsets = if (mobileBottom) {
                    safeInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
                } else safeInsets
                Row(Modifier.fillMaxSize().windowInsetsPadding(screenInsets)) {
                    if (navigation == "left") Sidebar(page, snapshot?.text("version"), narrowSidebar, !wide) { page = it }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Header(page, snapshot, canToggle, appearance.showQuickConnect, model::toggleConnection, sidePadding, wide,
                            if (platform.desktop && model.settings.flag("minimize_to_tray")) platform::minimize else null,
                            openAppearance)
                        if (navigation == "top") HorizontalNavigation(page) { page = it }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            if (snapshot == null) {
                                Column(Modifier.align(Alignment.Center).padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val error = model.startupError
                                    if (error == null) {
                                        CircularProgressIndicator(Modifier.size(25.dp), strokeWidth = 2.dp)
                                        Caption("Открываем защищённое хранилище…")
                                    } else {
                                        Text(error)
                                        ChromeButton("Повторить", model::retry)
                                    }
                                }
                            } else PageContent(page, appearance.animateTransitions) { destination ->
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                    LazyColumn(
                                        Modifier.widthIn(max = 1100.dp).fillMaxWidth().fillMaxHeight(),
                                        contentPadding = PaddingValues(start = sidePadding, end = sidePadding,
                                            bottom = 24.dp + overlayPadding),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        when (destination) {
                                            Page.Home -> {
                                                home(model, snapshot, profile, platform, now, canToggle, { page = Page.Servers })
                                                servers(model, snapshot, null, {}, { importMode = "manual" }, { confirmation = it })
                                            }
                                            Page.Servers -> servers(model, snapshot, search, { search = it },
                                                { importMode = "manual" }, { confirmation = it })
                                            Page.Subscriptions -> subscriptions(model, snapshot, platform, now,
                                                { importMode = "subscription" }, { confirmation = it })
                                            Page.Settings -> settings(model, snapshot, platform, now, openAppearance)
                                            Page.Logs -> item("log") { ConnectionLog(snapshot.strings("logs")) }
                                        }
                                    }
                                }
                            }
                            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter)
                                .padding(start = 12.dp, end = 12.dp, bottom = overlayPadding))
                            if (overlayBottom) HorizontalNavigation(page,
                                Modifier.align(Alignment.BottomCenter).onSizeChanged { bottomBarHeight = it.height },
                                bottomInset = true) { page = it }
                        }
                        if (navigation == "bottom" && !overlayBottom) {
                            HorizontalNavigation(page, bottomInset = mobileBottom) { page = it }
                        }
                    }
                    if (navigation == "right") Sidebar(page, snapshot?.text("version"), narrowSidebar, !wide) { page = it }
                }
            }
            val mode = importMode
            val link = model.importLink
            val importRequest = if (link != null) "subscription" to link else mode?.let { it to null }
            val dismissImport = {
                model.importLink = null
                importMode = null
            }
            ChromeDialogHost(importRequest, dismissImport) { (initialMode, initialLink) ->
                ImportDialog(initialMode, initialLink, model, dismissImport)
            }
            ChromeDialogHost(confirmation, { confirmation = null }) { (message, action) ->
                ChromeDialog(message, Glyph.Trash, { confirmation = null }, "Удалить",
                    { confirmation = null; action() }, cancel = "Отмена") {
                    Caption("Активное подключение к удаляемому серверу будет остановлено.")
                }
            }
            val dismissAppearance = { appearanceOpen = false }
            ChromeDialogHost(Unit.takeIf { appearanceOpen }, dismissAppearance) {
                AppearanceDialog(appearance.copy(glass = glass), platform.desktop, wallpaperTime, flag, { update ->
                    val next = update(appearance)
                    if (next != appearance) {
                        appearance = next
                        platform.saveAppearance(next.encode())
                    }
                }, dismissAppearance)
            }
            ChromeDialogHost(model.update, { model.update = null }) { update ->
                ChromeDialog("Доступно обновление", Glyph.Down, { model.update = null }, "Скачать", {
                    model.command("download_app_update", arg("version", update.text("version").orEmpty())) { model.update = null }
                }, cancel = "Позже", enabled = !model.busy) {
                    Text("Lunaris client " + update.text("version").orEmpty())
                    update.text("asset_name")?.let { Caption(it) }
                }
            }
        }
    }
}

private fun Typography.withFontFamily(family: FontFamily) = copy(
    displayLarge = displayLarge.copy(fontFamily = family),
    displayMedium = displayMedium.copy(fontFamily = family),
    displaySmall = displaySmall.copy(fontFamily = family),
    headlineLarge = headlineLarge.copy(fontFamily = family),
    headlineMedium = headlineMedium.copy(fontFamily = family),
    headlineSmall = headlineSmall.copy(fontFamily = family),
    titleLarge = titleLarge.copy(fontFamily = family),
    titleMedium = titleMedium.copy(fontFamily = family),
    titleSmall = titleSmall.copy(fontFamily = family),
    bodyLarge = bodyLarge.copy(fontFamily = family),
    bodyMedium = bodyMedium.copy(fontFamily = family),
    bodySmall = bodySmall.copy(fontFamily = family),
    labelLarge = labelLarge.copy(fontFamily = family),
    labelMedium = labelMedium.copy(fontFamily = family),
    labelSmall = labelSmall.copy(fontFamily = family),
)

@Composable
private fun PageContent(page: Page, animated: Boolean, content: @Composable (Page) -> Unit) {
    val pagerState = rememberPagerState(initialPage = page.ordinal) { Page.entries.size }
    val focusManager = LocalFocusManager.current
    var contentHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(page, animated) {
        if (contentHasFocus) focusManager.clearFocus()
        if (animated) {
            // The pager can be composed during the responsive layout's measure pass.
            withFrameNanos { }
            pagerState.animateScrollToPage(
                page.ordinal,
                animationSpec = tween(300, easing = CubicBezierEasing(0f, 0f, 0.58f, 1f)),
            )
        } else {
            pagerState.requestScrollToPage(page.ordinal)
        }
    }
    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize().clipToBounds()
            .onFocusChanged { contentHasFocus = it.hasFocus }.focusGroup(),
        userScrollEnabled = false,
        key = { Page.entries[it] },
    ) { index -> content(Page.entries[index]) }
}

@Composable
private fun Header(page: Page, snapshot: JsonObject?, canToggle: Boolean, showQuickConnect: Boolean,
    toggle: () -> Unit, horizontal: Dp, wide: Boolean,
    minimize: (() -> Unit)?, appearance: () -> Unit) {
    val look = LocalChrome.current
    val status = snapshot?.text("status")
    Row(Modifier.fillMaxWidth().padding(horizontal = horizontal, vertical = if (wide) 23.dp else 15.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(page.title, Modifier.weight(1f), color = look.ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = if (wide) 32.sp else 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.75).sp)
        val buttonSize = if (wide) 40.dp else 36.dp
        if (showQuickConnect && snapshot != null) {
            val caption = if (snapshot.flag("auto_selecting")) "Автоподбор…" else
                statusLabels[status] ?: "Отключено"
            MiniPowerButton(status, caption, canToggle, toggle, buttonSize)
        }
        if (minimize != null) ChromeIconButton(Glyph.Tray, "Свернуть в трей", minimize, size = buttonSize)
        ChromeIconButton(Glyph.Moon, "Кастомизация", appearance, size = buttonSize)
    }
}

@Composable
private fun LiteConnectionScreen(
    desktop: Boolean, sidePadding: Dp, sidebar: Dp, status: String?, caption: String, canToggle: Boolean,
    model: LunarisModel, snackbars: SnackbarHostState, openAppearance: () -> Unit,
) {
    val snapshot = model.snapshot
    val source = snapshot?.text("server_source")
    val subscriptionId = snapshot?.objects("subscriptions")?.find {
        it.text("id") == source && it.text("kind") != "qwdtt"
    }?.text("id")
    val updating = subscriptionId != null &&
        (subscriptionId in model.subscriptionUpdates || "all" in model.subscriptionUpdates)
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val cardWidth = (maxWidth - sidebar).coerceAtMost(1100.dp) - sidePadding * 2 - connectionCardPadding(desktop) * 2
        val size = (connectionOrbSize(cardWidth, desktop) * 1.5f)
            .coerceAtMost((minOf(maxWidth, maxHeight) - 42.dp).coerceAtLeast(0.dp))
        PowerOrb(status, canToggle, model::toggleConnection, Modifier.align(Alignment.Center), size, caption)
        Box(Modifier.align(Alignment.TopStart).padding(horizontal = sidePadding, vertical = 15.dp)) {
            ChromeIconButton(Glyph.Refresh, if (updating) "Обновляем подписку…" else "Обновить подписку", {
                subscriptionId?.let { model.updateSubscription(it) { model.notify("Подписка обновлена.") } }
            }, size = 48.dp, enabled = subscriptionId != null && !updating)
        }
        Box(Modifier.align(Alignment.TopEnd).padding(horizontal = sidePadding, vertical = 15.dp)) {
            ChromeIconButton(Glyph.Moon, "Кастомизация", openAppearance, size = 48.dp)
        }
        SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp))
    }
}

private fun sidebarWidth(narrow: Boolean, compact: Boolean) = when {
    compact -> 56.dp
    narrow -> 184.dp
    else -> 234.dp
}

@Composable
private fun Sidebar(page: Page, version: String?, narrow: Boolean, compact: Boolean, select: (Page) -> Unit) {
    val look = LocalChrome.current
    val width = sidebarWidth(narrow, compact)
    if (compact) {
        ChromeSurface(Modifier.width(width).fillMaxHeight(), radius = 0.dp) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                NavigationItems(page, horizontal = false, small = true, select = select)
            }
        }
        return
    }
    ChromeSurface(Modifier.width(width).fillMaxHeight()
        .padding(start = if (look.glass) 16.dp else 0.dp, top = if (look.glass) 16.dp else 0.dp,
            bottom = if (look.glass) 16.dp else 0.dp),
        radius = if (look.glass) 30.dp else 0.dp) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 22.dp)) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).chromeClick(role = Role.Button) { select(Page.Home) }
                .padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(Res.drawable.lunaris_brand), null, Modifier.size(40.dp))
                Column {
                    Text("Lunaris", fontSize = 23.sp, fontWeight = FontWeight.SemiBold, lineHeight = 24.sp)
                    Text("client", fontSize = 10.sp, letterSpacing = 3.sp, color = look.muted, lineHeight = 13.sp)
                }
            }
            Spacer(Modifier.height(30.dp))
            NavigationItems(page, horizontal = false, small = false, select = select)
            Spacer(Modifier.weight(1f))
            if (version != null) Caption("Версия $version", Modifier.padding(start = 12.dp))
        }
    }
}

@Composable
private fun HorizontalNavigation(
    page: Page, modifier: Modifier = Modifier, bottomInset: Boolean = false, select: (Page) -> Unit,
) {
    val look = LocalChrome.current
    val bar = if (bottomInset) {
        val surface = if (look.glass) modifier else modifier.background(look.panel)
        surface.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
    } else modifier
    ChromeSurface(bar.fillMaxWidth().padding(horizontal = if (look.glass) 8.dp else 0.dp)
        .padding(bottom = if (look.glass) 8.dp else 0.dp),
        radius = if (look.glass) 26.dp else 0.dp) {
        NavigationItems(page, horizontal = true, small = true, modifier = Modifier.padding(5.dp), select = select)
    }
}

@Composable
private fun NavigationItems(
    page: Page, horizontal: Boolean, small: Boolean, modifier: Modifier = Modifier, select: (Page) -> Unit,
) {
    val look = LocalChrome.current
    val spacing = if (small) 0.dp else 6.dp
    val duration = if (LocalScreenTransitions.current) 300 else 0
    val position by animateFloatAsState(page.ordinal.toFloat(),
        tween(duration, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)))
    val tabs = modifier.fillMaxWidth().drawWithCache {
        val count = Page.entries.size
        val gap = spacing.toPx()
        val width = if (horizontal) size.width / count else size.width
        val height = if (horizontal) size.height else (size.height - gap * (count - 1)) / count
        val fill = if (look.glass) Brush.verticalGradient(
            listOf(look.accent.copy(alpha = if (look.dark) 0.30f else 0.14f),
                look.accent.copy(alpha = if (look.dark) 0.50f else 0.28f)), endY = height.coerceAtLeast(1f),
        ) else SolidColor(look.lens)
        val corner = CornerRadius(16.dp.toPx())
        val strokeWidth = 1.dp.toPx()
        val stroke = Stroke(strokeWidth)
        onDrawBehind {
            if (width <= strokeWidth || height <= strokeWidth) return@onDrawBehind
            val x = if (!horizontal) 0f else if (layoutDirection == LayoutDirection.Rtl) {
                (count - 1 - position) * width
            } else position * width
            val y = if (horizontal) 0f else position * (height + gap)
            translate(x, y) {
                drawRoundRect(fill, size = Size(width, height), cornerRadius = corner)
                drawRoundRect(look.accent.copy(alpha = 0.32f), Offset(strokeWidth / 2, strokeWidth / 2),
                    Size(width - strokeWidth, height - strokeWidth), corner, style = stroke)
            }
        }
    }
    if (horizontal) {
        Row(tabs) {
            Page.entries.forEach { destination ->
                NavigationItem(destination, page == destination, small, Modifier.weight(1f)) { select(destination) }
            }
        }
    } else Column(tabs, verticalArrangement = Arrangement.spacedBy(spacing)) {
        Page.entries.forEach { destination ->
            NavigationItem(destination, page == destination, small, Modifier.fillMaxWidth()) { select(destination) }
        }
    }
}

@Composable
private fun NavigationItem(page: Page, selected: Boolean, small: Boolean, modifier: Modifier, action: () -> Unit) {
    val look = LocalChrome.current
    val duration = if (LocalScreenTransitions.current) 170 else 0
    val ink by animateColorAsState(if (selected) look.accentInk else look.muted, tween(duration))
    val outline = if (!selected) look.muted else if (look.dark) Color.White else Color.Black
    val fill = if (selected) look.accent else Color.Unspecified
    val shape = RoundedCornerShape(16.dp)
    Box(modifier.clip(shape)
        .chromeSelect(selected, role = Role.Tab, onClick = action)) {
        if (small) {
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 1.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                LineIcon(page.icon, 20.dp, outline, fill)
                Spacer(Modifier.height(3.dp))
                Text(page.title, fontSize = 9.sp, lineHeight = 11.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = ink)
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 15.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
                LineIcon(page.icon, 20.dp, outline, fill)
                Text(page.title, color = ink, fontSize = 13.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ChromeSurface(modifier.fillMaxWidth()) {
        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun Caption(value: String, modifier: Modifier = Modifier) {
    Text(value, modifier, fontSize = 11.sp, lineHeight = 16.sp, color = LocalChrome.current.muted)
}

@Composable
private fun ConnectionLog(lines: List<String>) {
    val look = LocalChrome.current
    val text = remember(lines) { lines.joinToString("\n").ifEmpty { "Записей пока нет." } }
    Panel {
        BasicTextField(
            value = text,
            onValueChange = {},
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Журнал подключения" },
            readOnly = true,
            textStyle = TextStyle(color = look.ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp),
        )
    }
}

@Composable
internal fun Heading(value: String) {
    Text(value, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Picker(
    label: String, value: String, options: List<Pair<String, String>>, modifier: Modifier = Modifier,
    enabled: Boolean = true, optionContent: @Composable (String) -> Unit = { Text(it) },
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        if (label.isNotEmpty()) Caption(label, Modifier.padding(bottom = 4.dp))
        Box {
            val look = LocalChrome.current
            ChromeSurface(Modifier.fillMaxWidth(), radius = 12.dp, color = look.field) {
                val angle by animateFloatAsState(if (expanded) 180f else 0f, tween(190))
                Row(Modifier.fillMaxWidth().chromeClick(enabled && options.isNotEmpty(), role = Role.DropdownList) {
                    expanded = true
                }.heightIn(min = 40.dp).padding(horizontal = 11.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(options.firstOrNull { it.first == value }?.second ?: "Выбрать",
                        color = if (enabled) look.ink else look.muted, fontSize = 12.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Box(Modifier.graphicsLayer { rotationZ = angle }) {
                        LineIcon(Glyph.Chevron, 15.dp, look.muted)
                    }
                }
            }
            DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 360.dp),
                shape = RoundedCornerShape(look.radius), containerColor = look.popup,
                border = androidx.compose.foundation.BorderStroke(1.dp, look.line)) {
                options.forEach { (key, name) ->
                    DropdownMenuItem(text = { optionContent(name) }, onClick = { expanded = false; onSelect(key) })
                }
            }
        }
    }
}

private fun accentColor(value: String) =
    value.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { Color(0xFF000000 or it) }

@Composable
private fun AppearanceDialog(
    appearance: Appearance, desktop: Boolean, time: FloatState, flag: CountryFlag?,
    change: ((Appearance) -> Appearance) -> Unit, dismiss: () -> Unit,
) {
    val look = LocalChrome.current
    ChromeDialog("Кастомизация", Glyph.Moon, dismiss, "Готово", dismiss) {
        AppearanceSwitch("Lite режим", appearance.liteMode) { checked -> change { it.copy(liteMode = checked) } }
        Picker("Анимированные обои", appearance.wallpaper.id, WallpaperMode.entries.map { it.id to it.title }) { id ->
            change { it.copy(wallpaper = WallpaperMode.entries.first { mode -> mode.id == id }) }
        }
        val previewShape = RoundedCornerShape(13.dp)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val preview = if (desktop) Modifier.fillMaxWidth().height(94.dp) else Modifier.height(136.dp).aspectRatio(9f / 16f)
            Box(preview.clip(previewShape).background(look.base).border(1.dp, look.line, previewShape)) {
                FlagBackdrop(flag, portrait = !desktop, Modifier.matchParentSize(), blurRadius = 32.dp)
                Wallpaper(appearance.wallpaper, appearance.intensity / 100f, time)
            }
        }
        Caption("Интенсивность обоев · ${appearance.intensity}%")
        Slider(appearance.intensity.toFloat(), { value -> change { it.copy(intensity = value.roundToInt()) } },
            valueRange = 10f..100f, enabled = appearance.wallpaper != WallpaperMode.Off)
        AppearanceSwitch("Показывать флаг на фоне", appearance.showFlag) { checked -> change { it.copy(showFlag = checked) } }
        AppearanceSwitch("Мини-кнопка подключения", appearance.showQuickConnect) { checked ->
            change { it.copy(showQuickConnect = checked) }
        }
        HorizontalDivider()
        Picker("Оформление", appearance.theme,
            listOf("glass" to "Фиолетовое", "material" to "Material", "amoled" to "AMOLED", "simple" to "Simple")) { theme ->
            change { it.copy(theme = theme) }
        }
        Picker("Цветовая схема", appearance.scheme,
            listOf("system" to "Как на устройстве", "light" to "Светлая", "dark" to "Тёмная")) { scheme ->
            change { it.copy(scheme = scheme) }
        }
        val effects = GlassEffect.entries
        Picker("Эффект", appearance.glass.id, effects.map { it.id to it.title }) { id ->
            change { it.copy(glass = effects.first { effect -> effect.id == id }) }
        }
        Caption("Акцентный цвет")
        ChromeField(appearance.accent, { color -> if (color.length <= 7) change { it.copy(accent = color) } }, "#6244B4")
        HorizontalDivider()
        AppearanceSwitch("Анимации переходов и диалогов", appearance.animateTransitions) { checked ->
            change { it.copy(animateTransitions = checked) }
        }
        Picker("Положение панели навигации", appearance.navigation, navigationOptions) { position ->
            change { it.copy(navigation = position) }
        }
        Picker("Значки", appearance.icons, iconOptions) { style -> change { it.copy(icons = style) } }
        Picker("Шрифт", appearance.font, fontOptions) { font -> change { it.copy(font = font) } }
        Picker("Размер текста", appearance.fontScale, fontSizes) { scale -> change { it.copy(fontScale = scale) } }
    }
}

@Composable
private fun AppearanceSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).chromeToggle(checked, Role.Switch, onChange = change)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 13.sp)
        Switch(checked, onCheckedChange = null)
    }
}

private fun LazyListScope.home(
    model: LunarisModel, state: JsonObject, profile: JsonObject?, platform: AppPlatform, now: () -> Long,
    canToggle: Boolean, onServers: () -> Unit,
) {
    val status = state.text("status")
    val zapret = profile?.text("protocol") == "zapret2"
    item {
        ConnectionCard(model, state, profile, platform.desktop, canToggle, onServers)
    }
    state.text("error")?.let { error ->
        item { Panel { Text(error, fontSize = 13.sp, color = MaterialTheme.colorScheme.error) } }
    }
    if (profile?.text("protocol") == "qwdtt") {
        item("qwdtt-vk") {
            QwdttVkAuthCard(model, status, profile.flag("qwdtt_teams_only"))
        }
    }
    item {
        val stats = state.obj("stats")
        val seconds = stats.number("duration")?.toInt() ?: 0
        val sessionTime = listOf(seconds / 3600, seconds % 3600 / 60, seconds % 60)
            .joinToString(":") { it.toString().padStart(2, '0') }
        BoxWithConstraints {
            val mobile = maxWidth < 520.dp
            if (zapret) {
                Metric("Время сессии", sessionTime, Glyph.Clock, Modifier.fillMaxWidth(), mobile)
            } else if (mobile && !LocalChrome.current.glass) {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Metric("Отправлено", formatBytes(stats.number("upload")), Glyph.Up, Modifier.weight(1f), true)
                        Metric("Получено", formatBytes(stats.number("download")), Glyph.Down, Modifier.weight(1f), true)
                    }
                    Metric("Время сессии", sessionTime, Glyph.Clock, Modifier.fillMaxWidth(), true)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (mobile) 6.dp else 12.dp)) {
                    Metric("Отправлено", formatBytes(stats.number("upload")), Glyph.Up, Modifier.weight(1f), mobile)
                    Metric("Получено", formatBytes(stats.number("download")), Glyph.Down, Modifier.weight(1f), mobile)
                    Metric("Время сессии", sessionTime, Glyph.Clock, Modifier.weight(1f), mobile)
                }
            }
        }
    }
    item {
        Panel {
            if (zapret) {
                Caption("Локальная стратегия zapret 2 · HTTPS GET")
            } else if (platform.desktop) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Picker("Способ подключения", model.settings.text("mode").orEmpty(), connectionModes, Modifier.weight(1f)) {
                        model.save("mode", JsonPrimitive(it))
                    }
                    Picker("Способ проверки задержки", model.settings.text("latency_method").orEmpty(), probeMethods,
                        Modifier.weight(1f), status !in listOf("connecting", "disconnecting")) {
                        model.save("latency_method", JsonPrimitive(it))
                    }
                }
                Caption("Режим изменится при следующем подключении. Для TUN и zapret 2 достаточно один раз разрешить установку службы Lunaris.")
            } else Picker("Способ проверки задержки", model.settings.text("latency_method").orEmpty(), probeMethods,
                enabled = status !in listOf("connecting", "disconnecting")) {
                model.save("latency_method", JsonPrimitive(it))
            }
        }
    }
    val current = state.objects("subscriptions").find { it.text("id") == profile?.text("source_id") }
    if (current != null && current.text("kind") != "qwdtt") {
        item {
            Panel {
                Caption("Описание подписки · " + current.text("name").orEmpty())
                Text(current.text("description") ?: "Создатель подписки не добавил описание.", fontSize = 13.sp)
            }
        }
    }
    state.objects("subscriptions").forEach { subscription ->
        val remaining = subscription.obj("userinfo").number("expire")?.takeIf { it > 0 }?.minus(now() / 1000.0)
        if (remaining != null && remaining <= 259200) item {
            Panel {
                Text(subscription.text("name").orEmpty())
                val statusText = if (remaining <= 0) "Подписка истекла" else "До окончания — " + ceil(remaining / 86400).toInt() + " дн."
                Caption(statusText + " · " + platform.dateTime(subscription.obj("userinfo").number("expire")!!))
            }
        }
    }
}

@Composable
private fun QwdttAuthSwitch(
    title: String, description: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .chromeToggle(checked, Role.Switch, enabled = enabled, onChange = onChange)
            .heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Caption(description)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun QwdttVkAuthCard(model: LunarisModel, status: String?, teamsOnly: Boolean) {
    val look = LocalChrome.current
    val tunnelBusy = status == "connected" || status == "connecting" || status == "disconnecting"
    val teams = teamsOnly || model.settings.flag("qwdtt_vk_teams")
    val vkAccountAuth = !teams && model.settings.flag("qwdtt_vk_auth")
    val canChange = !tunnelBusy && !model.qwdttVkBusy
    LaunchedEffect(vkAccountAuth) {
        if (vkAccountAuth) model.refreshQwdttVkStatus()
    }
    Panel {
        if (teamsOnly) {
            Text("VK Teams", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Caption("Гостевое подключение без аккаунта VK и ссылки на звонок.")
            return@Panel
        }
        QwdttAuthSwitch(
            "VK Teams", "Подключаться ко всем серверам qWDTT без аккаунта VK и ссылки на звонок.",
            teams, canChange,
        ) { model.save("qwdtt_vk_teams", JsonPrimitive(it)) }
        if (teams) return@Panel
        QwdttAuthSwitch(
            "Вход через аккаунт VK", "Если анонимный режим qWDTT не работает, войдите в свой аккаунт VK.",
            vkAccountAuth, canChange,
        ) { model.save("qwdtt_vk_auth", JsonPrimitive(it)) }
        if (vkAccountAuth) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChromeButton(
                    if (model.qwdttVkBusy) "Ожидание входа VK…" else "Войти в VK",
                    { model.loginQwdttVk() },
                    enabled = canChange,
                )
                if (model.qwdttVkLoggedIn) {
                    TextButton(
                        onClick = { model.logoutQwdttVk() },
                        enabled = canChange,
                    ) { Text("Выйти") }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (model.qwdttVkLoggedIn) "Вход выполнен" else "Не выполнен",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (model.qwdttVkLoggedIn) look.accentInk else look.muted,
                )
            }
        }
    }
}

private fun connectionCardPadding(desktop: Boolean) = if (desktop) 24.dp else 17.dp

private fun connectionOrbSize(width: Dp, desktop: Boolean) =
    if (desktop && width >= 440.dp) (width / 4).coerceIn(112.dp, 144.dp)
    else (width / 2 - 23.dp).coerceIn(72.dp, 120.dp)

@Composable
private fun ConnectionCard(
    model: LunarisModel, state: JsonObject, profile: JsonObject?, desktop: Boolean, canToggle: Boolean,
    onServers: () -> Unit,
) {
    val look = LocalChrome.current
    val status = state.text("status")
    val choosing = state.flag("auto_selecting")
    val measureEnabled = profile != null && !model.busy && status !in listOf("connecting", "disconnecting")
    val latency = state.obj("latency").obj(profile?.text("key").orEmpty())
    ChromeSurface(Modifier.fillMaxWidth(), brush = if (look.glass) Brush.linearGradient(
        listOf(look.lens.copy(alpha = if (look.dark) 0.28f else 0.48f), Color.Transparent, look.accent.copy(alpha = 0.12f))
    ) else null) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(connectionCardPadding(desktop))) {
            val sideBySideSites = desktop && maxWidth >= 440.dp
            val orbSize = connectionOrbSize(maxWidth, desktop)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChromeIconButton(Glyph.Speed, "Проверить задержку выбранного сервера",
                            { model.command("measure", json("selected" to JsonPrimitive(true))) },
                            size = 60.dp, iconSize = 29.dp, circular = true, enabled = measureEnabled, accent = true)
                        Text(latency.text("label") ?: if (state.flag("measuring")) "…" else "—", fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold, color = when {
                                latency.number("milliseconds") != null -> look.accentInk
                                latency.text("error") != null -> MaterialTheme.colorScheme.error
                                else -> look.muted
                            })
                        if (sideBySideSites) HttpSiteCheck(model, custom = false)
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        PowerOrb(status, canToggle, model::toggleConnection, size = orbSize)
                    }
                }
                if (desktop && !sideBySideSites) HttpSiteCheck(model, custom = false)

                val selectedServer: @Composable () -> Unit = {
                    Row(Modifier.fillMaxWidth().padding(horizontal = if (look.glass) 12.dp else 0.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically) {
                        ChromeSurface(Modifier.size(38.dp), radius = 11.dp, color = look.field) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                LineIcon(Glyph.Servers, 19.dp, look.accentInk)
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            ServerName(if (choosing) "Подбираем сервер…" else profile?.text("name") ?: "Сервер не выбран")
                            Caption(if (choosing) "Автовыбор" else profile?.text("protocol")?.uppercase()
                                ?: "Начните с добавления подписки")
                        }
                        Row(Modifier.clip(RoundedCornerShape(6.dp)).chromeClick(role = Role.Button, onClick = onServers)
                            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Изменить", color = look.accentInk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            LineIcon(Glyph.Arrow, 15.dp, look.accentInk)
                        }
                    }
                }
                if (look.glass) ChromeSurface(Modifier.fillMaxWidth(), radius = 17.dp, color = look.field) { selectedServer() }
                else {
                    HorizontalDivider()
                    selectedServer()
                }
                if (!desktop) {
                    HorizontalDivider()
                    HttpSiteCheck(model, custom = true)
                }
            }
        }
    }
}

@Composable
private fun HttpSiteCheck(model: LunarisModel, custom: Boolean) {
    var address by rememberSaveable { mutableStateOf("") }
    val results = model.siteResults.orEmpty().filterIsInstance<JsonObject>()
    Column(
        if (custom) Modifier.fillMaxWidth() else Modifier.widthIn(max = 278.dp).fillMaxWidth(),
        horizontalAlignment = if (custom) Alignment.Start else Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ChromeButton(if (model.siteChecking) "Проверяем…" else "Проверить сайты", { model.checkSite() },
            enabled = !model.siteChecking)
        results.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                pair.forEach { result ->
                    ChromeSurface(Modifier.weight(1f), radius = 8.dp, color = LocalChrome.current.field) {
                        Column(Modifier.padding(horizontal = 7.dp, vertical = 5.dp)) {
                            Text(result.text("domain").orEmpty(), fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val label = result.number("milliseconds")?.let { (kotlin.math.round(it * 10) / 10).toString() + " мс" }
                                ?: result.number("status")?.let { "HTTP " + it.toInt() }
                                ?: if (result.text("error") == "timeout") "Тайм-аут" else "Сайт недоступен"
                            Caption(label)
                        }
                    }
                }
            }
        }
        if (custom) {
            Caption("Задержка до другого сайта")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ChromeField(address, { address = it.take(2048) }, "example.com", Modifier.weight(1f))
                ChromeButton("Проверить", { model.checkSite(address) }, enabled = !model.siteChecking && address.isNotBlank())
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, glyph: Glyph, modifier: Modifier, compact: Boolean) {
    val look = LocalChrome.current
    ChromeSurface(modifier, radius = if (look.glass) 19.dp else look.radius) {
        Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 8.dp else 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                LineIcon(glyph, if (compact) 11.dp else 14.dp, look.accentInk)
                Text(label, color = look.muted, fontSize = if (compact) 10.sp else 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(value, fontWeight = FontWeight.SemiBold, fontSize = if (compact) 16.sp else 21.sp,
                lineHeight = 23.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun formatBytes(raw: Double?): String {
    var count = raw ?: 0.0
    val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var unit = 0
    while (count >= 1000 && unit < units.lastIndex) { count /= 1000; unit++ }
    val value = if (unit == 0) count.toLong().toString() else (kotlin.math.round(count * 10) / 10).toString()
    return "$value " + units[unit]
}

private fun LazyListScope.servers(
    model: LunarisModel, state: JsonObject, search: String?, changeSearch: (String) -> Unit, onImport: () -> Unit,
    confirm: (Pair<String, () -> Unit>) -> Unit
) {
    val source = state.text("server_source") ?: "manual"
    val sources = (state.objects("subscriptions") + state.objects("builtin_sources"))
        .associate { it.text("id").orEmpty() to it.text("name").orEmpty() }
    val latency = state.obj("latency")
    val scoped = state.objects("profiles").filter { source == "all" || (it.text("source_id") ?: "manual") == source }
    val profiles = scoped.filter { visibleProfile(it, search.orEmpty()) }
    val visible = if (model.settings.flag("auto_sort_ping")) profiles.sortedBy {
        latency.obj(it.text("key").orEmpty()).number("milliseconds") ?: Double.POSITIVE_INFINITY
    } else profiles
    item {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val switching = state.text("status") in listOf("connecting", "disconnecting")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (search == null) "Серверы" else "Все серверы", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        ChromeBadge(visible.size.toString())
                    }
                    if (search == null && profiles.isNotEmpty()) {
                        Caption(sources[source] ?: if (source == "all") "Все источники" else "Добавлены вручную")
                    }
                }
                ChromeButton(if (search == null) "Добавить" else "Импорт", onImport, glyph = Glyph.Plus, primary = search != null)
            }
            if (search != null) ChromeField(search, changeSearch, "Поиск по названию и протоколу")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Picker("Источник", source, listOf("all" to "Все источники", "manual" to "Вручную") +
                    sources.toList(), Modifier.weight(1f), !switching && !model.busy) {
                    model.command("set_server_source", arg("source", it))
                }
                if (source == "zapret2") {
                    Box(Modifier.weight(1f).align(Alignment.CenterVertically)) { Caption("Проверка HTTPS GET") }
                } else {
                    Picker("Метод проверки", model.settings.text("latency_method").orEmpty(), probeMethods,
                        Modifier.weight(1f), !switching) { model.save("latency_method", JsonPrimitive(it)) }
                }
            }
            ServerControls(model, state, visible, search != null, scoped.isNotEmpty())
        }
    }
    items(visible, key = { it.text("key").orEmpty() }) { profile ->
        val key = profile.text("key").orEmpty()
        val profileSource = profile.text("source_id")
        val selected = !model.settings.flag("auto_server") && state.text("selected") == key
        val look = LocalChrome.current
        val result = latency.obj(key)
        ServerRow(selected, !model.busy, { model.command("select", arg("key", key)) }, modifier = Modifier.animateItem(),
            delete = if (search != null && profileSource == null) {
                { confirm("Удалить сервер?" to { model.command("remove_profile", arg("key", key)) }) }
            } else null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        ServerName(profile.text("name").orEmpty())
                        Caption(sources[profileSource] ?: "Добавлен вручную")
                    }
                    ChromeBadge(if (profileSource == "zapret2") "DPI" else profile.text("protocol").orEmpty().uppercase())
                    Text(result.text("label") ?: if (state.flag("measuring")) "…" else "—",
                        Modifier.widthIn(max = 104.dp), fontSize = 10.sp, lineHeight = 12.sp,
                        color = if (result.number("milliseconds") != null) look.accentInk else look.muted,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
        }
    }
}

private fun visibleProfile(profile: JsonObject, search: String): Boolean =
    (profile.text("name").orEmpty() + " " + profile.text("protocol").orEmpty()).contains(search, ignoreCase = true)

@Composable
private fun ServerRow(
    selected: Boolean, enabled: Boolean, action: () -> Unit, modifier: Modifier = Modifier, delete: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val look = LocalChrome.current
    val border by animateColorAsState(if (selected) look.accent.copy(alpha = 0.58f) else look.line, tween(220))
    val tint by animateFloatAsState(if (selected) 0.15f else 0.04f, tween(220))
    ChromeSurface(modifier.fillMaxWidth(), radius = if (look.glass) 19.dp else 13.dp,
        border = border, brush = Brush.linearGradient(listOf(look.accent.copy(alpha = tint), Color.Transparent))) {
        Row(Modifier.fillMaxWidth()
            .chromeSelect(selected, enabled = enabled, role = Role.RadioButton, onClick = action)
            .heightIn(min = 54.dp).padding(end = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).padding(horizontal = 11.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                ChromeRadio(selected)
                Box(Modifier.weight(1f), content = content)
            }
            if (delete != null) ChromeIconButton(Glyph.Trash, "Удалить сервер", delete, size = 31.dp, iconSize = 15.dp)
        }
    }
}

@Composable
private fun ServerControls(model: LunarisModel, state: JsonObject, profiles: List<JsonObject>,
    all: Boolean, sourceHasServers: Boolean) {
    val latency = state.obj("latency")
    val switching = state.text("status") in listOf("connecting", "disconnecting")
    val auto = model.settings.flag("auto_server")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        val sort = model.settings.flag("auto_sort_ping")
        Box(Modifier.weight(1f).padding(end = 8.dp)) {
            Row(Modifier.clip(RoundedCornerShape(8.dp)).chromeToggle(sort) { model.save("auto_sort_ping", JsonPrimitive(it)) }
                .heightIn(min = 40.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Checkbox(sort, onCheckedChange = null)
                Caption("Автосортировка по пингу")
            }
        }
        ChromeButton(
            if (state.flag("measuring")) "Остановить" else if (all) "Проверить все" else "Проверить", {
                if (state.flag("measuring")) model.command("cancel_measure") else
                    model.command("measure", json("keys" to strings(profiles.mapNotNull { it.text("key") })))
            }, glyph = Glyph.Speed, enabled = !model.busy && !switching && (profiles.isNotEmpty() || state.flag("measuring"))
        )
    }
    if (state.flag("measuring")) {
        val total = state.number("measure_total")?.coerceAtLeast(1.0) ?: 1.0
        LinearProgressIndicator(progress = { (latency.size / total).toFloat().coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
    }
    val winner = state.objects("profiles").find { it.text("key") == state.text("auto_server_result") }
    ServerRow(auto, !model.busy && !switching && !state.flag("auto_selecting") && sourceHasServers,
        { model.command("select_auto_server") }) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Text("Автовыбор", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            when {
                state.flag("auto_selecting") -> Caption("Подбираем сервер…")
                auto && state.text("auto_server_error") != null -> Caption(state.text("auto_server_error").orEmpty())
                auto && winner != null -> ServerName(
                    winner.text("name").orEmpty(), color = LocalChrome.current.muted,
                    fontSize = 11.sp, fontWeight = FontWeight.Normal,
                )
                else -> Caption("По выбранному источнику и методу")
            }
        }
    }
    if (profiles.isEmpty()) Caption("В этом списке пока нет серверов.")
}

private fun LazyListScope.subscriptions(
    model: LunarisModel, state: JsonObject, platform: AppPlatform, now: () -> Long, onAdd: () -> Unit,
    confirm: (Pair<String, () -> Unit>) -> Unit
) {
    val subscriptions = state.objects("subscriptions")
    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Ваши подписки", Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (subscriptions.any { it.text("kind") != "qwdtt" }) {
                ChromeIconButton(Glyph.Refresh, "Обновить все подписки", { model.updateSubscription("all") },
                    enabled = model.subscriptionUpdates.isEmpty())
            }
            ChromeButton("Добавить", onAdd, glyph = Glyph.Plus, primary = true)
        }
    }
    if (subscriptions.isEmpty()) item {
        Panel {
            Heading("Все серверы по одной ссылке")
            Caption("Добавьте подписку HTTP(S) или профиль qWDTT.")
            ChromeButton("Добавить подписку", onAdd, glyph = Glyph.Plus, primary = true)
        }
    }
    items(subscriptions, key = { it.text("id").orEmpty() }) { subscription ->
        val id = subscription.text("id").orEmpty()
        val qwdtt = subscription.text("kind") == "qwdtt"
        val info = subscription.obj("userinfo")
        Panel {
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Heading(subscription.text("name").orEmpty())
                    Caption(if (qwdtt) "qWDTT · Локальный профиль" else
                        (subscription.number("count")?.toInt() ?: 0).toString() + " серверов · " +
                            (subscription.number("last_success")?.let { "Обновлено " + platform.dateTime(it) } ?: "Ещё не обновлялась"))
                }
                if (!qwdtt) ChromeIconButton(Glyph.Refresh, "Обновить подписку", { model.updateSubscription(id) },
                    enabled = id !in model.subscriptionUpdates && "all" !in model.subscriptionUpdates)
                ChromeIconButton(Glyph.Copy, "Скопировать ссылку подписки", {
                    model.copySubscriptionLink(id, platform::copySubscriptionLink)
                })
                ChromeIconButton(Glyph.Trash, "Удалить подписку", { confirm("Удалить подписку?" to {
                    model.command("remove_subscription", arg("id", id))
                }) })
            }
            subscription.text("description")?.let { Text(it) }
            if (!qwdtt) {
                val expiry = info.number("expire")?.takeIf { it > 0 }
                Caption(if (expiry == null) "Срок действия не указан" else
                    (if (expiry <= now() / 1000.0) "Срок действия истёк " else "Действует до ") + platform.dateTime(expiry))
            }
            if (info.number("upload") != null || info.number("download") != null || info.number("total") != null) {
                Caption("Использовано " + formatBytes((info.number("upload") ?: 0.0) + (info.number("download") ?: 0.0)) +
                    (info.number("total")?.takeIf { it > 0 }?.let { " из " + formatBytes(it) } ?: ""))
            }
            subscription.number("rejected")?.takeIf { it > 0 }?.let { Caption("Отклонено профилей " + it.toInt()) }
            subscription.text("error")?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

private val qwdttLink = Regex("""^(?:lunaris://import:?//)?qwdtt(?::|%3a)""", RegexOption.IGNORE_CASE)

@Composable
private fun ImportDialog(initialMode: String, link: String?, model: LunarisModel, dismiss: () -> Unit) {
    var mode by remember(initialMode, link) { mutableStateOf(initialMode) }
    var input by remember(link) { mutableStateOf(link.orEmpty()) }
    var name by remember { mutableStateOf("") }
    var kind by remember(link) { mutableStateOf(if (qwdttLink.containsMatchIn(input)) "qwdtt" else "http") }
    var adding by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    ChromeDialog("Добавить серверы", Glyph.Plus, dismiss, "Добавить", onConfirm = {
        importError = null
        val value = input.trim()
        val qwdtt = qwdttLink.containsMatchIn(value) && value.lineSequence().count() == 1
        if (mode == "manual" && !qwdtt) {
            model.command("import", arg("text", value)) { result ->
                val report = result as JsonObject
                model.notify("Импортировано " + report.text("imported").orEmpty() + " · Отклонено " +
                    report.array("rejected").size + " · Дубликаты " + report.text("duplicates").orEmpty())
                dismiss()
            }
        } else {
            adding = true
            model.addSubscription(json("url" to JsonPrimitive(value), "name" to JsonPrimitive(name),
                "kind" to JsonPrimitive(if (qwdtt) "qwdtt" else kind)), onError = {
                adding = false
                importError = it
            }, after = dismiss)
        }
    }, cancel = "Отмена", enabled = input.isNotBlank() && !model.busy && !adding) {
        Row {
            FilterChip(mode == "subscription", { mode = "subscription" }, label = { Text("Подписка") })
            Spacer(Modifier.width(8.dp))
            FilterChip(mode == "manual", { mode = "manual" }, label = { Text("Вставить серверы") })
        }
        if (mode == "subscription") Picker("Тип подписки", kind, listOf("http" to "HTTP(S)", "qwdtt" to "qWDTT")) {
            kind = it
            importError = null
        }
        ChromeField(input, {
            input = it
            importError = null
            val value = it.trimStart()
            when {
                qwdttLink.containsMatchIn(value) -> kind = "qwdtt"
                value.startsWith("https://", true) || value.startsWith("http://", true) ||
                    value.startsWith("lunaris://", true) -> kind = "http"
            }
        }, if (mode == "manual") "Ссылки или JSON" else "Ссылка на подписку",
            minLines = if (mode == "manual") 4 else 1, maxLines = 8, invalid = importError != null)
        if (mode == "subscription") ChromeField(name, { name = it.take(100) }, "Название (необязательно)")
        importError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
    }
}
