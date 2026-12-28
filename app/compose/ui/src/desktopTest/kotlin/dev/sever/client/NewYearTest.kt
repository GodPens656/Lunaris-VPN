package dev.sever.client

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NewYearTest {
    @Test fun followsLocalMidnightAcrossTheYearBoundary() {
        fun midnight(date: String) = LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val start = midnight("2026-12-01")
        val end = midnight("2027-01-15")
        assertFalse(isNewYearSeason(start - 1))
        assertTrue(isNewYearSeason(start))
        assertTrue(isNewYearSeason(midnight("2027-01-01")))
        assertTrue(isNewYearSeason(end - 1))
        assertFalse(isNewYearSeason(end))
    }

    @Test fun appearanceKeepsTheSelectedModeAndDefaultsToAutomatic() {
        assertEquals(NewYearMode.Auto, Appearance.decode(null).newYear)
        assertEquals(NewYearMode.Auto, Appearance.decode("""{"lite_mode":true}""").newYear)
        assertEquals(NewYearMode.Auto, Appearance.decode("""{"new_year":"unknown"}""").newYear)
        for (mode in NewYearMode.entries) {
            val settings = Appearance(newYear = mode, wallpaper = WallpaperMode.Stars)
            assertEquals(settings, Appearance.decode(settings.encode()))
        }
    }
}
