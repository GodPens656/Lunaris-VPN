package dev.sever.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*

internal val liteProbeProtocols = setOf("vless", "trojan", "hysteria2", "qwdtt")
private val movingConnectionStates = setOf("connecting", "disconnecting")

// qWDTT can only be tested through its proxy. Keep the saved method for ordinary profiles.
internal fun liteProbeMethod(profile: JsonObject?, preference: String?): String =
    if (profile?.text("protocol") == "qwdtt") "proxy" else selectedProbeMethod(preference)

// A batch has one method. A mixed qWDTT batch uses PROXY GET for every row,
// without changing the saved method for the next individual check.
internal fun liteDisplayPreference(snapshot: JsonObject?, preference: String?): String? =
    if (snapshot?.text("latency_method_used") == "proxy" && (snapshot.number("measure_total") ?: 0.0) > 1)
        "proxy" else preference

internal enum class LiteLatencyTint(val color: Color, val description: String) {
    Empty(Color.Black, "Нет результата"),
    Failed(Color.Black, "Проверка не удалась"),
    Neutral(Color(0xFFD8CCFF), "Задержка измерена"),
    Green(Color(0xFF69EBC1), "Низкая задержка"),
    Yellow(Color(0xFFFFDC91), "Средняя задержка"),
    Red(Color(0xFFFF999F), "Высокая задержка")
}

// Incy is an estimate, with its own thresholds rather than TCP or PROXY GET's.
internal fun liteLatencyTint(method: String, ms: Double?): LiteLatencyTint {
    if (ms == null || !ms.isFinite() || ms < 1.0) return LiteLatencyTint.Empty
    return when (method) {
        "proxy" -> when { ms < 800.0 -> LiteLatencyTint.Green; ms <= 1000.0 -> LiteLatencyTint.Yellow; else -> LiteLatencyTint.Red }
        "incy" -> when { ms < 80.0 -> LiteLatencyTint.Green; ms < 120.0 -> LiteLatencyTint.Yellow; else -> LiteLatencyTint.Red }
        "tcp", "icmp" -> when { ms <= 40.0 -> LiteLatencyTint.Green; ms <= 80.0 -> LiteLatencyTint.Yellow; else -> LiteLatencyTint.Red }
        else -> LiteLatencyTint.Neutral
    }
}

internal fun liteLatencyResult(snapshot: JsonObject?, key: String?, method: String): JsonObject? =
    if (snapshot?.text("selected") == key) liteProfileLatencyResult(snapshot, key, method) else null

// The engine already omits expired samples. In the picker each row may display its own
// result; the main control above must additionally match the currently selected profile.
internal fun liteProfileLatencyResult(snapshot: JsonObject?, key: String?, method: String): JsonObject? {
    if (snapshot == null || key.isNullOrEmpty() || snapshot.text("latency_method_used") != method) return null
    return snapshot.obj("latency")[key] as? JsonObject
}

internal fun liteResultTint(method: String, result: JsonObject?): LiteLatencyTint =
    if (result?.text("error") != null) LiteLatencyTint.Failed
    else liteLatencyTint(method, result?.number("milliseconds"))

@Composable
internal fun LiteLatencyButton(snapshot: JsonObject?, profile: JsonObject?, model: LunarisModel, modifier: Modifier) {
    val method = liteProbeMethod(profile, liteDisplayPreference(snapshot, model.settings.text("latency_method")))
    val key = profile?.text("key")
    val supported = key != null && profile?.text("protocol") in liteProbeProtocols
    val result = liteLatencyResult(snapshot, key, method)
    val tone = liteResultTint(method, result)
    val measuring = snapshot?.flag("measuring") == true
    val thisProbe = measuring && key != null && snapshot?.text("single_measure_key") == key
    val enabled = supported && !model.busy && (thisProbe || (!measuring && snapshot?.text("status") !in movingConnectionStates))
    val waiting = thisProbe || (measuring && result == null)
    val answer = when {
        !supported -> if (key == null) "Сервер не выбран" else "Недоступно для этого профиля"
        measuring && !thisProbe -> "Идёт другой замер"
        thisProbe -> "Идёт проверка"
        else -> tone.description
    }
    val action = if (thisProbe) "Остановить замер задержки" else "Проверить задержку выбранного сервера"
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(tone.color)
        .semantics { contentDescription = action; stateDescription = answer }
        .chromeClick(enabled = enabled, role = Role.Button) {
            if (thisProbe) model.command("cancel_measure")
            else model.command("measure", buildJsonObject {
                put("selected", true)
                if (profile?.text("protocol") == "qwdtt") put("method", method)
            })
        }.size(width = 52.dp, height = 48.dp), contentAlignment = Alignment.Center) {
        LiteLatencySignal(tone, waiting && supported)
    }
}

// Passive status for a row in the Lite picker: never put a second click target inside the radio.
@Composable
internal fun LiteProfileLatencyMark(tone: LiteLatencyTint) {
    Box(Modifier.size(26.dp).background(tone.color, RoundedCornerShape(8.dp))
        .semantics { contentDescription = "Проверка задержки: " + tone.description },
        contentAlignment = Alignment.Center) {
        LiteLatencySignal(tone)
    }
}

@Composable
private fun LiteLatencySignal(tone: LiteLatencyTint, waiting: Boolean = false) {
    val ink = if (tone.color == Color.Black) Color(0xFFCDCEE3) else Color(0xFF19232C)
    if (waiting) CircularProgressIndicator(Modifier.size(16.dp), color = ink, strokeWidth = 2.dp)
    else Canvas(Modifier.size(16.dp)) {
        for (i in 0..3) {
            val x = size.width * (.12f + i * .25f)
            drawLine(ink, Offset(x, size.height * .88f), Offset(x, size.height * (.74f - i * .20f)),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
        if (tone == LiteLatencyTint.Failed) {
            val start = Offset(size.width * .08f, size.height * .08f)
            val end = Offset(size.width * .92f, size.height * .92f)
            // Leave a gap between the slash and the bars even at the small list size.
            drawLine(tone.color, start, end, strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(ink, start, end, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}
