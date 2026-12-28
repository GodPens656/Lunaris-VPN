package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals

class BuildEditionTest {
    @Test fun defaultsApplyOnlyWhenNoUsablePreferenceExists() {
        assertEquals(buildEditionIsLite, Appearance().liteMode)
        for (settings in listOf(null, "{}", "bad json", """{"lite_mode":null}""", """{"lite_mode":123}""")) {
            assertEquals(buildEditionIsLite, Appearance.decode(settings).liteMode)
        }
        val legacy = Appearance.decode("""{"font":"serif"}""")
        assertEquals("serif", legacy.font)
        assertEquals(buildEditionIsLite, legacy.liteMode)
    }

    @Test fun manualChoiceSurvivesRestartInEitherEdition() {
        for (value in listOf(true, false)) {
            val previous = Appearance.decode("""{"lite_mode":$value,"font":"serif"}""")
            assertEquals(value, previous.liteMode)
            val toggled = previous.copy(liteMode = !value)
            val restarted = Appearance.decode(toggled.encode())
            assertEquals(!value, restarted.liteMode)
            assertEquals("serif", restarted.font)
        }
    }

    @Test fun moonCardIsIndependentOfLiteAndKeepsThePreviousScene() {
        assertEquals(false, Appearance.decode("""{"lite_lake":true}""").moonCard)
        val before = Appearance(liteMode=false, liteLake=false, showHall=false, nature=NatureLandscape.Aurora)
        val saved = Appearance.decode(before.copy(moonCard=true).encode())
        assertEquals(true, saved.moonCard)
        assertEquals(before, saved.copy(moonCard=false))
    }
}
