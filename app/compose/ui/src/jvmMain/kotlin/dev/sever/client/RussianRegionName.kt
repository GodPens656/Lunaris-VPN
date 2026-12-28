package dev.sever.client

import java.util.Locale

private val russian = Locale.forLanguageTag("ru")
private val knownRegions by lazy { Locale.getISOCountries().toSet() }

internal actual fun otherRussianRegionName(region: String): String? {
    val code = region.uppercase(Locale.ROOT)
    if (code !in knownRegions) return null
    return Locale.Builder().setRegion(code).build().getDisplayCountry(russian)
        .takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
}
