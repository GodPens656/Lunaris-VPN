package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LiteServerLabelTest {
    @Test fun leadingFlagOnlyAndExactProfileName() {
        assertEquals(LiteServerLabel("Швеция", "🇸🇪 Stockholm 🇫🇮"), liteServerLabel("  🇸🇪 Stockholm 🇫🇮 "))
        assertEquals("США", liteServerLabel("🇺🇸🇸🇪 Backup")?.country)
        assertEquals("Япония", liteServerLabel("🇯🇵 Tokyo")?.country)
        assertNull(liteServerLabel("Relay 🇸🇪")?.country)
        assertNull(liteServerLabel("🇿🇿 Test 🇸🇪")?.country)
        assertNull(liteServerLabel("🇸 Test 🇸🇪")?.country)
    }

    @Test fun emptyAndUnknownSelectionsDoNotInventACountry() {
        assertNull(liteServerLabel(null))
        assertNull(liteServerLabel("    "))
        assertEquals(LiteServerLabel(null, "Auto"), liteServerLabel("Auto"))
        assertNull(liteServerLabel("🇺🇳 UN")?.country)
    }
}
