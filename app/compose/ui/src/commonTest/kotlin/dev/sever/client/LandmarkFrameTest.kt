package dev.sever.client

import kotlin.math.abs
import kotlin.test.*

class LandmarkFrameTest {
    @Test fun everyAspectMapsAllFourSourceEdgesOntoTheCard() {
        for ((w, h) in listOf(390 to 206, 320 to 190, 824 to 244, 1150 to 180, 191 to 460, 1 to 1)) {
            val f = assertNotNull(fullLandmarkFrame(w, h, 640, 360))
            assertEquals(w, f.w); assertEquals(h, f.h)
            assertTrue(abs(f.scaleX * 640 - w) < .001f)
            assertTrue(abs(f.scaleY * 360 - h) < .001f)
        }
    }

    @Test fun veryWideCardsStretchInsteadOfCroppingOrAddingSidePanels() {
        val f = fullLandmarkFrame(1200, 200, 640, 360)!!
        assertTrue(f.scaleX > f.scaleY * 3)
        assertEquals(1200, f.w); assertEquals(200, f.h)
    }

    @Test fun emptyLayoutsDoNotDraw() {
        assertNull(fullLandmarkFrame(0, 100, 640, 360))
        assertNull(fullLandmarkFrame(100, 100, 0, 360))
        assertNull(fullLandmarkFrame(100, -1, 640, 360))
    }
}
