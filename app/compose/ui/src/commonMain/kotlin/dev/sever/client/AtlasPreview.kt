package dev.sever.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/** Previewing a location never creates a VPN profile or changes the live server. */
@Composable
internal fun AtlasPreviewSection(appearance: Appearance, desktop: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf("nl") }
    val options = remember {
        atlasLandmarks.values.sortedBy { it.country }.map { it.region to it.country }
    }
    ChromeButton(
        if (open) "Скрыть предпросмотр" else "Предпросмотр ${atlasLandmarks.size} панорам",
        { open = !open }, glyph = Glyph.Globe,
    )
    if (!open) return
    val place = atlasLandmarks[selected] ?: atlasLandmarks.getValue("nl")
    Picker("Страна или регион", place.region, options) { selected = it }
    val look = LocalChrome.current
    val atlas = rememberAtlasScene(place, appearance.pixelMode)
    Caption(place.title)
    Box(Modifier.fillMaxWidth().aspectRatio(LANDMARK_ASPECT_RATIO)
        .clip(RoundedCornerShape(13.dp))) {
        LandmarkOrHallBackground(HallScene(null, appearance.animateLandmarks && !appearance.liteMode,
            look.dark, place, pixelMode = appearance.pixelMode), !desktop, Modifier.matchParentSize(), atlas.art)
    }
    AtlasDownloadStrip(atlas)
    Caption(when {
        atlas.art != null && atlas.remote -> "Скачано · доступно без интернета"
        atlas.art != null -> "Встроено · доступно без интернета"
        else -> "Предпросмотр не меняет выбранный сервер."
    })
}
