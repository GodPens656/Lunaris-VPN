package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.flow.MutableStateFlow

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.*

/** Drives the unmodified app entry point with an in-memory client. No real network, JNI or accounts. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class PowerSceneTest {
    private class Fixture(private val region: String, private val name: String) : Client {
        @Volatile var phase = "disconnected"
        @Volatile var toggles = 0
        fun snapshot() = buildJsonObject {
            put("version","1.2.0"); put("status",phase); put("selected",region)
            putJsonObject("settings") { put("mode","proxy"); put("auto_server",false) }
            putJsonArray("profiles") { add(buildJsonObject { put("name",name); put("key",region); put("protocol","vless") }) }
        }
        override suspend fun start() = snapshot()
        override suspend fun request(method: String, args: JsonObject): JsonElement = when(method) {
            "toggle" -> { toggles++; phase = if (phase == "connected" || phase == "connecting") "disconnecting" else "connecting"; snapshot() }
            "snapshot" -> snapshot()
            else -> JsonNull
        }
    }

    private class Home(
        val width: Int, val height: Int, val region: String, val label: String, val desktop: Boolean,
        val showHall: Boolean = true, val animate: Boolean = true, val sysMotion: Float = 1f,
        val font: String = "100", val light: Boolean = false, val lite: Boolean = false,
        val landmarks: Boolean = true, val nature: NatureLandscape = NatureLandscape.Default,
        val typeface: String = "system",
        val pixelMode: Boolean = false,
        val atlas: AtlasSource = TestAtlasSource,
    ) : AutoCloseable {
        val client = Fixture(region, label)
        var saved: Appearance? = null
        val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(width,height)
        private val platformContext = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo {
                override val containerSize = IntSize(width, height)
            }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        }
        val scene = CanvasLayersComposeScene(size=IntSize(width,height),platformContext=platformContext,
            coroutineContext=Dispatchers.Unconfined + object: MotionDurationScale { override val scaleFactor = sysMotion })
        private var stamp = 1_000_000_000L
        init {
            val platform = object : AppPlatform {
                override val desktop = this@Home.desktop
                override fun readAppearance() = Appearance(theme="material", scheme=if(light) "light" else "dark",
                    animateTransitions=animate, showHall=showHall, showFlag=false, animateLandmarks=false,
                    showLandmarks=landmarks, nature=nature, font=typeface, liteMode=lite,fontScale=font,
                    pixelMode=pixelMode).encode()
                override fun saveAppearance(value: String) { saved = Appearance.decode(value) }
                override fun copySubscriptionLink(link: String) {}
                override fun dateTime(epochSeconds: Double) = ""
            }
            scene.setContent { CompositionLocalProvider(LocalAtlasSource provides atlas) { LunarisApp(client,platform,{1_800_000_000_000L},animateWallpaper=false,systemDark=!light) } }
        }
        fun render(ms: Int=16) {
            stamp += ms * 1_000_000L
            scene.render(surface.canvas.asComposeCanvas(),stamp)
        }
        fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled=false) }
        fun banner(): Rect? = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag)=="connection-banner" }?.boundsInRoot
        fun hasArt() = nodes().any { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Пейзаж:") } == true }
        private val expected: BufferedImage? by lazy {
            if (region !in atlasLandmarks) null else runBlocking {
                referenceAtlasBytes(region, pixelMode).decodeReferencePanorama()
            }
        }
        // A decoded texture can appear in the semantics tree one frame before the
        // crossfade draws it. Never export an empty backdrop as a panorama preview.
        fun hasVisibleArt(): Boolean = banner()?.let(::matchesArt) == true
        fun matchesArt(b: Rect): Boolean {
            val ref=expected ?: return false
            if (!hasArt()) return false
            val scaled = if (pixelMode) null else ref.scaledPhoto(b.width.roundToInt(), b.height.roundToInt())
            val shot=screen(); var n=0; var same=0
            for (dy in 13 until b.height.toInt()-12 step 10) for(dx in 12 until b.width.toInt()-12 step 13) {
                val a=scaled?.getRGB(dx,dy) ?: ref.getRGB(((dx+.5)*ref.width/b.width).toInt(),((dy+.5)*ref.height/b.height).toInt())
                val z=shot.getRGB(b.left.roundToInt()+dx,b.top.roundToInt()+dy)
                n++
                if ((0..2).all { k -> abs(((a ushr (8*k)) and 255)-((z ushr (8*k)) and 255))<=4 }) same++
            }
            return n>0 && same*100>=36*n
        }
        fun power(): List<SemanticsNode> = nodes().filter { it.config.getOrNull(SemanticsProperties.StateDescription)==(statusLabels[client.phase] ?: "Отключено") && it.config.getOrNull(SemanticsProperties.Role)==Role.Button }
        fun title(caption: String): Boolean = nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text==caption } == true && banner()?.contains(n.boundsInRoot.center) == true }
        fun waitFor(condition: () -> Boolean) {
            val end = System.nanoTime()+8_000_000_000L
            do { render(); if(condition()) return; Thread.sleep(12) } while (System.nanoTime()<end)
            error("Home did not settle: "+listOf(width,height,region,client.phase,power().map { it.boundsInRoot },banner()))
        }
        fun screen(): BufferedImage = surface.makeImageSnapshot().use { img ->
            requireNotNull(img.encodeToData(EncodedImageFormat.PNG)).use { ImageIO.read(it.bytes.inputStream()) }
        }
        fun currentButton(): SemanticsNode = power().single { banner()!!.contains(it.boundsInRoot.center) }
        fun click(node: SemanticsNode) {
            scene.sendPointerEvent(PointerEventType.Press,node.boundsInRoot.center); render()
            scene.sendPointerEvent(PointerEventType.Release,node.boundsInRoot.center); render()
        }
        fun sample(rect: Rect): IntArray {
            val x=rect.left.roundToInt(); val y=rect.top.roundToInt()
            val w=rect.width.roundToInt(); val h=rect.height.roundToInt()
            return screen().getRGB(x,y,w,h,null,0,w)
        }
        fun save(name: String) {
            val root = System.getenv("LUNARIS_POWER_PREVIEW_DIR")?.let(::File) ?: return
            root.mkdirs(); check(ImageIO.write(screen(),"png",File(root,name+".png")))
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun activePanoramaControlsRealPlacementAndTextOnPhoneAndDesktop() {
        for ((w,h,desktop) in listOf(Triple(320,680,false), Triple(412,860,false), Triple(1120,780,true))) {
            for ((code,name) in listOf("lv" to "🇱🇻 Рига","us" to "🇺🇸 Нью-Йорк","hk" to "🇭🇰 Гонконг",
                    "sg" to "🇸🇬 Сингапур","jp" to "🇯🇵 Резерв")) {
                Home(w,h,code,name,desktop,animate=false,font=if(w==320) "120" else "100", light=w==320).use { home ->
                    home.waitFor { home.banner()!=null && home.power().size==2 && (code=="jp" || home.hasVisibleArt()) }
                    val banner=home.banner()!!; val power=home.currentButton().boundsInRoot
                    val dock=code!="jp"
                    if(dock) {
                        assertTrue(abs(banner.height - banner.width * 9f / 16f) <= 1f, "$code: $banner")
                        val pad=if(desktop)20f else 14f
                        assertTrue(abs(banner.right-power.right-pad)<1.1f,"right inset: "+power+" in "+banner)
                        val controls = home.nodes().single {
                            it.config.getOrNull(SemanticsProperties.TestTag) == "panorama-controls"
                        }.boundsInRoot
                        assertTrue(abs(controls.bottom-power.bottom-pad)<1.1f,"bottom inset")
                        assertEquals(desktop,home.title("Время сессии"))
                        assertEquals(desktop,home.title("Получено"))
                        assertEquals(desktop,home.title("Отправлено"))
                    } else {
                        assertTrue(banner.bottom-power.bottom>=24f)
                        if(!desktop) assertTrue(abs(banner.center.x-power.center.x)<1.1f)
                    }
                    assertEquals(!dock,home.title("Отключено"))
                    assertTrue(home.power().all { it.boundsInRoot.width>=48 && it.boundsInRoot.height>=48 })
                    if(dock) home.save(code+"-"+w+"-idle")
                    if (w!=320 && code in listOf("us","hk","sg","jp")) {
                        home.client.phase="connected"
                        home.waitFor { home.power().size==2 }
                        home.render(32); home.render(32)
                        assertEquals(!dock,home.title("Подключено"))
                        if(dock) home.save(code+"-"+w+"-online")
                    }
                }
            }
        }
        Home(412,860,"lv","🇱🇻 Рига",false,showHall=false,animate=false).use { home ->
            home.waitFor { home.power().size==2 && home.banner()!=null }
            assertFalse(home.hasArt()); assertTrue(home.title("Отключено"))
        }
        Home(412,860,"lv","🇱🇻 Рига",false,lite=true,animate=false).use { home ->
            home.waitFor { home.power().size==1 }
            assertFalse(home.hasArt()); assertNull(home.banner())
            assertTrue(abs(home.power().single().boundsInRoot.center.x-206f)<1f)
        }
    }

    @Test fun pixelModeKeepsTheOriginalPanorama() {
        Home(412,860,"hk","🇭🇰 Гонконг",false,animate=false,pixelMode=true).use { home ->
            home.waitFor { home.hasVisibleArt() }
            home.save("hk-pixel")
        }
    }

    @Test fun narrowWindowKeepsThePanoramaAt16By9WithStackedControls() {
        for (pixel in listOf(false, true)) {
            Home(440,900,"nl","🇳🇱 Амстердам",true,animate=false,font="120",pixelMode=pixel).use { home ->
                home.waitFor { home.hasVisibleArt() && home.power().size == 2 }
                val frame = requireNotNull(home.banner())
                assertTrue(abs(frame.height - frame.width * 9f / 16f) <= 1f, "$frame")
                assertTrue(frame.contains(home.currentButton().boundsInRoot.center))
                for (title in listOf("Задержка", "Проверка сайтов", "Получено")) {
                    val node = home.nodes().first { n ->
                        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true
                    }
                    assertTrue(node.boundsInRoot.top >= frame.bottom, title)
                }
                home.save(if (pixel) "nl-narrow-pixel" else "nl-narrow")
            }
        }
    }

    @Test fun customizationSwitchSavesAndRestoresTheTypeface() {
        Home(1120,900,"hk","🇭🇰 Гонконг",true,animate=false,typeface="serif").use { home ->
            fun settings() = home.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Кастомизация") == true
            }
            fun toggle() = home.nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Пиксельный режим" } == true
            }
            home.waitFor { settings() != null && home.hasVisibleArt() }
            home.click(requireNotNull(settings()))
            home.waitFor { toggle() != null }
            home.click(requireNotNull(toggle()))
            home.waitFor { home.saved?.pixelMode == true }
            assertEquals("monocraft", home.saved?.effectiveFont)
            home.render(250)
            home.save("pixel-settings")
            home.click(requireNotNull(toggle()))
            home.waitFor { home.saved?.pixelMode == false }
            assertEquals("serif", home.saved?.effectiveFont)
            assertEquals(0, home.client.toggles)
        }
    }

    @Test fun hallAndNatureChoicesOverrideTheServerPanorama() {
        Home(1120,780,"lv","🇱🇻 Рига",true,animate=false,landmarks=false,
            nature=NatureLandscape.Aurora,typeface="monocraft").use { home ->
            home.waitFor { home.power().size == 2 && home.title("Отключено") }
            home.render(100)
            assertFalse(home.hasArt())
            home.save("hall-monocraft")
        }
        for (nature in NatureLandscape.entries.filter { it != NatureLandscape.Default }) {
            val desktop = nature == NatureLandscape.Aurora || nature == NatureLandscape.Falls
            Home(if (desktop) 1120 else 412,800,"lv","🇱🇻 Рига",desktop,animate=false,
                showHall=false,nature=nature,typeface="monocraft").use { home ->
                home.waitFor { home.power().size == 2 && home.hasArt() }
                assertTrue(home.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Пейзаж: ${nature.title}") == true
                })
                home.render(100)
                home.save("nature-${nature.id}")
            }
        }
    }

    @Test fun narrowDesktopKeepsControlsAndStatsOnThePanoramaWhileCheckingSites() {
        for (width in listOf(600, 768)) Home(width,900,"lv","🇱🇻 Рига",true,animate=false,light=true).use { home ->
            home.waitFor { home.hasVisibleArt() && home.title("Проверка сайтов") }
            val before = home.banner()
            val frame = requireNotNull(before)
            assertTrue(abs(frame.height - frame.width * 9f / 16f) <= 1f, "$frame")
            assertTrue(home.title("Задержка"))
            assertTrue(home.title("Получено"))
            assertTrue(home.title("Отправлено"))
            val check = home.nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Проверка сайтов" } == true
            }
            home.click(check)
            home.waitFor { home.title("Скрыть проверку") }
            assertEquals(before, home.banner())
            assertFalse(home.title("Проверить ещё раз"))
            home.save("lv-$width-sites")
        }
    }

    @Test fun realClicksMotionAndBackendAcknowledgements() {
        for ((appMotion,system) in listOf(true to 1f,false to 1f,true to 0f)) {
            val moving=appMotion && system>0f
            Home(412,860,"hk","🇭🇰 Гонконг",false,animate=appMotion,sysMotion=system).use { home ->
                home.waitFor { home.power().size==2 && home.hasVisibleArt() }
                val button=home.currentButton().boundsInRoot
                home.click(home.currentButton())
                home.waitFor { home.power().size==2 && home.client.phase=="connecting" && home.title("Подключается…") }
                assertEquals(1,home.client.toggles)
                val quick = home.power().single { !home.banner()!!.contains(it.boundsInRoot.center) }.boundsInRoot
                fun assertPowerSymbols() {
                    val image = home.screen()
                    for ((rect, diameter) in listOf(button to 62f, quick to 42f)) {
                        fun green(y: Float) = (image.getRGB(rect.center.x.toInt(),
                            (rect.center.y + diameter*y).toInt()) ushr 8) and 255
                        assertTrue(green(-.1f) > 160, "power stem")
                        assertTrue(green(.04f) < 140, "hollow centre")
                        assertTrue(green(.19f) > 160, "bottom arc")
                    }
                }
                home.render(250)
                val a=home.sample(button); val qa=home.sample(quick)
                home.render(210)
                assertEquals(moving,!a.contentEquals(home.sample(button)),"main sweep")
                assertEquals(moving,!qa.contentEquals(home.sample(quick)),"quick sweep")
                assertPowerSymbols()
                if(moving) home.save("hk-phone-joining")
                home.client.phase="connected"
                home.waitFor { home.power().size==2 }
                home.render(16)
                // Only the colour of the power glyph transitions after confirmation.
                fun glyph(rect: Rect, radius: Float): IntArray = home.sample(Rect(
                    rect.center.x-radius,rect.center.y-radius,rect.center.x+radius,rect.center.y+radius))
                val beforeTint=glyph(button,12f); val quickBefore=glyph(quick,8f)
                repeat(6) { home.render(100) }
                assertEquals(moving,!beforeTint.contentEquals(glyph(button,12f)),"main power tint")
                assertEquals(moving,!quickBefore.contentEquals(glyph(quick,8f)),"quick power tint")
                assertPowerSymbols()
                assertFalse(home.title("Подключено"))
                assertEquals("Отключить VPN",home.currentButton().config.getOrNull(SemanticsProperties.ContentDescription)?.single())
                val confirmed = home.sample(button); home.render(600)
                assertContentEquals(confirmed,home.sample(button),"a settled online control must not loop")
                if(moving) home.save("hk-phone-online")
                val quickNode=home.power().single { !home.banner()!!.contains(it.boundsInRoot.center) }
                home.click(quickNode)
                home.waitFor { home.client.phase=="disconnecting" && home.power().size==2 && home.title("Отключается…") }
                home.render(32)
                assertPowerSymbols()
                assertEquals(2,home.client.toggles)
                assertTrue(home.currentButton().config.contains(SemanticsProperties.Disabled))
                home.click(home.currentButton()); assertEquals(2,home.client.toggles)
                home.client.phase="error"
                home.waitFor { home.power().size==2 && home.title("Ошибка подключения") }
                assertEquals("Повторить подключение VPN",home.currentButton().config.getOrNull(SemanticsProperties.ContentDescription)?.single())
                if(moving) home.save("hk-phone-error")
            }
        }
    }

    @Test fun galleryShowsTheFullPanoramaAt16By9WithoutAConnectionButton() {
        for (desktop in listOf(false, true)) for (pixel in listOf(false, true)) {
            checkGallery(desktop, pixel)
        }
    }

    private fun checkGallery(desktop: Boolean, pixel: Boolean) {
        val width = if (desktop) 832 else 412
        Home(width,860,"nl","🇳🇱 Амстердам",desktop,animate=false,pixelMode=pixel).use { home ->
            home.scene.setContent {
                WithTestAtlas { Column { AtlasPreviewSection(Appearance(animateLandmarks=false, pixelMode=pixel),desktop) } }
            }
            fun label(s: String) = home.nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text==s }==true
            }
            val open="Предпросмотр 54 панорам"
            home.waitFor { label(open)!=null }
            home.click(requireNotNull(label(open)))
            home.waitFor { label("Каналы Амстердама и Вестеркерк")!=null && home.hasArt() }
            val art = home.nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Пейзаж:") } == true
            }.boundsInRoot
            assertTrue(abs(art.width - width) <= 1f && abs(art.height - width * 9f / 16f) <= 1f, "$art")
            home.waitFor { home.matchesArt(art) }
            home.render(250)
            home.save("gallery-${if (desktop) "desktop" else "phone"}-${if (pixel) "pixel" else "photo"}")
            assertNull(home.banner()); assertTrue(home.power().isEmpty())
            assertEquals(0,home.client.toggles)
            home.click(requireNotNull(label("Скрыть предпросмотр")))
            home.waitFor { label(open)!=null && !home.hasArt() }
        }
    }

    @Test fun panoramaTransferIsVisibleWithoutBlockingVpnOnPhoneAndDesktop() {
        for ((w,h,desktop) in listOf(Triple(320,800,false), Triple(1120,830,true))) {
            val realPackBytes=runBlocking { parseAtlasManifest(dev.sever.client.resources.Res.readBytes("files/atlas-packs-v1.json")).getValue(false).bytes }
            val state = MutableStateFlow(AtlasTransfer(AtlasPhase.Downloading, realPackBytes/5+1, realPackBytes))
            var cancels = 0; var retries = 0
            val fake = object : AtlasSource by TestAtlasSource {
                override fun progress(pixel: Boolean) = if (pixel) TestAtlasSource.progress(true) else state
                override fun cancel(pixel: Boolean) { cancels++; state.value = state.value.copy(phase = AtlasPhase.Cancelled) }
                override fun ensure(pixel: Boolean, manual: Boolean) {
                    if (manual) { retries++; state.value = state.value.copy(phase = AtlasPhase.Downloading) }
                }
            }
            Home(w,h,"fr","🇫🇷 Париж",desktop,animate=false,atlas=fake).use { home ->
                fun node(tag:String) = home.nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag)==tag }
                fun text(label:String) = home.nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { label in it.text }==true }
                home.waitFor { home.power().size==2 && text("Скачиваем панорамы") && text("20%") && node("atlas-action")!=null }
                val panel = requireNotNull(node("atlas-transfer")).boundsInRoot
                val action = requireNotNull(node("atlas-action")).boundsInRoot
                assertTrue(action.width>=48 && action.height>=48)
                assertTrue(panel.contains(action.center) && !home.currentButton().boundsInRoot.overlaps(panel))
                assertTrue(home.title("Отключено")); assertFalse(home.hasArt())
                System.getenv("LUNARIS_ATLAS_PREVIEW_DIR")?.let { dir ->
                    val folder=File(dir).apply { mkdirs() }
                    check(ImageIO.write(home.screen(),"png",File(folder,"panorama-download-" + w + ".png")))
                }
                home.click(home.currentButton()); home.waitFor { home.client.toggles==1 }
                home.click(requireNotNull(node("atlas-action"))); home.waitFor { text("Скачивание отменено") }
                assertEquals(1,cancels)
                home.click(requireNotNull(node("atlas-action"))); home.waitFor { retries==1 && text("Скачиваем панорамы") }
                state.value=state.value.copy(phase=AtlasPhase.Failed, problem=AtlasProblem.Network)
                home.waitFor { text("Не удалось скачать панорамы") && text("Повторить") }
                home.click(requireNotNull(node("atlas-action"))); home.waitFor { retries==2 }
                state.value=state.value.copy(phase=AtlasPhase.Verifying)
                home.waitFor { text("Проверяем скачанные файлы") }
                state.value=state.value.copy(phase=AtlasPhase.Ready)
                home.waitFor { home.hasVisibleArt() && node("atlas-transfer")==null }
            }
        }
    }

    @Test fun galleryOpensDownloadedPackOrOffersRetryWithoutSelectingAServer() {
        val state = MutableStateFlow(AtlasTransfer(AtlasPhase.Failed, total=100_000, problem=AtlasProblem.Network))
        var retries=0
        val fake=object : AtlasSource by TestAtlasSource {
            override fun progress(pixel:Boolean) = if(pixel) state else TestAtlasSource.progress(false)
            override fun ensure(pixel:Boolean, manual:Boolean) { if(manual) { retries++; state.value=AtlasTransfer(AtlasPhase.Ready) } }
        }
        Home(360,820,"nl","🇳🇱 Амстердам",false,animate=false).use { home ->
            home.scene.setContent { CompositionLocalProvider(LocalAtlasSource provides fake) {
                Column { AtlasPreviewSection(Appearance(animateLandmarks=false,pixelMode=true),false) }
            } }
            fun label(s:String) = home.nodes().firstOrNull { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text==s }==true }
            home.waitFor { label("Предпросмотр 54 панорам")!=null }; home.click(requireNotNull(label("Предпросмотр 54 панорам")))
            home.waitFor { label("Повторить")!=null && !home.hasArt() }
            home.click(requireNotNull(label("Повторить")))
            home.waitFor { home.hasArt() && label("Скачано · доступно без интернета")!=null }
            assertEquals(1,retries); assertEquals(0,home.client.toggles)
        }
    }

    /** Optional real Compose capture, 25 fps. The only state source is the in-memory fixture. */
    @Test fun recordHongKongLockWhenRequested() {
        val root = System.getenv("LUNARIS_LOCK_VIDEO_DIR")?.let(::File) ?: return
        root.mkdirs()
        Home(412,860,"hk","🇭🇰 Гонконг",false).use { home ->
            var i=0
            fun frames(count: Int) = repeat(count) {
                home.render(40)
                val src=home.screen()
                val bottom=(requireNotNull(home.banner()).bottom.roundToInt()+6).coerceIn(2,src.height)
                val rgb=BufferedImage(src.width,bottom-bottom%2,BufferedImage.TYPE_3BYTE_BGR)
                val g=rgb.createGraphics()
                try { g.drawImage(src,0,0,null) } finally { g.dispose() }
                check(ImageIO.write(rgb,"bmp",File(root,"%03d.bmp".format(i++))))
            }
            home.waitFor { home.power().size==2 && home.hasVisibleArt() }; frames(12)
            home.click(home.currentButton())
            home.waitFor { home.client.phase=="connecting" && home.power().size==2 }
            frames(33)
            home.client.phase="connected"; home.waitFor { home.power().size==2 }; frames(32)
            home.click(home.currentButton())
            home.waitFor { home.client.phase=="disconnecting" && home.power().size==2 }; frames(22)
            home.client.phase="disconnected"; home.waitFor { home.power().size==2 }; frames(13)
            assertEquals(2,home.client.toggles); assertEquals(112,i)
        }
    }
}

