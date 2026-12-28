package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandardMoonWallpaperTest {
    @Test fun newStandardAppearanceAndResetSerializationUseTheWholeWindowNotTheConnectionCard() {
        for (fresh in listOf(Appearance(), Appearance.decode(null), Appearance.decode(Appearance().encode()))) {
            val standard = fresh.copy(liteMode = false)
            assertEquals(WallpaperMode.Moon, standard.effectiveWallpaper)
            assertFalse(standard.moonCard)
            assertTrue(standard.showHall && standard.showLandmarks)
            assertEquals(standard, Appearance.decode(standard.encode()))
        }
    }

    @Test fun existingOffProceduralChoicesAndLegacySparseAppearancesSurvive() {
        for (choice in WallpaperMode.entries) {
            val id = choice.id
            val previous = Appearance.decode("""{"lite_mode":false,"wallpaper":"$id","pixel_mode":true}""")
            assertEquals(choice, previous.effectiveWallpaper)
            assertTrue(previous.pixelMode)
            assertEquals(previous, Appearance.decode(previous.encode()))
        }
        assertEquals(WallpaperMode.Waves, Appearance.decode("""{"theme":"simple","lite_mode":false}""").effectiveWallpaper)
    }

    @Test fun liteLakeAndItsExistingFallbackAreIndependentOfTheStandardWallpaper() {
        val standard = Appearance(liteMode = false)
        val lite = Appearance.decode(standard.copy(liteMode = true).encode())
        assertTrue(lite.liteLake)
        assertEquals(WallpaperMode.Waves, lite.copy(liteLake = false).effectiveWallpaper)
        assertEquals(WallpaperMode.Moon, lite.copy(liteMode = false).effectiveWallpaper)
        val noArt = Appearance.decode("""{"lite_mode":true,"lite_lake":false,"wallpaper":"none"}""")
        assertFalse(noArt.liteLake)
        assertEquals(WallpaperMode.Off, noArt.effectiveWallpaper)
    }
}
