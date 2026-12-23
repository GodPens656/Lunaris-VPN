package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.serialization.json.JsonPrimitive

private val probeMethods = listOf(
    "tcp" to "TCP/UDP", "icmp" to "ICMP", "proxy" to "PROXY GET", "incy" to "Incy Ping (оценка)"
)

@Composable
internal fun ProbeMethodPicker(
    model: LunarisModel, label: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, showHelp: Boolean = false,
) {
    val method = model.settings.text("latency_method")
        ?.takeIf { saved -> probeMethods.any { it.first == saved } } ?: "incy"
    Column(modifier) {
        Picker(label, method, probeMethods, Modifier.fillMaxWidth(), enabled) {
            model.save("latency_method", JsonPrimitive(it))
        }
        if (showHelp && method == "incy") {
            Caption("Incy Ping: время GET через выбранный сервер делится примерно на 3,3. Это оценка, а не ICMP-пинг.")
        }
    }
}
