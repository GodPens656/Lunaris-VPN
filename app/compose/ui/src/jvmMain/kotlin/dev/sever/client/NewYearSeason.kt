package dev.sever.client

import java.time.Instant
import java.time.ZoneId

internal actual fun isNewYearSeason(epochMillis: Long): Boolean {
    val date = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
    return date.monthValue == 12 || (date.monthValue == 1 && date.dayOfMonth <= 14)
}
