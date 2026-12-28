package dev.sever.client

internal data class LiteServerLabel(val country: String?, val server: String)

// Only a flag at the beginning identifies the location. A later one may refer
// to routing, the carrier, or a subscription group, and is never a fallback.
internal fun liteServerLabel(selectedName: String?): LiteServerLabel? {
    val name = selectedName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val first = name.regionLetter(0)
    val second = name.regionLetter(2)
    val region = if (first != null && second != null) "$first$second" else null
    val country = region?.let { atlasLandmarks[it]?.country ?: otherRussianRegionName(it) }
    return LiteServerLabel(country, name)
}

// Both supported targets use the platform's offline Russian country names.
internal expect fun otherRussianRegionName(region: String): String?
