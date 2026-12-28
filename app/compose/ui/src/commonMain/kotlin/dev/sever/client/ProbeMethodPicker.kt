package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.serialization.json.JsonPrimitive

private val probeMethods = listOf(
    "tcp" to "TCP/UDP", "icmp" to "ICMP", "proxy" to "PROXY GET", "incy" to "Incy Ping (оценка)"
)

// Match the backend default on a fresh install and while the saved snapshot is loading.
internal fun selectedProbeMethod(saved: String?): String =
    saved?.takeIf { candidate -> probeMethods.any { it.first == candidate } } ?: "proxy"

@Composable
internal fun ProbeMethodPicker(
    model: LunarisModel, label: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, showHelp: Boolean = false,
) {
    val method = selectedProbeMethod(model.settings.text("latency_method"))
    Column(modifier) {
        Picker(label, method, probeMethods, Modifier.fillMaxWidth(), enabled) {
            model.save("latency_method", JsonPrimitive(it))
        }
        if (showHelp && method == "incy") {
            Caption("Incy Ping: время GET через выбранный сервер делится примерно на 3,3. Это оценка, а не ICMP-пинг.")
        }
    }
}
