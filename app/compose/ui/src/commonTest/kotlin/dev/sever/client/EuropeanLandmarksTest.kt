package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AtlasLandmarksTest {
    @Test fun resolvesEveryListedCountry() {
        val expected = "ad al am at az ba be bg by ch cy cz de dk ee es fi fr gb ge gr hk hr hu ie " +
            "is it kz li lt lu lv mc md me mk mt nl no pl pt ro rs ru se sg si sk sm tr ua us va xk"
        assertEquals(expected.split(' ').toSet(), atlasLandmarks.keys)
        for (code in expected.split(' ')) {
            val flag = buildString {
                code.forEach { append('\uD83C'); append((0xDDE6 + it.code - 'a'.code).toChar()) }
            }
            assertEquals(code, firstAtlasLandmark("Lunaris · $flag #2")?.region)
        }
    }

    @Test fun firstMatchingCompleteFlagWins() {
        assertEquals("us", firstAtlasLandmark("🇺🇸🇪🇸🇫🇷")?.region)
        assertEquals("es", firstAtlasLandmark("🇦🇸🇪🇸")?.region) // no phantom 🇸🇪 from adjacent pairs
        assertEquals("hk", firstAtlasLandmark("🌏 🇭🇰🇸🇬 🇺🇸")?.region)
        assertEquals("sg", firstAtlasLandmark("🇯🇵🇸🇬")?.region)
        assertEquals("se", firstAtlasLandmark("🌐 маршрут 🇸🇪 • 🇫🇮")?.region)
        assertEquals("kz", firstAtlasLandmark("🇪🇺 🇰🇿 Astana")?.region)
        assertEquals("xk", firstAtlasLandmark("🚀 сервер 🇽🇰")?.region)
        assertEquals("gb", firstAtlasLandmark("🇬🇧")?.region)
    }

    @Test fun noMatchUsesOriginalHall() {
        listOf(null, "", "Paris FR", "SE-Stockholm", "🇪🇺", "🇨🇦 🇯🇵", "🏳️‍🌈", "🇸", "🇸 🇪").forEach {
            assertNull(firstAtlasLandmark(it))
        }
    }
}
