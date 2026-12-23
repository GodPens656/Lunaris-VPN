package dev.sever.client

import kotlin.test.*

class PowerPresentationTest {
    @Test fun pixelModeOverridesTheFontWithoutLosingPreferences() {
        val saved = Appearance.decode("""{"font":"serif","show_hall":false,"nature":"falls"}""")
        assertFalse(saved.pixelMode)
        assertEquals("serif", saved.effectiveFont)
        val pixel = Appearance.decode(saved.copy(pixelMode = true).encode())
        assertTrue(pixel.pixelMode)
        assertEquals("monocraft", pixel.effectiveFont)
        assertEquals(NatureLandscape.Falls, pixel.nature)
        assertEquals(saved, pixel.copy(pixelMode = false))
        assertEquals("serif", pixel.copy(pixelMode = false).effectiveFont)
        assertEquals("monocraft", Appearance(font = "monocraft").effectiveFont)
    }

    @Test fun sceneAndTypefacePreferencesSurviveRestartAndOlderSettings() {
        assertTrue(Appearance.decode(null).showLandmarks)
        val previous = Appearance.decode("""{"show_hall":false,"font":"serif"}""")
        assertTrue(previous.showLandmarks)
        assertFalse(previous.showHall)
        assertEquals(NatureLandscape.Default, previous.nature)
        assertEquals("serif", previous.font)
        for (scene in NatureLandscape.entries) {
            val updated = previous.copy(showLandmarks=false, nature=scene, font="monocraft")
            assertEquals(updated, Appearance.decode(updated.encode()))
        }
    }

    @Test fun everyActualPanoramaDocksButTheDefaultNeverDoes() {
        val docked = atlasLandmarks.keys.filter(::dockPower).toSet()
        assertEquals(54, docked.size)
        assertEquals(atlasLandmarks.keys, docked)
        for (c in listOf(null, "jp", "ca", "unknown", "")) assertFalse(dockPower(c))
        assertTrue(dockPower("lv"))
        assertTrue(dockPower("kz"))
        for (c in listOf("us", "hk", "sg")) assertTrue(dockPower(c))
        assertTrue(dockPower(firstAtlasLandmark("🇺🇸 🇳🇱")?.region))
        assertFalse(dockPower(firstAtlasLandmark("🇯🇵 Резерв")?.region))
    }

    @Test fun onlyTransientAndErrorMessagesRemainOnScenicCards() {
        assertFalse(powerPhase(null).needsBannerMessage)
        assertFalse(powerPhase("disconnected").needsBannerMessage)
        assertFalse(powerPhase("connected").needsBannerMessage)
        for (s in listOf("connecting", "disconnecting", "error")) assertTrue(powerPhase(s).needsBannerMessage)
        assertEquals("Отменить подключение VPN", powerPhase("connecting").actionLabel)
        assertEquals("Отключить VPN", powerPhase("connected").actionLabel)
        assertEquals("Повторить подключение VPN", powerPhase("error").actionLabel)
        assertFalse(powerPhase("error").working)
    }
}

