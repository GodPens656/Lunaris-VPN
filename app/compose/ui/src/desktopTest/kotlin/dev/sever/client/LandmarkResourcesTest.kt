package dev.sever.client

import dev.sever.client.resources.Res
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exercise the same offline bundle, path and decoder used by the home-screen composable. */
class LandmarkResourcesTest {
    @Test fun everyPackagedPanoramaDecodes() = runBlocking {
        for ((code, _) in atlasLandmarks) {
            val image = Res.readBytes(landmarkPath(code, pixelMode = true)).decodeToImageBitmap()
            assertEquals(640, image.width, code)
            assertEquals(360, image.height, code)
            val photo = Res.readBytes(landmarkPath(code, Appearance().pixelMode)).decodeToImageBitmap()
            assertTrue(photo.width >= 1600 && photo.height >= 900, code)
            assertTrue(kotlin.math.abs(photo.width * 9 - photo.height * 16) <= 16, code)
        }
    }
}
