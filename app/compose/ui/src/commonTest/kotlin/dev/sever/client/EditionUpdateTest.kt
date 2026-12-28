package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class EditionUpdateTest {
    @Test fun standardKeepsUnchangedRequestAndSupportsItsOlderBackend() {
        assertEquals(json(), appUpdateArgs(false))
        assertEquals(arg("version", "1.2.1"), appUpdateArgs(false, "1.2.1"))
        val legacy = arg("asset_name", "LunarisClient-1.2.1-arm64.apk")
        assertEquals(legacy, updateForBuild(legacy, false))
    }

    @Test fun liteRejectsLegacyAndStandardMetadataAndTagsBothRequests() {
        assertEquals(arg("edition", "lite"), appUpdateArgs(true))
        assertEquals("lite", appUpdateArgs(true, "1.2.1").text("edition"))
        assertEquals("1.2.1", appUpdateArgs(true, "1.2.1").text("version"))
        assertNull(updateForBuild(null, true))
        assertNull(updateForBuild(arg("asset_name", "LunarisClient-1.2.1-arm64.apk"), true))
        assertNull(updateForBuild(arg("edition", "standard"), true))
        val lite = buildJsonObject {
            put("edition", "lite")
            put("asset_name", "LunarisClient-1.2.1-lite-arm64.apk")
        }
        assertEquals(lite, updateForBuild(lite, true))
    }
}
