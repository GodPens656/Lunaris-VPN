package dev.sever.client

import kotlinx.serialization.json.JsonObject

// This stage is authored by the local engine, not by a remote server or an error log.
internal fun JsonObject.automaticCoreStage(): String? =
    text("automatic_core_stage")?.trim()?.takeIf {
        text("status") == "connecting" && flag("core_selecting") && it.isNotEmpty()
    }?.take(120)

internal fun JsonObject.automaticCoreRecipe(): String? {
    val recipe = this["automatic_core_config"] as? JsonObject ?: return null
    val selected = text("selected") ?: return null
    if (recipe.text("profile_key") != selected) return null
    val core = when (recipe.text("core")) {
        "sing-box-only", "sing_box", "singbox" -> "sing-box"
        "sing-box" -> "sing-box / Xray"
        "hybrid", "xray" -> "Xray"
        "mihomo" -> "Mihomo"
        "concord" -> "Concord"
        else -> return null
    }
    val mux = when (recipe.text("mux")) {
        "xray", "mux_cool" -> "MUX.Cool"
        "h2mux" -> "h2mux"
        "smux" -> "smux"
        "yamux" -> "yamux"
        "off" -> null
        else -> return null
    }
    val transport = listOfNotNull("фрагментация".takeIf { recipe.flag("fragment") }, mux)
    val label = if (recipe.flag("validated")) "Подобранный вариант" else "Сохранённый вариант"
    return "$label: $core · " + (if (transport.isEmpty()) "без фрагментации и MUX" else transport.joinToString(" + "))
}
