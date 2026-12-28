package dev.sever.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val galleryPlaces = atlasLandmarks.values.sortedBy { it.country }
private fun String.searchable() = trim().lowercase().replace('ё', 'е')
internal fun galleryPlaces(query: String): List<AtlasLandmark> {
    val words = query.searchable().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return galleryPlaces
    return galleryPlaces.filter { place ->
        val text = "${place.country} ${place.locality} ${place.title} ${place.region}".searchable()
        words.all(text::contains)
    }
}

private fun galleryStatus(scene: AtlasScene, state: AtlasTransfer): String = when {
    scene.unreadable -> "Не удалось открыть изображение"
    scene.art != null -> if (scene.remote) "Скачано · доступно офлайн" else "Встроено · доступно офлайн"
    !scene.remote -> "Открываем встроенную панораму…"
    scene.checkingCache -> "Проверяем сохранённые панорамы…"
    scene.source == null -> "Пакет недоступен на этом устройстве"
    else -> when (state.phase) {
        AtlasPhase.Idle -> "Пакет не скачан"
        AtlasPhase.Checking -> "Проверяем сохранённые панорамы…"
        AtlasPhase.Downloading -> "Скачиваем пакет панорам…"
        AtlasPhase.Verifying -> "Проверяем скачанные файлы…"
        AtlasPhase.Ready -> "Открываем панораму…"
        AtlasPhase.Cancelled -> "Скачивание отменено"
        AtlasPhase.Failed -> when (state.problem) {
            AtlasProblem.Network -> "Нет связи с сервером загрузки"
            AtlasProblem.Unpublished -> "Пакет не опубликован"
            AtlasProblem.Integrity -> "Не удалось проверить пакет"
            AtlasProblem.Manifest -> "Не удалось прочитать список панорам"
            AtlasProblem.Busy -> "Пакет занят в другом окне"
            else -> "Не удалось открыть хранилище"
        }
    }
}

/**
 * A preview-only catalogue. The currently viewed country is not a setting and cannot
 * change a VPN profile. Searching/scrolling renders only flag-atlas entries and text;
 * at most one full-sized scene is loaded here and no composable starts a download.
 */
@Composable
internal fun StudioPanoramaGallery(appearance: Appearance, desktop: Boolean, modifier: Modifier = Modifier,
    flag: CountryFlag? = null) {
    val look = LocalChrome.current
    val interactive = LocalDialogInteractive.current
    val currentRegion = flag?.region?.takeIf(atlasLandmarks::containsKey) ?: "se"
    var selected by rememberSaveable(currentRegion) { mutableStateOf(currentRegion) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    val place = atlasLandmarks[selected] ?: atlasLandmarks.getValue(currentRegion)
    val pixel = appearance.pixelMode
    val scene = rememberAtlasScene(place, pixel, autoRequest = false)
    val transfer = scene.source?.progress(pixel)?.collectAsState()?.value ?: AtlasTransfer()
    val status = galleryStatus(scene, transfer)
    val shape = RoundedCornerShape(14.dp)
    val label = if (browsing) "Скрыть галерею" else "Галерея"

    Column(modifier.fillMaxWidth().testTag("studio-gallery"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().clip(shape).background(look.field).border(1.dp, look.line, shape)
            .chromeClick(enabled = interactive, role = Role.Button) { browsing = !browsing }.testTag("studio-gallery-toggle")) {
            if (scene.art != null) {
                Box(Modifier.fillMaxWidth().aspectRatio(LANDMARK_ASPECT_RATIO)) {
                    LandmarkOrHallBackground(HallScene(null, appearance.animateLandmarks && !appearance.liteMode && browsing,
                        look.dark, place, pixelMode = pixel), !desktop, Modifier.matchParentSize(), scene.art)
                }
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                    Color.Transparent, Color.Black.copy(alpha = .14f), Color.Black.copy(alpha = .88f)))))
            } else {
                Spacer(Modifier.fillMaxWidth().height(100.dp))
                LineIconPlaceholder(Modifier.align(Alignment.TopEnd).padding(14.dp))
            }
            val ink = if (scene.art != null) Color.White else look.ink
            Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(place.locality, color = ink, fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        flagForRegion(place.region)?.let { FlagThumbnail(it, Modifier.size(19.dp, 13.dp)) }
                        Text(place.country, color = ink, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
                Row(Modifier.clip(RoundedCornerShape(7.dp)).background(if (scene.art != null) Color(0xDB171822) else look.popup)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    LineIcon(if (browsing) Glyph.Close else Glyph.Globe, 14.dp, ink)
                    Text(if (browsing) "Скрыть" else label, color = ink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
        Text(place.title, color = look.ink, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
        Caption(status, Modifier.testTag("studio-gallery-status").semantics { liveRegion = LiveRegionMode.Polite })
        val src = scene.source
        if (scene.remote && src != null && scene.art == null && !scene.checkingCache) {
            when {
                scene.unreadable && transfer.phase == AtlasPhase.Ready ->
                    ChromeButton("Повторить открытие", { if (interactive) scene.retryDecode() }, glyph = Glyph.Refresh, enabled = interactive)
                transfer.phase == AtlasPhase.Idle || transfer.phase == AtlasPhase.Cancelled || transfer.phase == AtlasPhase.Failed -> {
                    val size = if (transfer.total > 0) " · ${atlasMiB(transfer.total)} МиБ" else ""
                    val count = if (pixel) atlasLandmarks.size else atlasLandmarks.size - atlasBuiltins.size
                    Caption(if (pixel) "Пиксельный пакет: $count панорамы." else "Реалистичный пакет: $count панорамы.")
                    ChromeButton(if (transfer.phase == AtlasPhase.Failed) "Повторить загрузку$size" else "Скачать пакет$size",
                        { if (interactive) src.ensure(pixel, manual = true) }, Modifier.testTag("studio-gallery-download"), glyph = Glyph.Down, enabled = interactive)
                }
            }
        }
        // Keep Cancel available if a download continues after switching countries/styles.
        if (src != null) {
            for (p in listOf(false, true)) {
                val t = src.progress(p).collectAsState().value
                if (t.phase == AtlasPhase.Downloading || t.phase == AtlasPhase.Checking || t.phase == AtlasPhase.Verifying)
                    GalleryPackProgress(p, t) { src.cancel(p) }
            }
        }
        if (browsing) {
            val matches = remember(search) { galleryPlaces(search) }
            val listState = rememberLazyListState()
            LaunchedEffect(search) { listState.scrollToItem(0) }
            ChromeField(search, { search = it }, "Страна, город или достопримечательность",
                Modifier.fillMaxWidth().testTag("studio-gallery-search"), search = true)
            if (matches.isEmpty()) Caption("Ничего не найдено. Попробуйте другое название.")
            else {
                Caption("Найдено: ${matches.size} из ${atlasLandmarks.size}")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (desktop) 270.dp else 235.dp).testTag("studio-gallery-list"),
                    state = listState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(matches, key = { it.region }) { item ->
                        val active = item.region == place.region
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                            .background(if (active) look.accent.copy(alpha = .13f) else Color.Transparent)
                            .chromeSelect(active, enabled = interactive, role = Role.RadioButton) { selected = item.region; browsing = false }
                            .heightIn(min = 48.dp).padding(horizontal = 9.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                            flagForRegion(item.region)?.let { FlagThumbnail(it, Modifier.size(25.dp, 18.dp)) }
                            Column(Modifier.weight(1f)) {
                                Text(item.country, fontWeight = FontWeight.Medium, color = look.ink,
                                    fontSize = 14.sp, lineHeight = 18.sp)
                                Text(item.locality + " · " + item.title, color = look.muted, fontSize = 12.sp,
                                    lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            ChromeRadio(active)
                        }
                    }
                }
            }
            Caption("Галерея меняет только предпросмотр, не выбранный сервер.")
        }
    }
}

@Composable
private fun LineIconPlaceholder(modifier: Modifier) {
    Box(modifier) { LineIcon(Glyph.Globe, 26.dp, LocalChrome.current.muted.copy(alpha = .55f)) }
}

@Composable
private fun GalleryPackProgress(pixel: Boolean, t: AtlasTransfer, cancel: () -> Unit) {
    val look = LocalChrome.current
    val prefix = if (pixel) "Пиксельный пакет" else "Реалистичный пакет"
    val ratio = if (t.total > 0) (t.bytes.toDouble() / t.total).coerceIn(0.0, 1.0).toFloat() else 0f
    val detail = when (t.phase) {
        AtlasPhase.Checking -> "проверка кэша"
        AtlasPhase.Verifying -> "проверка файлов"
        else -> if (t.total > 0) "${atlasMiB(t.bytes)} / ${atlasMiB(t.total)} МиБ" else "загрузка"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("$prefix · $detail", Modifier.weight(1f), fontSize = 12.sp, color = look.muted)
            val interactive = LocalDialogInteractive.current
            ChromeButton("Отмена", { if (interactive) cancel() }, enabled = interactive)
        }
        LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth().height(3.dp),
            color = look.accentInk, trackColor = look.line)
    }
}
