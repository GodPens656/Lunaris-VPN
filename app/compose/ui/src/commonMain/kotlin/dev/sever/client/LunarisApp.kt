package dev.sever.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.drawscope.scale
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sever.client.resources.Res
import dev.sever.client.resources.lunaris_brand
import dev.sever.client.resources.monocraft
import dev.sever.client.resources.monocraft_semibold
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.painterResource
import kotlin.math.ceil
import kotlin.math.roundToInt

private enum class Page(val title: String, val icon: Glyph) {
    Home("Подключение", Glyph.Shield), Servers("Серверы", Glyph.Servers),
    Subscriptions("Подписки", Glyph.Link), Settings("Настройки", Glyph.Settings), Logs("Журнал", Glyph.Log)
}

internal val connectionModes = listOf("proxy" to "Системный прокси", "tun" to "TUN · весь трафик")
internal val statusLabels = mapOf(
    "disconnected" to "Отключено", "connected" to "Подключено", "connecting" to "Подключается…",
    "disconnecting" to "Отключается…", "error" to "Ошибка подключения"
)
internal val navigationOptions = listOf("auto" to "Автоматически", "top" to "Сверху", "bottom" to "Снизу",
    "left" to "Слева", "right" to "Справа")
internal val fontOptions = listOf("system" to "Системный", "sans" to "Без засечек",
    "serif" to "С засечками", "mono" to "Моноширинный", "monocraft" to "Minecraft · Monocraft")
internal val fontSizes = listOf("90", "100", "110", "120").map { it to "$it%" }
internal val iconOptions = listOf("normal" to "Обычные", "thin" to "Тонкие", "bold" to "Утолщённые")

internal fun defaultTheme(liteEdition: Boolean) = if (liteEdition) "glass" else "material"

internal data class Appearance(
    val theme: String = defaultTheme(buildEditionIsLite),
    val scheme: String = "system",
    val accent: String = "",
    val wallpaper: WallpaperMode = WallpaperMode.Moon,
    val intensity: Int = 100,
    val glass: GlassEffect = GlassEffect.Full,
    val animateTransitions: Boolean = true,
    val showFlag: Boolean = false,
    val showHall: Boolean = true,
    val showLandmarks: Boolean = true,
    val pixelMode: Boolean = false,
    val nature: NatureLandscape = NatureLandscape.Default,
    val animateLandmarks: Boolean = true,
    val showQuickConnect: Boolean = true,
    val liteMode: Boolean = buildEditionIsLite,
    val liteLake: Boolean = true,
    val moonCard: Boolean = false,
    val newYear: NewYearMode = NewYearMode.Auto,
    val navigation: String = "auto",
    val font: String = "system",
    val fontScale: String = "100",
    val icons: String = "normal",
) {
    val effectiveFont: String get() = if (pixelMode) "monocraft" else font
    // Lite has its own lake switch. Turning it off must still reveal the original Waves
    // fallback, even when the Standard wallpaper is set to the lunar landscape.
    val effectiveWallpaper: WallpaperMode get() = if (liteMode && wallpaper == WallpaperMode.Moon) WallpaperMode.Waves else wallpaper

    fun encode() = json(
        "theme" to JsonPrimitive(theme), "scheme" to JsonPrimitive(scheme),
        "accent" to JsonPrimitive(accent), "wallpaper" to JsonPrimitive(wallpaper.id),
        "intensity" to JsonPrimitive(intensity / 100f), "glass" to JsonPrimitive(glass.id),
        "animate_transitions" to JsonPrimitive(animateTransitions), "show_flag" to JsonPrimitive(showFlag),
        "show_hall" to JsonPrimitive(showHall), "show_landmarks" to JsonPrimitive(showLandmarks),
        "pixel_mode" to JsonPrimitive(pixelMode),
        "nature" to JsonPrimitive(nature.id), "animate_landmarks" to JsonPrimitive(animateLandmarks),
        "show_quick_connect" to JsonPrimitive(showQuickConnect), "navigation" to JsonPrimitive(navigation),
        "lite_mode" to JsonPrimitive(liteMode), "lite_lake" to JsonPrimitive(liteLake),
        "moon_card" to JsonPrimitive(moonCard),
        "new_year" to JsonPrimitive(newYear.id),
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
                // An older saved appearance with no wallpaper entry used Waves.
                wallpaper = WallpaperMode.entries.firstOrNull { it.id == data.text("wallpaper") } ?: WallpaperMode.Waves,
                intensity = data.number("intensity")?.takeIf { it.isFinite() }
                    ?.coerceIn(0.1, 1.0)?.times(100)?.roundToInt() ?: defaults.intensity,
                glass = GlassEffect.entries.firstOrNull { it.id == data.text("glass") } ?: defaults.glass,
                animateTransitions = flag("animate_transitions", defaults.animateTransitions),
                showFlag = flag("show_flag", defaults.showFlag),
                showHall = flag("show_hall", defaults.showHall),
                showLandmarks = flag("show_landmarks", defaults.showLandmarks),
                pixelMode = flag("pixel_mode", defaults.pixelMode),
                nature = NatureLandscape.entries.firstOrNull { it.id == data.text("nature") } ?: defaults.nature,
                animateLandmarks = flag("animate_landmarks", defaults.animateLandmarks),
                showQuickConnect = flag("show_quick_connect", defaults.showQuickConnect),
                liteMode = flag("lite_mode", defaults.liteMode),
                liteLake = flag("lite_lake", defaults.liteLake),
                moonCard = flag("moon_card", defaults.moonCard),
                newYear = NewYearMode.entries.firstOrNull { it.id == data.text("new_year") } ?: defaults.newYear,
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
    systemDark: Boolean = isSystemInDarkTheme(),
    tutorial: TutorialSession? = null,
    tileServerRequest: Int = 0,
    liteSystemBars: @Composable () -> Unit = {},
    windowAppearance: @Composable (Boolean, Color, Color) -> Unit = { _, _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val model = remember(client) { LunarisModel(client, scope) }
    // A single saved pager drives headers, navigation, deep links and touch. A
    // completed or interrupted swipe never races a separate 'selected page'.
    val sectionPager = rememberPagerState { Page.entries.size }
    val page = sectionPager.navigationPage()
    var tabJump by remember { mutableStateOf<Job?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var settingsQuery by rememberSaveable { mutableStateOf("") }
    var liteSettingsQuery by rememberSaveable { mutableStateOf("") }
    var appearance by remember(platform) { mutableStateOf(Appearance.decode(platform.readAppearance())) }
    val sectionMotion = appearance.animateTransitions &&
        (scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    fun selectSection(destination: Page) {
        tabJump?.cancel()
        if (!sectionMotion || sectionPager.layoutInfo.visiblePagesInfo.isEmpty()) {
            sectionPager.requestScrollToPage(destination.ordinal)
        } else {
            tabJump = scope.launch {
                sectionPager.animateScrollToPage(destination.ordinal,
                    animationSpec = tween(280, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)))
            }
        }
    }
    var appearanceOpen by rememberSaveable { mutableStateOf(false) }
    var appearanceResetOpen by rememberSaveable { mutableStateOf(false) }
    var liteSettingsOpen by rememberSaveable { mutableStateOf(false) }
    val inCoreSettings = if (appearance.liteMode) liteSettingsOpen else page == Page.Settings
    DisposableEffect(model, inCoreSettings) {
        onDispose { if (inCoreSettings) model.leaveConcordSettings() }
    }
    var reserveOpen by rememberSaveable { mutableStateOf(false) }
    val openReserve = { reserveOpen = true }
    var resetOpen by remember { mutableStateOf(false) }
    val requestReset = { model.clearResetError(); resetOpen = true }
    var importMode by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var connectionReportPreview by remember { mutableStateOf<String?>(null) }
    val openConnectionReport = {
        connectionReportPreview = model.lastConnectionReport?.text()
            ?: "За этот запуск ещё не наблюдалось попыток подключения."
    }
    val snackbars = remember { SnackbarHostState() }
    LaunchedEffect(model.retry) { model.poll(now) }
    var handledTileNavigation by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(tileServerRequest, model.snapshot != null) {
        if (tileServerRequest == 0 || tileServerRequest == handledTileNavigation || model.snapshot == null) return@LaunchedEffect
        handledTileNavigation = tileServerRequest
        appearanceOpen = false
        liteSettingsOpen = false
        if (!appearance.liteMode) {
            if (model.snapshot?.array("profiles")?.isEmpty() == true) importMode = "subscription"
            else { search = ""; selectSection(Page.Servers) }
        }
    }
    LaunchedEffect(openSettings) {
        if (openSettings > 0) {
            if (appearance.liteMode) liteSettingsOpen = true else selectSection(Page.Settings)
        }
    }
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
        else -> systemDark
    }
    val violet = appearance.theme == "glass"
    val accent = accentColor(appearance.accent) ?: if (dark) {
        if (violet) Color(0xFFAA9AFF) else Color(0xFF56D4AF)
    } else {
        if (violet) Color(0xFF5941B2) else Color(0xFF167663)
    }
    val glass = appearance.glass
    val iconWidth = when (appearance.icons) { "thin" -> 1.15f; "bold" -> 2.15f; else -> 1.55f }
    val look = remember(appearance.theme, dark, accent, glass, iconWidth) {
        Chrome(appearance.theme, dark, accent, glass, iconWidth)
    }
    if (appearance.liteMode) {
        liteSystemBars()
        windowAppearance(true, Color(0xFF090B29), Color.White)
    } else windowAppearance(look.dark, look.base, look.ink)
    val snapshot = model.snapshot
    val profiles = model.serverRows?.all.orEmpty()
    val selected = snapshot?.text("selected")
    val profile = remember(profiles, selected) { profiles.find { it.text("key") == selected } }
    val selectedName = profile?.text("name")?.takeIf { (appearance.showFlag || appearance.showHall) && !appearance.liteMode }
    val serverFlag = remember(selectedName) { selectedName?.let(::firstServerFlag) }
    val hallLandmark = remember(selectedName, appearance.showHall, appearance.showLandmarks) {
        if (appearance.showHall && appearance.showLandmarks) firstAtlasLandmark(selectedName) else null
    }
    val flag = serverFlag.takeIf { appearance.showFlag }
    val studioFlag = remember(profile?.text("name")) { profile?.text("name")?.let(::firstServerFlag) }
    val lake = appearance.liteMode && appearance.liteLake
    val wallpaper = appearance.effectiveWallpaper
    val newYear = rememberNewYear(appearance.newYear, now, animateWallpaper, sectionMotion)
    val wallpaperTime = rememberWallpaperTime(animateWallpaper && wallpaper != WallpaperMode.Off && wallpaper != WallpaperMode.Moon &&
        (!lake || appearanceOpen))
    val status = snapshot?.text("status")
    val choosing = snapshot?.flag("auto_selecting") == true
    val hasTarget = profile != null || (model.settings.flag("auto_server") && profiles.isNotEmpty())
    val canToggle = snapshot != null && !model.togglePending && !model.busy && status != "disconnecting" &&
        (status == "connected" || status == "connecting" || (hasTarget && !choosing))
    val minimizeToTray: (() -> Unit)? = if (platform.desktop && platform.canMinimizeToTray &&
        model.settings.flag("minimize_to_tray")) platform::minimize else null
    val openAppearance = { appearanceOpen = true }
    val family = when (appearance.effectiveFont) {
        "sans" -> FontFamily.SansSerif
        "serif" -> FontFamily.Serif
        "mono" -> FontFamily.Monospace
        "monocraft" -> FontFamily(
            Font(Res.font.monocraft),
            Font(Res.font.monocraft_semibold, FontWeight.SemiBold),
        )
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
            LocalAtlasAutoRequest provides !appearanceOpen,
            LocalNewYear provides newYear,
            LocalLandmarkMotion provides (appearance.animateLandmarks && animateWallpaper && (!appearance.liteMode || lake)),
        ) {
            GlassScene(if (lake) WallpaperMode.Off else wallpaper, appearance.intensity / 100f, wallpaperTime,
                flag, platform.desktop, animateWallpaper = animateWallpaper) {
                val wide = maxWidth >= 680.dp
                val narrowSidebar = maxWidth <= 900.dp
                val sidePadding = if (!wide) 14.dp else if (narrowSidebar) 18.dp else 32.dp
                val navigation = if (appearance.navigation == "auto") {
                    if (wide) "left" else "bottom"
                } else appearance.navigation
                if (appearance.liteMode) {
                    val presentation = liteConnectionPresentation(
                        loaded = snapshot != null,
                        startupFailed = model.startupError != null,
                        phase = status,
                        hasTarget = hasTarget,
                        selectingCore = snapshot?.flag("core_selecting") == true,
                        selectingServer = choosing,
                        errorCode = snapshot?.text("connection_error_code"),
                        coreStage = snapshot?.automaticCoreStage(),
                    )
                    LiteConnectionScreen(model, profile, presentation, canToggle, lake, platform.desktop,
                        animateWallpaper, snackbars, minimizeToTray, openAppearance, onImport = { importMode = "subscription" },
                        tileServerRequest = tileServerRequest, openConnectionSettings = { liteSettingsOpen = true }, onReport = openConnectionReport, now = now)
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
                    if (navigation == "left") StandardSideNavigation(sectionPager, snapshot?.text("version"),
                        narrowSidebar, !wide, desktop = platform.desktop, right = false, select = ::selectSection)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Box(Modifier.widthIn(max = 1100.dp).fillMaxWidth().align(Alignment.CenterHorizontally)) {
                            Header(page, snapshot, canToggle, appearance.showQuickConnect, model::toggleConnection, sidePadding, wide,
                                minimizeToTray, openAppearance, platform.desktop)
                        }
                        if (navigation == "top") HorizontalNavigation(sectionPager, select = ::selectSection)
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            if (snapshot == null) {
                                // Backend loading and recovery can appear over the bright lake horizon.
                                val statusPlate = if (wallpaper == WallpaperMode.Moon) Modifier
                                    .background(look.base.copy(alpha = .94f), RoundedCornerShape(look.radius))
                                    .padding(horizontal = 20.dp, vertical = 16.dp) else Modifier
                                Column(Modifier.align(Alignment.Center).padding(24.dp).then(statusPlate),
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
                            } else PageContent(sectionPager, mobile = !platform.desktop, animated = sectionMotion) { destination ->
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                    LazyColumn(
                                        Modifier.widthIn(max = 1100.dp).fillMaxWidth().fillMaxHeight(),
                                        contentPadding = PaddingValues(start = sidePadding, end = sidePadding,
                                            bottom = 24.dp + overlayPadding),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        when (destination) {
                                            Page.Home -> {
                                                home(model, snapshot, profile, platform, now, canToggle,
                                                    hall = when {
                                                        appearance.moonCard -> HallScene(null, animateWallpaper, dark = true, moon = true)
                                                        appearance.showHall -> HallScene(serverFlag, animateWallpaper, systemDark,
                                                            landmark = hallLandmark, pixelMode = appearance.pixelMode)
                                                        appearance.nature != NatureLandscape.Default -> HallScene(null, false, systemDark,
                                                            nature = appearance.nature, pixelMode = appearance.pixelMode)
                                                        else -> null
                                                    },
                                                    onServers = { search = ""; selectSection(Page.Servers) },
                                                    onImport = { importMode = "subscription" },
                                                    onSettings = { selectSection(Page.Settings) }, onReport = openConnectionReport)
                                                servers(model, snapshot, null, {}, { importMode = "manual" },
                                                    { confirmation = it }, showMode = platform.desktop && profile?.text("protocol") != "zapret2")
                                            }
                                            Page.Servers -> servers(model, snapshot, search, { search = it },
                                                { importMode = "manual" }, { confirmation = it })
                                            Page.Subscriptions -> subscriptions(model, snapshot, platform, now,
                                                if (wallpaper == WallpaperMode.Moon) look.ink else look.muted,
                                                { importMode = "subscription" }, { confirmation = it })
                                            Page.Settings -> settings(model, snapshot, platform, now, openAppearance, tutorial?.let { it::start }, requestReset, openReserve,
                                                query = settingsQuery, changeQuery = { settingsQuery = it })
                                            Page.Logs -> {
                                                item("connection-report-action") {
                                                    Panel {
                                                        ChromeButton("Отчёт о последней попытке", openConnectionReport, glyph = Glyph.Log)
                                                        Caption("Короткая сводка без ссылок и адресов серверов.")
                                                    }
                                                }
                                                item("log") {
                                                    ConnectionLog(snapshot.strings("logs"), if (appearance.pixelMode) family else FontFamily.Monospace)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter)
                                .padding(start = 12.dp, end = 12.dp, bottom = overlayPadding))
                            if (overlayBottom) HorizontalNavigation(sectionPager,
                                Modifier.align(Alignment.BottomCenter).onSizeChanged { bottomBarHeight = it.height },
                                bottomInset = true, select = ::selectSection)
                        }
                        if (navigation == "bottom" && !overlayBottom) {
                            HorizontalNavigation(sectionPager, bottomInset = mobileBottom, select = ::selectSection)
                        }
                    }
                    if (navigation == "right") StandardSideNavigation(sectionPager, snapshot?.text("version"),
                        narrowSidebar, !wide, desktop = platform.desktop, right = true, select = ::selectSection)
                }
            }
            val mode = importMode
            val link = model.importLink
            // An incoming Share/deep-link waits for an open manual draft rather than replacing it.
            val importRequest = mode?.let { it to null } ?: link?.let { "subscription" to it }
            val dismissImport = {
                if (mode != null) importMode = null else model.importLink = null
            }
            ChromeDialogHost(importRequest, dismissImport) { (initialMode, initialLink) ->
                UniversalImportDialog(initialLink, model, platform, dismissImport)
            }
            ChromeDialogHost(confirmation, { confirmation = null }) { (message, action) ->
                ChromeDialog(message, Glyph.Trash, { confirmation = null }, "Удалить",
                    { confirmation = null; action() }, cancel = "Отмена") {
                    Caption("Активное подключение к удаляемому серверу будет остановлено.")
                }
            }
            val closeAppearance = { appearanceResetOpen = false; appearanceOpen = false }
            val dismissAppearance = {
                if (appearanceResetOpen) appearanceResetOpen = false else closeAppearance()
            }
            ChromeDialogHost(Unit.takeIf { appearanceOpen }, dismissAppearance) {
                AppearanceStudio(appearance, platform.desktop, wallpaperTime, studioFlag, { update ->
                    val next = update(appearance)
                    if (next != appearance) {
                        appearance = next
                        platform.saveAppearance(next.encode())
                    }
                }, closeAppearance, tutorial?.let { session -> { closeAppearance(); session.start() } },
                    if (appearance.liteMode) ({ closeAppearance(); liteSettingsOpen = true }) else null,
                    resetOpen = appearanceResetOpen, changeReset = { appearanceResetOpen = it })
            }
            val closeLiteSettings = { liteSettingsOpen = false; liteSettingsQuery = "" }
            ChromeDialogHost(Unit.takeIf { appearance.liteMode && liteSettingsOpen }, closeLiteSettings) {
                ChromeDialog("Настройки подключения", Glyph.Gear, closeLiteSettings, "Назад в Lite", closeLiteSettings,
                    scrollBody = false) {
                    if (snapshot == null) Caption("Загружаем настройки…") else {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 530.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            settings(model, snapshot, platform, now, { closeLiteSettings(); openAppearance() },
                                tutorial?.let { session -> { closeLiteSettings(); session.start() } }, requestReset, openReserve,
                                query = liteSettingsQuery, changeQuery = { liteSettingsQuery = it })
                        }
                    }
                }
            }
            val dismissReset = { if (!model.resetPending) resetOpen = false }
            val closeReserve = { reserveOpen = false }
            ChromeDialogHost(Unit.takeIf { reserveOpen && inCoreSettings && !resetOpen }, closeReserve) {
                if (snapshot != null) ServerReserveDialog(model, snapshot, closeReserve)
            }
            ChromeDialogHost(Unit.takeIf { resetOpen }, dismissReset) {
                ChromeDialog("Сбросить настройки?", Glyph.Refresh, dismissReset,
                    if (model.resetPending) "Сбрасываем…" else "Сбросить", {
                        model.resetSettings(
                            restoreLocal = { restoreLocalDefaults(platform) { appearance = it } },
                            onFinished = { resetOpen = false; liteSettingsOpen = false }
                        )
                    }, cancel = if (model.resetPending) null else "Отмена", enabled = model.canResetSettings) {
                    Text("Оформление, маршрутизация и исключения вернутся к настройкам этой редакции. Отправка HWID для подписок снова включится.")
                    Caption("Серверы, подписки, данные для входа и сам идентификатор устройства сохранятся.")
                    val problem = model.resetError
                    if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
                    else if (!model.canResetSettings && !model.resetPending) Caption(resetUnavailableHint)
                }
            }
            ChromeDialogHost(Unit.takeIf { model.coreVersionsOpen && !resetOpen }, model::closeCoreVersions) {
                CoreVersionsDialog(model)
            }
            ChromeDialogHost(connectionReportPreview, { connectionReportPreview = null }) { report ->
                ConnectionReportDialog(report, { connectionReportPreview = null }) {
                    try {
                        platform.copySubscriptionLink(report)
                        connectionReportPreview = null
                        model.notify("Отчёт скопирован.")
                    } catch (_: Exception) {
                        model.notify("Не удалось скопировать отчёт.")
                    }
                }
            }
            if (tutorial != null) TutorialHost(tutorial,
                available = importRequest == null && confirmation == null && connectionReportPreview == null && !appearanceOpen && !liteSettingsOpen && !reserveOpen && !resetOpen && !model.coreVersionsOpen && model.update == null,
            )
            ChromeDialogHost(model.update.takeUnless { reserveOpen || resetOpen || model.coreVersionsOpen || connectionReportPreview != null }, { if (!model.busy) model.update = null }) { update ->
                val automatic = update.flag("automatic_install")
                ChromeDialog("Доступно обновление", Glyph.Down, { if (!model.busy) model.update = null },
                    if (automatic) "Скачать и установить" else "Скачать", {
                    model.downloadUpdate(update, platform::quitForUpdate)
                }, cancel = "Позже", enabled = !model.busy) {
                    Text("Lunaris client " + update.text("version").orEmpty())
                    update.text("asset_name")?.let { Caption(it) }
                    if (automatic) {
                        Caption(if (model.busy) "Скачиваем и проверяем цифровую подпись…"
                            else "Установщик будет проверен перед запуском. Затем Lunaris на время закроется, VPN отключится, настройки сохранятся. Windows может запросить разрешение на установку.")
                    }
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
private fun PagerState.navigationPage(): Page {
    val fingerDown by interactionSource.collectIsDraggedAsState()
    // While held, label the nearest section (not the predicted fling target).
    // For a tab press, select the requested tab without flashing intermediate titles.
    return Page.entries[if (fingerDown) currentPage else targetPage]
}

@Composable
private fun PageContent(pagerState: PagerState, mobile: Boolean, animated: Boolean, content: @Composable (Page) -> Unit) {
    val focusManager = LocalFocusManager.current
    var contentHasFocus by remember { mutableStateOf(false) }
    var lastSection by remember(pagerState) { mutableIntStateOf(pagerState.settledPage) }
    LaunchedEffect(pagerState.settledPage) {
        if (lastSection != pagerState.settledPage && contentHasFocus) focusManager.clearFocus()
        lastSection = pagerState.settledPage
    }
    // Foundation arbitrates the axis against each section's vertical LazyColumn;
    // a drag on the page tracks the finger and snaps to at most one neighbour.
    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize().clipToBounds()
            .onFocusChanged { contentHasFocus = it.hasFocus }.focusGroup(),
        userScrollEnabled = mobile,
        flingBehavior = if (animated) PagerDefaults.flingBehavior(pagerState)
            else PagerDefaults.flingBehavior(pagerState, snapAnimationSpec = snap()),
        key = { Page.entries[it] },
    ) { index -> content(Page.entries[index]) }
}

@Composable
private fun Header(page: Page, snapshot: JsonObject?, canToggle: Boolean, showQuickConnect: Boolean,
    toggle: () -> Unit, horizontal: Dp, wide: Boolean,
    minimize: (() -> Unit)?, appearance: () -> Unit, desktop: Boolean) {
    val look = LocalChrome.current
    val status = snapshot?.text("status")
    // The quick action has a 48dp touch target around a 42dp face. Keep the header height unchanged.
    val headerInset = (if (wide) 23.dp else 15.dp) - if (showQuickConnect && snapshot != null) 3.dp else 0.dp
    Row(Modifier.fillMaxWidth().padding(horizontal = horizontal, vertical = headerInset),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(page.title, Modifier.weight(1f).semantics { heading() }, color = look.ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = if (wide) 29.sp else 23.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.75).sp)
        val buttonSize = 42.dp
        if (showQuickConnect && snapshot != null) {
            val caption = if (snapshot.flag("auto_selecting")) "Автоподбор…" else
                statusLabels[status] ?: "Отключено"
            MiniPowerButton(status, caption, canToggle, toggle, buttonSize)
        }
        HeaderWindowActions(minimize, appearance, buttonSize, desktop)
    }
}

// Android uses the same moon as the Standard desktop header in both editions.
// Keep the incumbent sliders on the Lite desktop, alongside its tray control.
internal fun appearanceHeaderGlyph(desktop: Boolean, lite: Boolean): Glyph =
    if (desktop && lite) Glyph.Settings else Glyph.Moon

@Composable
private fun HeaderWindowActions(minimize: (() -> Unit)?, appearance: () -> Unit, size: Dp, desktop: Boolean) {
    if (minimize != null) ChromeIconButton(Glyph.Tray, "Свернуть в трей", minimize, size = size)
    FestiveIcon {
        ChromeIconButton(appearanceHeaderGlyph(desktop, lite = false), "Оформление", appearance,
            size = if (desktop) size else 48.dp)
    }
}

private fun sidebarWidth(narrow: Boolean, compact: Boolean) = when {
    compact -> 56.dp
    narrow -> 204.dp
    else -> 234.dp
}

@Composable
private fun StandardSideNavigation(pager: PagerState, version: String?, narrow: Boolean, compact: Boolean,
    desktop: Boolean, right: Boolean, select: (Page) -> Unit) {
    if (desktop) AutoHideSidebar(right, sidebarWidth(narrow, compact)) { enabled ->
        Sidebar(pager, version, narrow, compact, select, enabled)
    } else Sidebar(pager, version, narrow, compact, select)
}

@Composable
private fun Sidebar(pager: PagerState, version: String?, narrow: Boolean, compact: Boolean,
    select: (Page) -> Unit, enabled: Boolean = true) {
    val look = LocalChrome.current
    val width = sidebarWidth(narrow, compact)
    if (compact) {
        ChromeSurface(Modifier.width(width).fillMaxHeight(), radius = 0.dp) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                NavigationItems(pager, horizontal = false, small = true, enabled = enabled, select = select)
            }
        }
        return
    }
    ChromeSurface(Modifier.width(width).fillMaxHeight()
        .padding(start = if (look.glass) 16.dp else 0.dp, top = if (look.glass) 16.dp else 0.dp,
            bottom = if (look.glass) 16.dp else 0.dp),
        radius = if (look.glass) 30.dp else 0.dp) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 22.dp)) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).chromeClick(enabled = enabled, role = Role.Button) { select(Page.Home) }
                .padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(Res.drawable.lunaris_brand), null, Modifier.size(40.dp))
                Column {
                    BasicText("Lunaris", maxLines = 1, autoSize = TextAutoSize.StepBased(14.sp, 23.sp),
                        style = LocalTextStyle.current.copy(color = look.ink, fontWeight = FontWeight.SemiBold, lineHeight = 24.sp))
                    Text("client", fontSize = 10.sp, letterSpacing = 3.sp, color = look.muted, lineHeight = 13.sp)
                }
            }
            Spacer(Modifier.height(30.dp))
            NavigationItems(pager, horizontal = false, small = false, enabled = enabled, select = select)
            Spacer(Modifier.weight(1f))
            if (version != null) Caption("Версия $version", Modifier.padding(start = 12.dp))
        }
    }
}

@Composable
private fun HorizontalNavigation(
    pager: PagerState, modifier: Modifier = Modifier, bottomInset: Boolean = false, select: (Page) -> Unit,
) {
    val look = LocalChrome.current
    val bar = if (bottomInset) {
        val surface = if (look.glass) modifier else modifier.background(look.panel)
        surface.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
    } else modifier
    ChromeSurface(bar.fillMaxWidth().padding(horizontal = if (look.glass) 8.dp else 0.dp)
        .padding(bottom = if (look.glass) 8.dp else 0.dp),
        radius = if (look.glass) 26.dp else 0.dp) {
        NavigationItems(pager, horizontal = true, small = true, modifier = Modifier.padding(5.dp), select = select)
    }
}

@Composable
private fun NavigationItems(
    pager: PagerState, horizontal: Boolean, small: Boolean, modifier: Modifier = Modifier,
    enabled: Boolean = true, select: (Page) -> Unit,
) {
    val look = LocalChrome.current
    val spacing = if (small) 0.dp else 6.dp
    val page = pager.navigationPage()
    val animateIndicator = LocalScreenTransitions.current &&
        (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val lens = remember(pager) { Animatable(page.ordinal.toFloat()) }
    var held by remember(horizontal, enabled, look.glass) { mutableStateOf<Float?>(null) }
    val latestSelect by rememberUpdatedState(select)
    val draggingPage by pager.interactionSource.collectIsDraggedAsState()
    if (look.glass) {
        LaunchedEffect(pager, animateIndicator, horizontal, enabled) {
            snapshotFlow {
                val finger = held
                val follow = finger != null || draggingPage
                val target = finger ?: if (draggingPage && animateIndicator)
                    pager.currentPage + pager.currentPageOffsetFraction else pager.targetPage.toFloat()
                target to follow
            }.collectLatest { (target, follow) ->
                if (follow || !animateIndicator) lens.snapTo(target)
                else lens.animateTo(target, spring(dampingRatio = 0.78f, stiffness = 520f))
            }
        }
    }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl
    val gesture = if (!look.glass || !enabled) Modifier else Modifier.pointerInput(horizontal, small, rtl) {
        val count = Page.entries.size
        val gap = spacing.toPx()
        fun track(point: Offset) {
            val value = if (horizontal) {
                val x = if (rtl) size.width - point.x else point.x
                x * count / size.width - 0.5f
            } else (point.y + gap / 2) * count / (size.height + gap) - 0.5f
            held = value.coerceIn(0f, count - 1f)
        }
        fun finish() {
            held?.let { latestSelect(Page.entries[it.roundToInt()]) }
            held = null
        }
        if (horizontal) detectHorizontalDragGestures(::track, ::finish, { held = null }) { change, _ ->
            change.consume()
            track(change.position)
        } else detectVerticalDragGestures(::track, ::finish, { held = null }) { change, _ ->
            change.consume()
            track(change.position)
        }
    }
    val tabs = modifier.fillMaxWidth().then(gesture).drawWithCache {
        val count = Page.entries.size
        val gap = spacing.toPx()
        val width = if (horizontal) size.width / count else size.width
        val height = if (horizontal) size.height else (size.height - gap * (count - 1)) / count
        val fill = if (look.glass) Brush.verticalGradient(
            listOf(look.accent.copy(alpha = if (look.dark) 0.30f else 0.14f),
                look.accent.copy(alpha = if (look.dark) 0.50f else 0.28f)), endY = height.coerceAtLeast(1f),
        ) else SolidColor(look.lens)
        val corner = CornerRadius(if (look.glass) minOf(width, height) * 0.48f else 16.dp.toPx())
        val rim = Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.87f), 0.35f to Color.White.copy(alpha = 0.16f),
            0.68f to look.accent.copy(alpha = 0.36f), 1f to Color.White.copy(alpha = 0.76f),
            end = Offset(width, height))
        val shine = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.23f),
            Color.Transparent, Color.White.copy(alpha = 0.08f)), endY = height.coerceAtLeast(1f))
        val strokeWidth = 1.dp.toPx()
        val stroke = Stroke(strokeWidth)
        onDrawBehind {
            if (width <= strokeWidth || height <= strokeWidth) return@onDrawBehind
            // Read pixel-level movement only during draw, never recompose all tabs per frame.
            val position = if (look.glass) lens.value.coerceIn(0f, count - 1f) else if (animateIndicator) (pager.currentPage + pager.currentPageOffsetFraction)
                .coerceIn(0f, (count - 1).toFloat()) else page.ordinal.toFloat()
            val x = if (!horizontal) 0f else if (layoutDirection == LayoutDirection.Rtl) {
                (count - 1 - position) * width
            } else position * width
            val y = if (horizontal) 0f else position * (height + gap)
            translate(x, y) {
                val stretch = if (look.glass && animateIndicator)
                    (kotlin.math.abs(lens.velocity) * 0.007f + if (held != null) 0.08f else 0f).coerceAtMost(0.18f)
                    else 0f
                scale(if (horizontal) 1f + stretch else 1f - stretch / 4,
                    if (horizontal) 1f - stretch / 4 else 1f + stretch, Offset(width / 2, height / 2)) {
                    drawRoundRect(fill, size = Size(width, height), cornerRadius = corner)
                    if (look.glass) drawRoundRect(shine, size = Size(width, height), cornerRadius = corner)
                    drawRoundRect(if (look.glass) rim else SolidColor(look.accent.copy(alpha = 0.32f)),
                        Offset(strokeWidth / 2, strokeWidth / 2),
                        Size(width - strokeWidth, height - strokeWidth), corner, style = stroke)
                }
            }
        }
    }
    fun Modifier.magnify(destination: Page) = if (!look.glass || !animateIndicator) this else graphicsLayer {
        val focus = (1f - kotlin.math.abs(lens.value - destination.ordinal)).coerceIn(0f, 1f)
        scaleX = 1f + focus * if (held != null) 0.095f else 0.04f
        scaleY = scaleX
    }
    if (horizontal) {
        Row(tabs) {
            Page.entries.forEach { destination ->
                NavigationItem(destination, page == destination, small, Modifier.weight(1f).magnify(destination), enabled) { select(destination) }
            }
        }
    } else Column(tabs, verticalArrangement = Arrangement.spacedBy(spacing)) {
        Page.entries.forEach { destination ->
            NavigationItem(destination, page == destination, small, Modifier.fillMaxWidth().magnify(destination), enabled) { select(destination) }
        }
    }
}

@Composable
private fun NavigationItem(page: Page, selected: Boolean, small: Boolean, modifier: Modifier,
    enabled: Boolean, action: () -> Unit) {
    val look = LocalChrome.current
    val duration = if (LocalScreenTransitions.current) 170 else 0
    val ink by animateColorAsState(if (selected) look.ink else look.muted, tween(duration))
    val fill = if (selected && page.icon != Glyph.Link) look.accent.copy(alpha = 0.35f) else Color.Unspecified
    val shape = RoundedCornerShape(16.dp)
    Box(modifier.clip(shape)
        .chromeSelect(selected, enabled = enabled, role = Role.Tab, onClick = action)) {
        if (small) {
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 1.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                LineIcon(page.icon, 20.dp, ink, fill)
                Spacer(Modifier.height(3.dp))
                BasicText(if (page == Page.Home) "Главная" else page.title,
                    style = LocalTextStyle.current.copy(color = ink, lineHeight = 14.sp, letterSpacing = 0.sp),
                    autoSize = TextAutoSize.StepBased(8.sp / LocalDensity.current.fontScale.coerceAtLeast(0.8f), 11.sp), maxLines = 1)
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 15.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
                LineIcon(page.icon, 20.dp, ink, fill)
                BasicText(page.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = LocalTextStyle.current.copy(color = ink, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    autoSize = TextAutoSize.StepBased(9.sp, 14.sp))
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
    Text(value, modifier, fontSize = 12.sp, lineHeight = 17.sp, color = LocalChrome.current.muted)
}

@Composable
private fun ConnectionLog(lines: List<String>, family: FontFamily) {
    val look = LocalChrome.current
    val text = remember(lines) { lines.joinToString("\n").ifEmpty { "Записей пока нет." } }
    Panel {
        BasicTextField(
            value = text,
            onValueChange = {},
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Журнал подключения" },
            readOnly = true,
            textStyle = TextStyle(color = look.ink, fontFamily = family, fontSize = 12.sp, lineHeight = 18.sp),
        )
    }
}

@Composable
internal fun Heading(value: String) {
    Text(value, Modifier.semantics { heading() }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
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
                        color = if (enabled) look.ink else look.muted, fontSize = 13.sp, maxLines = 1,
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

private fun LazyListScope.home(
    model: LunarisModel, state: JsonObject, profile: JsonObject?, platform: AppPlatform, now: () -> Long,
    canToggle: Boolean, hall: HallScene?, onServers: () -> Unit, onImport: () -> Unit,
    onSettings: () -> Unit, onReport: () -> Unit,
) {
    val status = state.text("status")
    item("connection") {
        ConnectionCard(model, state, profile, platform.desktop, canToggle, hall, onServers, onImport)
    }
    if (status == "error") {
        item("connection-recovery") {
            Panel {
                ConnectionRecoveryPanel(model, state, onImport, onServers, onSettings, onReport, now,
                    showMessage = connectionErrorCode(state) !in setOf("requires_hybrid", "concord_reality_unsupported",
                        "no_compatible_core", "all_cores_failed"))
            }
        }
    }
    if (profile?.text("protocol") == "qwdtt") {
        item("qwdtt-vk") {
            QwdttVkAuthCard(model, status, profile.flag("qwdtt_teams_only"))
        }
    }
    val current = state.objects("subscriptions").find { it.text("id") == profile?.text("source_id") }
    val description = current?.text("description")?.takeIf { it.isNotBlank() }
    if (description != null && current.text("kind") != "qwdtt") {
        item {
            Panel {
                Caption("Описание подписки · " + current.text("name").orEmpty())
                Text(description, fontSize = 13.sp)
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

internal fun formatBytes(raw: Double?): String {
    var count = raw ?: 0.0
    val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var unit = 0
    while (count >= 1000 && unit < units.lastIndex) { count /= 1000; unit++ }
    val value = if (unit == 0) count.toLong().toString() else (kotlin.math.round(count * 10) / 10).toString()
    return "$value " + units[unit]
}

private fun LazyListScope.servers(
    model: LunarisModel, state: JsonObject, search: String?, changeSearch: (String) -> Unit, onImport: () -> Unit,
    confirm: (Pair<String, () -> Unit>) -> Unit, showMode: Boolean = false,
) {
    val source = state.text("server_source") ?: "manual"
    val sources = (state.objects("subscriptions") + state.objects("builtin_sources"))
        .associate { it.text("id").orEmpty() to it.text("name").orEmpty() }
    val latency = state.obj("latency")
    val rows = model.serverRows ?: return
    val scoped = if (model.settings.flag("auto_sort_ping")) rows.sorted else rows.scoped
    val query = search.orEmpty().trim()
    val visible = if (query.isEmpty()) scoped else scoped.filter { visibleProfile(it, query) }
    if (search == null && state.array("profiles").isEmpty()) {
        if (showMode) item {
            Panel {
                ModePicker(model, Modifier.fillMaxWidth())
                Caption("При первом подключении через TUN Windows запросит разрешение на установку службы Lunaris.")
            }
        }
        return
    }
    item("server-filters") {
        val switching = state.text("status") in listOf("connecting", "disconnecting")
        ChromeSurface(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (search == null) {
                        Heading("Серверы")
                        ChromeBadge(visible.size.toString())
                        Spacer(Modifier.weight(1f))
                    } else {
                        BoxWithConstraints(Modifier.weight(1f)) {
                            val hint = if (maxWidth < 212.dp * LocalDensity.current.fontScale) "Поиск" else "Название или протокол"
                            ChromeField(search, changeSearch, hint, search = true)
                        }
                    }
                    ChromeButton(if (search == null) "Добавить" else "Импорт", onImport, glyph = Glyph.Plus, primary = true)
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val scale = LocalDensity.current.fontScale
                    val inlineMode = showMode && maxWidth >= 520.dp * scale
                    val stackFilters = maxWidth < 280.dp * scale
                    val sourceFilter: @Composable (Modifier) -> Unit = { modifier ->
                        Picker("Источник", source, listOf("all" to "Все источники", "manual" to "Вручную") +
                            sources.toList(), modifier, !switching && !model.busy) {
                            model.command("set_server_source", arg("source", it))
                        }
                    }
                    val probe: @Composable (Modifier) -> Unit = { modifier ->
                        if (source == "zapret2") {
                            Caption(if (model.settings.text("latency_method") == "incy")
                                "Incy Ping недоступен для этого источника" else "Проверка HTTPS GET", modifier)
                        } else {
                            ProbeMethodPicker(model, "Метод проверки", modifier, enabled = !switching)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showMode && !inlineMode) ModePicker(model, Modifier.fillMaxWidth())
                        if (stackFilters) {
                            sourceFilter(Modifier.fillMaxWidth())
                            probe(Modifier.fillMaxWidth())
                        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            sourceFilter(Modifier.weight(1f))
                            if (inlineMode) ModePicker(model, Modifier.weight(1f))
                            probe(Modifier.weight(1f))
                        }
                    }
                }
                if (showMode && state.text("status") == "connected") {
                    Caption("Смена режима вступит в силу при следующем подключении.")
                }
                if (visible.isNotEmpty() || state.flag("measuring")) {
                    ServerControls(model, state, visible)
                }
            }
        }
    }
    if (visible.isEmpty()) {
        item("empty-servers") {
            Panel {
                when {
                    scoped.isNotEmpty() -> {
                        Heading("Ничего не найдено")
                        Caption("Попробуйте другое название или протокол.")
                        ChromeButton("Сбросить поиск", { changeSearch("") }, glyph = Glyph.Close)
                    }
                    state.array("profiles").isNotEmpty() -> {
                        Heading("В этом источнике нет серверов")
                        ChromeButton("Все источники", { model.command("set_server_source", arg("source", "all")) },
                            enabled = !model.busy && state.text("status") !in listOf("connecting", "disconnecting"))
                    }
                    else -> Caption("После импорта здесь появятся ваши серверы.")
                }
            }
        }
        return
    }
    if (search.isNullOrBlank()) item("auto-server") { AutoServerRow(model, state) }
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
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 360.dp * LocalDensity.current.fontScale
                val protocol = if (profileSource == "zapret2") "DPI" else profile.text("protocol").orEmpty().uppercase()
                val origin = sources[profileSource] ?: "Добавлен вручную"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        ServerName(profile.text("name").orEmpty(), fontSize = 14.sp)
                        Text(if (compact) "$protocol · $origin" else origin, fontSize = 12.sp, lineHeight = 17.sp,
                            color = look.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!compact) ChromeBadge(protocol)
                    val latencyColor = when {
                        result.number("milliseconds") != null -> look.accentInk
                        result.text("error") != null -> MaterialTheme.colorScheme.error
                        else -> look.muted
                    }
                    Text(result.text("label") ?: if (state.flag("measuring")) "…" else "—",
                        Modifier.widthIn(max = if (compact) 74.dp else 104.dp),
                        fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium,
                        color = latencyColor, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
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
            if (delete != null) ChromeIconButton(Glyph.Trash, "Удалить сервер", delete, size = 40.dp, iconSize = 17.dp)
        }
    }
}

@Composable
private fun ModePicker(model: LunarisModel, modifier: Modifier) {
    Picker("Режим подключения", model.settings.text("mode").orEmpty(), connectionModes, modifier) {
        model.save("mode", JsonPrimitive(it))
    }
}

@Composable
private fun ServerControls(model: LunarisModel, state: JsonObject, profiles: List<JsonObject>) {
    val switching = state.text("status") in listOf("connecting", "disconnecting")
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val sort = model.settings.flag("auto_sort_ping")
        Row(Modifier.clip(RoundedCornerShape(8.dp)).chromeToggle(sort) { model.save("auto_sort_ping", JsonPrimitive(it)) }
            .heightIn(min = 42.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Checkbox(sort, onCheckedChange = null)
            Caption("Сортировать по пингу")
        }
        ChromeButton(
            if (state.flag("measuring")) "Остановить" else "Проверить (${profiles.size})", {
                if (state.flag("measuring")) model.command("cancel_measure") else
                    model.command("measure", json("keys" to strings(profiles.mapNotNull { it.text("key") })))
            }, glyph = Glyph.Speed, enabled = !model.busy && !switching && (profiles.isNotEmpty() || state.flag("measuring"))
        )
    }
    if (state.flag("measuring")) {
        val total = state.number("measure_total")?.coerceAtLeast(1.0) ?: 1.0
        LinearProgressIndicator(progress = { ((state.number("measure_completed") ?: 0.0) / total).toFloat().coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
    }
}

@Composable
private fun AutoServerRow(model: LunarisModel, state: JsonObject) {
    val switching = state.text("status") in listOf("connecting", "disconnecting")
    val auto = model.settings.flag("auto_server")
    val winner = state.objects("profiles").find { it.text("key") == state.text("auto_server_result") }
    ServerRow(auto, !model.busy && !switching && !state.flag("auto_selecting"),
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
                else -> Caption("Сначала основные серверы выбранного источника, затем резервные")
            }
        }
    }
}

private fun LazyListScope.subscriptions(
    model: LunarisModel, state: JsonObject, platform: AppPlatform, now: () -> Long, labelInk: Color, onAdd: () -> Unit,
    confirm: (Pair<String, () -> Unit>) -> Unit
) {
    val subscriptions = state.objects("subscriptions")
    if (subscriptions.isNotEmpty()) item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Всего ${subscriptions.size}", Modifier.weight(1f), color = labelInk, fontSize = 14.sp)
            if (subscriptions.count { it.text("kind") != "qwdtt" } > 1) {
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
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 430.dp * LocalDensity.current.fontScale
                val updating = !qwdtt && (id in model.subscriptionUpdates || "all" in model.subscriptionUpdates)
                val details: @Composable (Modifier) -> Unit = { modifier ->
                    Column(modifier) {
                        Heading(subscription.text("name").orEmpty())
                        Caption(when {
                            qwdtt -> "qWDTT · Локальный профиль"
                            updating -> "Обновляем подписку…"
                            else -> "Серверов " + (subscription.number("count")?.toInt() ?: 0) + " · " +
                                (subscription.number("last_success")?.let { "Обновлено " + platform.dateTime(it) }
                                    ?: "Ещё не обновлялась")
                        })
                    }
                }
                val actions: @Composable () -> Unit = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!qwdtt) ChromeButton("Обновить", { model.updateSubscription(id) },
                            glyph = Glyph.Refresh, enabled = !updating)
                        ChromeIconButton(Glyph.Copy, "Скопировать ссылку подписки", {
                            model.copySubscriptionLink(id, platform::copySubscriptionLink)
                        }, size = 42.dp)
                        ChromeIconButton(Glyph.Trash, "Удалить подписку", { confirm("Удалить подписку?" to {
                            model.command("remove_subscription", arg("id", id))
                        }) }, size = 42.dp)
                    }
                }
                if (narrow) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    details(Modifier.fillMaxWidth())
                    actions()
                } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    details(Modifier.weight(1f))
                    actions()
                }
            }
            SubscriptionReplaceAction(subscription, model)
            subscription.text("description")?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 14.sp) }
            if (!qwdtt) {
                val expiry = info.number("expire")?.takeIf { it > 0 }
                Caption(if (expiry == null) "Срок действия не указан" else
                    (if (expiry <= now() / 1000.0) "Срок действия истёк " else "Действует до ") + platform.dateTime(expiry))
            }
            if (info.number("upload") != null || info.number("download") != null || info.number("total") != null) {
                val used = (info.number("upload") ?: 0.0) + (info.number("download") ?: 0.0)
                val total = info.number("total")?.takeIf { it > 0 }
                Caption("Использовано " + formatBytes(used) + (total?.let { " из " + formatBytes(it) } ?: ""))
                if (total != null) {
                    LinearProgressIndicator(progress = { (used / total).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = if (used >= total) MaterialTheme.colorScheme.error else LocalChrome.current.accentInk)
                }
            }
            subscription.number("rejected")?.takeIf { it > 0 }?.let { Caption("Отклонено профилей " + it.toInt()) }
            subscription.text("error")?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
