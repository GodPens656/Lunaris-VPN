package dev.sever.client

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal const val resetUnavailableHint = "Для сброса отключите VPN и дождитесь завершения активной операции."

internal fun JsonObject.allowsSettingsReset(): Boolean =
    text("status") in setOf("disconnected", "error") &&
        (this["active"] == null || this["active"] == JsonNull) &&
        !flag("core_selecting") && !flag("auto_selecting") && !flag("measuring") &&
        text("connection_error_code") != "traffic_blocked"

// Called only after the backend has accepted the idle-only reset. Keep the two local
// stores independent: never claim complete success if either failed to persist.
internal suspend fun restoreLocalDefaults(platform: AppPlatform, apply: (Appearance) -> Unit): List<String> {
    val failures = mutableListOf<String>()
    try {
        val look = Appearance()
        platform.storeAppearanceDefaults(look.encode())
        apply(look)
    } catch (e: CancellationException) { throw e }
      catch (_: Exception) { failures.add("оформление") }
    try {
        platform.mobileVpnControls?.restoreDefaults()
    } catch (e: CancellationException) { throw e }
      catch (_: Exception) { failures.add("настройки Android") }
    return failures
}
