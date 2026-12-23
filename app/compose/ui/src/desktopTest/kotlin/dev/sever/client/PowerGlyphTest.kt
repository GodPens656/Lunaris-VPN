package dev.sever.client

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.*
import kotlin.test.*

class PowerGlyphTest {
    private fun raster(px: Int, phase: PowerPhase): IntArray {
        val image = ImageBitmap(px, px)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(px.toFloat(), px.toFloat())) {
            drawRect(Color.Black)
            drawPowerSymbol(phase, Color.White)
        }
        return IntArray(px * px).also { image.readPixels(it) }
    }

    @Test fun onlyAnErrorChangesThePowerSymbol() {
        for (px in listOf(42, 62, 72, 110, 144)) {
            val idle = raster(px, PowerPhase.Idle)
            for (phase in listOf(PowerPhase.Joining, PowerPhase.Online, PowerPhase.Leaving)) {
                assertContentEquals(idle, raster(px, phase), "$phase at $px px")
            }
            assertFalse(idle.contentEquals(raster(px, PowerPhase.Failed)))
        }
    }
}
