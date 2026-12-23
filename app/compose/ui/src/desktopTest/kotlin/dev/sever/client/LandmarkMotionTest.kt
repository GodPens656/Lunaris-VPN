package dev.sever.client

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.*
import dev.sever.client.resources.Res
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import kotlin.test.*

class LandmarkMotionTest {
    private suspend fun original(code: String, marks: SceneMarks) = loadLandmark(atlasLandmarks.getValue(code),
        Res.readBytes("files/landmarks/${code}.png").decodeToImageBitmap(), marks)

    private fun canvas(w: Int, h: Int, paint: DrawScope.() -> Unit): IntArray {
        val output = ImageBitmap(w, h)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(output), Size(w.toFloat(), h.toFloat()), paint)
        return IntArray(w * h).also { output.readPixels(it) }
    }
    private fun render(a: LoadedLandmark, w: Int, h: Int, t: Float, motion: Boolean) = canvas(w,h) {
        drawLandmarkFrame(a, fullLandmarkFrame(w,h,a.image.width,a.image.height)!!, t, motion)
    }
    private fun raw(a: LoadedLandmark) = IntArray(LANDMARK_W*LANDMARK_H).also { a.image.readPixels(it) }
    private fun mask(marks: SceneMarks) = BooleanArray(LANDMARK_W*LANDMARK_H).also { union ->
        for (area in marks.water) waterPixels(area).forEachIndexed { i,on -> if (on) union[i]=true }
    }

    @Test fun all54NativeBitmapsHaveNoOverlaidFlagMastOrColorWash() = runBlocking {
        val all = LandmarkMotionMetadata.all()
        assertEquals(atlasLandmarks.keys, all.keys)
        assertEquals(54, all.size)
        for (code in listOf("us", "hk", "sg", "gb", "nl", "fi", "se", "sk"))
            assertTrue(all.getValue(code).water.isNotEmpty(), "New shoreline absent: $code")
        for (code in listOf("be", "al", "am", "ge", "kz"))
            assertTrue(all.getValue(code).water.isEmpty(), "Dry scene has a water mask: $code")
        assertEquals(setOf("hr", "is", "no"), all.filterValues { scene ->
            scene.water.any { area -> area.kind == WaterKind.Fall }
        }.keys, "Only the three remaining waterfall vistas should animate falling water")
        assertTrue(all.getValue("lv").water.isEmpty())
        assertTrue(Appearance.decode("""{"show_hall":true,"animate_transitions":false}""").animateLandmarks)
        assertFalse(Appearance.decode(Appearance(animateLandmarks = false).encode()).animateLandmarks)
        for ((code, marks) in all) {
            val art = original(code, marks)
            val bare = raw(art)
            assertContentEquals(bare, render(art,640,360,0f,false), "Static image changed: $code")
            assertContentEquals(bare, render(art,640,360,2.4f,false), "Disabled animation changed source: $code")
        }
    }

    @Test fun onlyAuthoredWaterMovesAndDryScenesStayPixelIdentical() = runBlocking {
        for ((code, marks) in LandmarkMotionMetadata.all()) {
            val art = original(code, marks)
            val bare = raw(art)
            val wet = mask(marks)
            val a = render(art,640,360,0.1f,true)
            var moving = false
            for (time in listOf(0.83f,1.66f,2.7f)) {
                val b = render(art,640,360,time,true)
                for (i in b.indices) {
                    if (!wet[i] && (a[i] != bare[i] || b[i] != bare[i]))
                        fail("Unexpected dry/overlay pixel $code: ${i%640},${i/640}")
                    if (a[i]!=b[i]) moving=true
                }
            }
            assertEquals(marks.water.isNotEmpty(),moving,"Water movement: $code")
        }
    }

    @Test fun fullSourceIncludingLatviaIsVisibleAtPhoneAndDesktopAspects() = runBlocking {
        val all = LandmarkMotionMetadata.all()
        for ((code, marks) in all) {
            val art = original(code,marks)
            for ((w,h) in listOf(381 to 205,824 to 244)) {
                val expected = canvas(w,h) { drawImage(art.image,IntOffset.Zero,IntSize(640,360),
                    IntOffset.Zero,IntSize(w,h),filterQuality=FilterQuality.None) }
                assertContentEquals(expected,render(art,w,h,0f,false),"Not a full edge-to-edge image $code at ${w}×${h}")
            }
        }
        // Check the draw operator directly with a source whose four corners cannot be mistaken for one another.
        val w=381; val h=205; val image=ImageBitmap(640,360)
        val paint=Paint(); val canvas=Canvas(image)
        val corners=listOf(Color.Red,Color.Green,Color.Blue,Color.Yellow)
        listOf(0 to 0,632 to 0,0 to 352,632 to 352).forEachIndexed { i,(x,y) ->
            paint.color=corners[i];canvas.drawRect(x.toFloat(),y.toFloat(),x+8f,y+8f,paint)
        }
        val example=loadLandmark(atlasLandmarks.getValue("lv"),image,all.getValue("lv"))
        val pix=render(example,w,h,2f,true)
        assertEquals(corners.map { it.toArgb() },listOf(pix[0],pix[w-1],pix[(h-1)*w],pix.last()))
    }

    @Test fun waterRemainsRegisteredAfterDifferentHorizontalAndVerticalScaling() = runBlocking {
        val all=LandmarkMotionMetadata.all()
        for (code in listOf("dk","is","fi","lv")) for (pixelMode in listOf(false, true)) {
            val m=all.getValue(code)
            val image=Res.readBytes(landmarkPath(code, pixelMode)).decodeToImageBitmap()
            val art=loadLandmark(atlasLandmarks.getValue(code),image,m)
            val wet=mask(m)
            for ((w,h) in listOf(381 to 205,824 to 244)) {
                val still=render(art,w,h,0f,false);val active=render(art,w,h,1.23f,true)
                var changed=0
                for (y in 0 until h) for(x in 0 until w) {
                    val idx=y*w+x;if(still[idx]==active[idx])continue
                    val sx=((x+.5)*640/w).toInt().coerceIn(0,639)
                    val sy=((y+.5)*360/h).toInt().coerceIn(0,359)
                    // Pixel-centre rasterization may choose either side of one boundary source pixel.
                    if ((maxOf(0,sy-1)..minOf(359,sy+1)).none { yy ->
                        (maxOf(0,sx-1)..minOf(639,sx+1)).any{ xx -> wet[yy*640+xx] }
                    }) fail("Displaced dry land $code at $x,$y")
                    changed++
                }
                assertEquals(m.water.isNotEmpty(), changed>0)
            }
        }
    }

    @Test fun everyPossibleWaterSampleAndDestinationStaysInItsOwnMask() = runBlocking {
        for ((code, s) in LandmarkMotionMetadata.all()) for (area in s.water) {
            val mask = waterPixels(area); val patches = compileWater(area)
            assertTrue(patches.isNotEmpty(),"Empty water mask: $code")
            for(p in patches) {
                val shifts=if(p.fall) -p.pad..0 else -p.pad..p.pad
                for(shift in shifts) for(y in p.y until p.y+p.h) for(x in p.x until p.x+p.w) {
                    val sx=if(p.fall)x else x+shift;val sy=if(p.fall)y+shift else y
                    if(sx !in 0..639 || sy !in 0..359 || !mask[sy*640+sx] || !mask[y*640+x])
                        fail("Water escaped its mask in $code")
                }
            }
        }
    }
}
