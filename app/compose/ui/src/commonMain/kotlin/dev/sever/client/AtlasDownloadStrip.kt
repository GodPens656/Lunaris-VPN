package dev.sever.client

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun atlasMiB(bytes: Long): String {
    val tenths = (bytes * 10 + 524288) / 1048576
    return (tenths / 10).toString() + "," + (tenths % 10)
}

@Composable
internal fun AtlasDownloadStrip(atlas: AtlasScene) {
    if (!atlas.remote && atlas.unreadable) Caption("Не удалось открыть встроенную панораму. Показан стандартный фон.")
    // A transfer can outlive the selected country/style; keep its progress and Cancel available.
    AtlasPackStrip(atlas, false)
    AtlasPackStrip(atlas, true)
}

@Composable
private fun AtlasPackStrip(atlas: AtlasScene, pixel: Boolean) {
    val source = atlas.source
    val selected = pixel == atlas.pixel && atlas.remote && atlas.art == null
    if (!selected && source == null) return
    val current = if (source == null) AtlasTransfer(AtlasPhase.Failed, problem = AtlasProblem.Storage)
        else source.progress(pixel).collectAsState().value
    val active = current.phase == AtlasPhase.Downloading || current.phase == AtlasPhase.Verifying || current.phase == AtlasPhase.Checking
    if (!selected && !active) return
    if (current.phase == AtlasPhase.Ready && !atlas.unreadable) return
    val decodeFailure = current.phase == AtlasPhase.Ready
    val retry: (() -> Unit)? = if (source == null) null else ({
        if (decodeFailure) atlas.retryDecode() else source.ensure(pixel, manual = true)
    })
    AtlasTransferPanel(pixel, if (decodeFailure) current.copy(phase = AtlasPhase.Failed, problem = AtlasProblem.Integrity) else current,
        retry = retry, cancel = { source?.cancel(pixel) }, showingFallback = selected)
}

/** Independent of VPN status; never covers a button. It grows vertically on narrow layouts or large fonts. */
@Composable
internal fun AtlasTransferPanel(pixel: Boolean, state: AtlasTransfer, retry: (() -> Unit)?, cancel: () -> Unit, showingFallback: Boolean = true) {
    val look = LocalChrome.current
    val motion = LocalScreenTransitions.current && LocalLandmarkMotion.current &&
        (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val downloading = state.phase == AtlasPhase.Downloading
    val active = downloading || state.phase == AtlasPhase.Verifying || state.phase == AtlasPhase.Checking
    val progress = if (state.total > 0) (state.bytes.toFloat() / state.total).coerceIn(0f, 1f) else 0f
    val animated by animateFloatAsState(progress, tween(if (motion) 180 else 0), label = "atlas-bytes")
    val title = when (state.phase) {
        AtlasPhase.Downloading -> "Скачиваем панорамы"
        AtlasPhase.Checking -> "Проверяем сохранённые панорамы"
        AtlasPhase.Verifying -> "Проверяем скачанные файлы"
        AtlasPhase.Cancelled -> "Скачивание отменено"
        AtlasPhase.Failed -> when (state.problem) {
            AtlasProblem.Unpublished -> "Пакет пока не опубликован на GitHub"
            AtlasProblem.Integrity -> "Не удалось проверить файлы"
            AtlasProblem.Storage -> "Не удалось открыть хранилище панорам"
            AtlasProblem.Manifest -> "Не удалось прочитать список панорам"
            AtlasProblem.Busy -> "Пакет открыт в другом окне"
            else -> "Не удалось скачать панорамы"
        }
        else -> "Пакет панорам"
    }
    val detail = when {
        downloading && state.total > 0 -> atlasMiB(state.bytes) + " из " + atlasMiB(state.total) + " МиБ · " + (progress * 100).toInt() + "%"
        state.phase == AtlasPhase.Checking -> if (showingFallback) "Пока показываем стандартный фон." else "Открывать эту панораму необязательно."
        state.phase == AtlasPhase.Verifying -> "Почти готово. Затем панорамы будут доступны офлайн."
        state.phase == AtlasPhase.Failed && state.problem == AtlasProblem.Network -> "Проверьте интернет или попробуйте позже. Кнопка VPN остаётся доступной."
        state.total > 0 -> "Пакет " + atlasMiB(state.total) + " МиБ · показан стандартный фон"
        else -> "Показан стандартный фон. Кнопка VPN остаётся доступной."
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
        .clip(RoundedCornerShape(12.dp)).background(look.field).padding(start = 14.dp, end = 8.dp, top = 9.dp, bottom = 10.dp)
        .testTag("atlas-transfer"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (pixel) "ПИКСЕЛЬНЫЙ АТЛАС · 54" else "РЕАЛИСТИЧНЫЙ АТЛАС · 42",
                    color = look.accentInk, fontWeight = FontWeight.SemiBold, fontSize = 10.sp, letterSpacing = 0.6.sp)
                Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = look.ink,
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp)
            }
            if (active || retry != null) {
                val label = when {
                    active -> "Отмена"
                    state.phase == AtlasPhase.Failed -> "Повторить"
                    else -> "Скачать"
                }
                TextButton(onClick = if (active) cancel else retry ?: {}, modifier = Modifier.heightIn(min = 48.dp)
                    .testTag("atlas-action")) { Text(label, color = look.accentInk, fontSize = 13.sp) }
            }
        }
        if (active) {
            val bar = Modifier.fillMaxWidth().padding(end = 6.dp).height(4.dp).testTag("atlas-progress")
            if ((downloading && state.total > 0 && state.bytes > 0) || !motion) {
                LinearProgressIndicator(progress = { if (downloading) animated else if (state.phase == AtlasPhase.Verifying) 1f else 0f },
                    modifier = bar, color = look.accentInk, trackColor = look.line)
            } else LinearProgressIndicator(modifier = bar, color = look.accentInk, trackColor = look.line)
        }
        Text(detail, Modifier.padding(top = 2.dp, end = 4.dp), color = look.muted, fontSize = 12.sp, lineHeight = 16.sp)
    }
}
