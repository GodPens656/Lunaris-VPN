package dev.sever.client

import dev.sever.client.resources.Res
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFails

class LandmarkResourcesTest {
    @Test fun onlyTwelveCountriesAreInTheShippingResourceBundle() = runBlocking {
        val manifest = Json.parseToJsonElement(Res.readBytes("files/atlas-packs-v1.json").decodeToString()).jsonObject
        assertEquals(1, manifest.getValue("schema").jsonPrimitive.int)
        assertEquals(testBundledAtlasCodes, manifest.getValue("builtins").jsonArray.map { it.jsonPrimitive.content }.toSet())
        val packs = manifest.getValue("packs").jsonObject
        fun entries(key: String) = packs.getValue(key).jsonObject.getValue("files").jsonObject.keys
        assertEquals(atlasLandmarks.keys, entries("pixel"))
        assertEquals(atlasLandmarks.keys - testBundledAtlasCodes, entries("realistic"))
        for (code in atlasLandmarks.keys) {
            assertFails("Pixel image leaked into the application: $code") { Res.readBytes("files/landmarks/$code.webp") }
            if (code !in testBundledAtlasCodes) {
                assertFails("Remote photo leaked into the application: $code") { Res.readBytes("files/realistic/$code.webp") }
                continue
            }
            val image = Res.readBytes("files/realistic/$code.webp").decodeToImageBitmap()
            assertTrue(image.width >= 1600 && image.height >= 900, code)
        }
    }

    @Test fun all108ReferenceBitmapsStillDecode() = runBlocking {
        for (code in atlasLandmarks.keys) {
            val art = referenceAtlasBytes(code, true).decodeToImageBitmap()
            assertEquals(640, art.width, code)
            assertEquals(360, art.height, code)
            val photo = referenceAtlasBytes(code, false).decodeToImageBitmap()
            assertTrue(photo.width >= 1600 && photo.height >= 900, code)
            assertTrue(kotlin.math.abs(photo.width * 9 - photo.height * 16) <= 16, code)
        }
    }
}

