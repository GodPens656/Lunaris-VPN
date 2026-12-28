package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class StudioSample(val title: String) { Home("Главная"), Servers("Серверы") }

private val previewNav = listOf(Glyph.Shield, Glyph.Servers, Glyph.Link, Glyph.Settings, Glyph.Log)
private val sampleSweden get() = requireNotNull(flagForRegion("se"))

/**
 * An isolated visual sample, not a second copy of the running client. There is deliberately
 * no Client, LunarisModel, server/profile key, host or action callback in this boundary.
 * Only the two sample tabs take input. The surrounding app already supplies the current
 * font, scale, Chrome, season and animation policy; repaint those same values here.
 */
@Composable
internal fun StudioLivePreview(
    appearance: Appearance, desktop: Boolean, time: FloatState, flag: CountryFlag?, modifier: Modifier = Modifier,
) {
    val look = LocalChrome.current
    var servers by rememberSaveable { mutableStateOf(false) }
    val screen = if (servers) StudioSample.Servers else StudioSample.Home
    val current = flag ?: sampleSweden
    val country = remember(current.region) {
        atlasLandmarks[current.region]?.country ?: otherRussianRegionName(current.region) ?: "Сервер"
    }
    val systemMotion = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val moonMotion = moonMotionEnabled() && appearance.animateTransitions
    val still = remember { mutableFloatStateOf(3f) }
    val water = LocalLandmarkMotion.current && appearance.animateLandmarks && systemMotion

    BoxWithConstraints(modifier.fillMaxWidth().testTag("studio-live-preview")) {
        val tight = !desktop
        val showInlineTitle = tight && maxWidth >= 310.dp && LocalDensity.current.fontScale <= 1.25f
        val short = maxHeight < 195.dp && desktop
        val sceneHeight = if (tight) 102.dp else (maxWidth * 1.13f).coerceIn(165.dp, 338.dp)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (tight) 4.dp else 9.dp)) {
            if (desktop && !short) {
                Text("Предпросмотр", Modifier.semantics { heading() }, color = look.ink,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showInlineTitle) {
                    Text("Предпросмотр", Modifier.weight(1f), color = look.ink,
                        style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val tabArea = if (showInlineTitle) Modifier.width(180.dp) else Modifier.fillMaxWidth()
                Row(tabArea.selectableGroup().background(look.field, RoundedCornerShape(10.dp))
                    .border(1.dp, look.line, RoundedCornerShape(10.dp)).padding(2.dp)) {
                    StudioSample.entries.forEach { tab ->
                        val chosen = tab == screen
                        val shape = RoundedCornerShape(8.dp)
                        Box(Modifier.weight(1f).heightIn(min = if (tight) 42.dp else 38.dp).clip(shape)
                            .background(if (chosen) look.primary else Color.Transparent)
                            .testTag("studio-preview-tab-" + tab.name.lowercase())
                            .chromeSelect(chosen, role = Role.Tab) { servers = tab == StudioSample.Servers }
                            .semantics { contentDescription = "Предпросмотр: " + tab.title }
                            .padding(horizontal = 3.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
                            Text(tab.title, color = if (chosen) look.onPrimary else look.ink,
                                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            val shape = RoundedCornerShape(if (tight) 11.dp else 16.dp)
            val chosenRegion = current.region
            val place = atlasLandmarks[chosenRegion]?.takeIf {
                !appearance.liteMode && appearance.showHall && appearance.showLandmarks && !appearance.moonCard && !servers
            }
            // Never install a pack to paint a thumbnail. The gallery alone exposes an explicit download.
            val land = rememberAtlasScene(place, appearance.pixelMode, autoRequest = false)
            val cardName = when {
                servers || appearance.liteMode -> null
                appearance.moonCard -> "Лунное озеро"
                place != null && land.art != null -> place.title
                place != null && land.remote -> "Панорама недоступна офлайн"
                appearance.showHall -> "Ратуша"
                else -> appearance.nature.title
            }
            val nav = if (appearance.navigation == "auto") (if (desktop) "left" else "bottom") else appearance.navigation
            val desc = "Макет: " + screen.title + ", " + (if (appearance.liteMode) "Lite" else "обычный режим") + ", " + country
            val info = listOfNotNull(
                if (appearance.liteMode && appearance.liteLake) "Лунный пейзаж" else appearance.effectiveWallpaper.title,
                cardName
            ).joinToString(" · ")
            CompositionLocalProvider(LocalLandmarkMotion provides water, LocalGlassBackdrop provides null) {
                // A single, non-actionable screen-reader description: decorative shortcuts within
                // the specimen are never mistaken for a second set of real VPN/navigation controls.
                BoxWithConstraints(Modifier.fillMaxWidth().height(sceneHeight).clip(shape)
                    .background(look.base).border(1.dp, look.line, shape)
                    .clearAndSetSemantics { testTag = "studio-preview-window"; contentDescription = desc; stateDescription = info }) {
                    val lake = appearance.liteMode && appearance.liteLake
                    val pictureMotion = moonMotion && water && (appearance.liteMode || servers || !appearance.showHall)
                    if (!lake) {
                        Wallpaper(appearance.effectiveWallpaper, appearance.intensity / 100f,
                            if (systemMotion) time else still, animateMoon = pictureMotion) {
                            if (appearance.showFlag && !appearance.liteMode)
                                FlagBackdrop(current, portrait = maxHeight > maxWidth, modifier = Modifier.matchParentSize(), blurRadius = 11.dp)
                        }
                    }
                    if (appearance.liteMode) {
                        LiteLandscape(maxWidth >= maxHeight * .82f, lake, light = 0f, animateWater = lake && moonMotion && water,
                            modifier = Modifier.matchParentSize())
                    }
                    val compact = tight || maxHeight < 165.dp
                    Row(Modifier.matchParentSize()) {
                        if (!appearance.liteMode && nav == "left") SampleNav(vertical = true, servers = servers, compact = compact)
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            if (!compact || desktop) PreviewBrand(appearance, compact)
                            if (!appearance.liteMode && nav == "top") SampleNav(false, servers, compact)
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                if (servers) SampleServerList(current, country, compact)
                                else if (appearance.liteMode) LiteSampleHome(country, current, compact)
                                else StandardSampleHome(appearance, current, country, place, land, compact, water)
                            }
                            if (!appearance.liteMode && nav == "bottom") SampleNav(false, servers, compact)
                        }
                        if (!appearance.liteMode && nav == "right") SampleNav(true, servers, compact)
                    }
                    if (LocalNewYear.current.enabled) NewYearLights(Modifier.fillMaxWidth().height(13.dp), shallow = true)
                }
            }
        }
    }
}

@Composable
private fun PreviewBrand(appearance: Appearance, compact: Boolean) {
    val look = LocalChrome.current
    Row(Modifier.fillMaxWidth().background(if (appearance.liteMode) Color(0x70090B29) else look.popup)
        .padding(horizontal = 9.dp, vertical = if (compact) 2.dp else 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        val ink = if (appearance.liteMode) Color.White else look.ink
        LineIcon(Glyph.Moon, 14.dp, if (appearance.liteMode) Color(0xFFDECDFF) else look.accentInk)
        Text(if (appearance.liteMode) "Lunaris Lite" else "Lunaris VPN", Modifier.weight(1f),
            color = ink, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (appearance.showQuickConnect && !appearance.liteMode) LineIcon(Glyph.Power, 13.dp, ink)
        LineIcon(Glyph.Settings, 13.dp, ink)
    }
}

@Composable
private fun SampleNav(vertical: Boolean, servers: Boolean, compact: Boolean) {
    val look = LocalChrome.current
    val items = if (compact && vertical) previewNav.take(3) else previewNav
    @Composable fun Dot(glyph: Glyph) {
        val active = glyph == (if (servers) Glyph.Servers else Glyph.Shield)
        Box(Modifier.size(if (compact) 14.dp else 20.dp)
            .background(if (active) look.primary else Color.Transparent, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center) {
            LineIcon(glyph, if (compact) 9.dp else 13.dp, if (active) look.onPrimary else look.muted)
        }
    }
    if (vertical) {
        Column(Modifier.width(if (compact) 19.dp else 27.dp).fillMaxHeight().background(look.popup)
            .padding(vertical = 3.dp), verticalArrangement = Arrangement.SpaceEvenly,
            horizontalAlignment = Alignment.CenterHorizontally) { items.forEach { Dot(it) } }
    } else {
        Row(Modifier.fillMaxWidth().height(if (compact) 16.dp else 24.dp).background(look.popup),
            horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            items.forEach { Dot(it) }
        }
    }
}

@Composable
private fun StandardSampleHome(appearance: Appearance, flag: CountryFlag, country: String, place: AtlasLandmark?,
    atlas: AtlasScene, compact: Boolean, water: Boolean) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(if (compact) 7.dp else 11.dp)
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = if (compact) 12.dp else 10.dp,
        vertical = if (compact) 3.dp else 9.dp), contentAlignment = Alignment.Center) {
        val cardWidth = (maxWidth * (if (compact) .69f else .93f))
            .coerceAtMost((maxHeight - if (compact) 0.dp else 30.dp).coerceAtLeast(24.dp) * LANDMARK_ASPECT_RATIO)
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 7.dp)) {
            val docked = (place != null && atlas.art != null) ||
                (!appearance.showHall && !appearance.moonCard && appearance.nature != NatureLandscape.Default)
            Box(Modifier.width(cardWidth).aspectRatio(LANDMARK_ASPECT_RATIO).clip(shape)
                .background(look.panel).border(1.dp, look.line, shape)) {
                when {
                    appearance.moonCard -> LiteLandscape(wide = true, lake = true, light = 0f,
                        animateWater = water && moonMotionEnabled(), modifier = Modifier.matchParentSize())
                    appearance.showHall -> LandmarkOrHallBackground(HallScene(flag, water, look.dark, place,
                        pixelMode = appearance.pixelMode), compact = true, modifier = Modifier.matchParentSize(), art = atlas.art)
                    appearance.nature != NatureLandscape.Default -> NatureBackground(appearance.nature, appearance.pixelMode, Modifier.matchParentSize())
                    look.theme != "simple" -> Box(Modifier.matchParentSize().horizon(look, true))
                }
                val diameter = if (compact) 20.dp else if (docked) 31.dp else 43.dp
                Box(Modifier.align(if (docked) Alignment.BottomEnd else Alignment.Center)
                    .padding(if (compact) 3.dp else 6.dp)) {
                    SamplePower(diameter, moon = appearance.moonCard)
                }
                if (compact || (place != null && atlas.art == null && atlas.remote)) {
                    val title = if (place != null && atlas.art == null && atlas.remote) "Нет панорамы" else country
                    Text(title, Modifier.align(Alignment.BottomStart).padding(3.dp)
                        .background(Color(0xBB111424), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
                        fontSize = 9.sp, lineHeight = 12.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (!compact) PreviewCountryRow(flag, country)
        }
    }
}

@Composable
private fun LiteSampleHome(country: String, flag: CountryFlag, compact: Boolean) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        SamplePower(if (compact) 35.dp else 63.dp, moon = true)
        Spacer(Modifier.height(if (compact) 4.dp else 12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            FlagThumbnail(flag, Modifier.size(15.dp, 10.dp))
            Text(country, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = if (compact) 11.sp else 14.sp,
                lineHeight = if (compact) 14.sp else 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Draw-only version of the existing power glyph. No click action or platform interaction source. */
@Composable
private fun SamplePower(diameter: Dp, moon: Boolean) {
    val look = LocalChrome.current
    val ink = if (moon) Color(0xFFEBE9FF) else look.ink
    Canvas(Modifier.size(diameter)) {
        val r = size.minDimension / 2f
        if (r <= 0f) return@Canvas
        if (moon) drawCircle(Brush.radialGradient(listOf(Color(0xF0605F8F), Color(0xF020203C))), r * .86f)
        else drawCircle(look.popup.copy(alpha = 1f), r * .96f)
        drawCircle(ink.copy(alpha = .8f), r * .83f, style = Stroke(1.dp.toPx()))
        drawCircle(ink.copy(alpha = .38f), r * .97f, style = Stroke(.7.dp.toPx()))
        drawPowerSymbol(PowerPhase.Idle, ink)
    }
}

@Composable
private fun PreviewCountryRow(flag: CountryFlag, name: String, selected: Boolean = true, compact: Boolean = false) {
    val look = LocalChrome.current
    val shape = RoundedCornerShape(if (compact) 6.dp else 9.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(look.popup)
        .border(1.dp, if (selected) look.accentInk.copy(alpha = .68f) else look.line, shape)
        .padding(horizontal = 7.dp, vertical = if (compact) 3.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FlagThumbnail(flag, Modifier.size(18.dp,12.dp))
        Text(name, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 15.sp,
            color = look.ink, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) Box(Modifier.size(5.dp).background(look.accentInk, CircleShape))
    }
}

@Composable
private fun SampleServerList(flag: CountryFlag, country: String, compact: Boolean) {
    val other = if (flag.region == "fi") sampleSweden else requireNotNull(flagForRegion("fi"))
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 15.dp else 10.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 7.dp)) {
        PreviewCountryRow(flag, country, selected = true, compact = compact)
        PreviewCountryRow(other, atlasLandmarks.getValue(other.region).country, selected = false, compact = compact)
    }
}
