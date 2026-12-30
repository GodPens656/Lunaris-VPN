package dev.sever.client

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.flow.MutableStateFlow

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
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
    private class Fixture(private val region: String, name: String, private val protocol: String) : Client {
        @Volatile var currentKey: String = region
        @Volatile var currentName: String = name
        @Volatile var phase = "disconnected"
        @Volatile var toggles = 0
        @Volatile var probeMethod = "incy"
        @Volatile var checkRunning = false
        @Volatile var checkedMs: Double? = null
        @Volatile var checkedMethod: String? = null
        @Volatile var checkFailed = false
        @Volatile var extraProfiles = emptyList<JsonObject>()
        @Volatile var measuredKeys = emptyList<String>()
        @Volatile var probes = 0
        @Volatile var cancellations = 0
        @Volatile var coreSelecting = false
        @Volatile var autoSelecting = false
        @Volatile var connectionErrorCode: String? = null
        @Volatile var autoSource: String? = null
        @Volatile var manualSelection: String? = null
        @Volatile var autoRequests = 0
        @Volatile var updates = 0
        @Volatile var ipRequests = 0
        @Volatile var minimizeToTray = false
        fun snapshot() = buildJsonObject {
            put("version","1.2.0"); put("status",phase); put("selected",currentKey)
            putJsonObject("stats") { put("duration", 2427) }
            putJsonObject("settings") { put("mode","proxy"); put("auto_server",autoSource == "all"); put("latency_method",probeMethod); put("minimize_to_tray",minimizeToTray) }
            put("core_selecting",coreSelecting); put("auto_selecting",autoSelecting)
            connectionErrorCode?.let { put("connection_error_code",it); put("error","diagnostic-only-fake-secret") }
            autoSource?.let {
                put("server_source", it)
                putJsonArray("subscriptions") {
                    add(buildJsonObject { put("id","source-a"); put("kind","http"); put("name","Test A") })
                    add(buildJsonObject { put("id","source-b"); put("kind","http"); put("name","Test B") })
                }
            }
            put("measuring",checkRunning); put("latency_method_used",checkedMethod ?: probeMethod)
            put("measure_total", measuredKeys.size)
            if (measuredKeys.size <= 1) put("single_measure_key",measuredKeys.singleOrNull() ?: region)
            putJsonObject("latency") {
                checkedMs?.let { ms -> putJsonObject(region) {
                    put("milliseconds",ms); put("label","$ms мс")
                    if (checkFailed) put("error","тайм-аут")
                } }
            }
            putJsonArray("profiles") {
                add(buildJsonObject { put("name",currentName); put("key",region); put("protocol",protocol) })
                extraProfiles.forEach { add(it) }
            }
        }
        override suspend fun start() = snapshot()
        override suspend fun request(method: String, args: JsonObject): JsonElement = when(method) {
            "toggle" -> { toggles++; phase = if (phase == "connected" || phase == "connecting") "disconnecting" else "connecting"; snapshot() }
            "measure" -> {
                measuredKeys = if (args.flag("selected")) listOf(region) else args.strings("keys").also { check(it.isNotEmpty()) }
                checkedMethod = args.text("method") ?: probeMethod
                probes++
                checkRunning = true
                snapshot()
            }
            "cancel_measure" -> { cancellations++; checkRunning = false; snapshot() }
            "select_auto_server" -> { autoRequests++; autoSource = "all"; snapshot() }
            "select" -> { manualSelection = args.text("key"); autoSource = null; snapshot() }
            "settings" -> { if (!args.flag("auto_server")) autoSource = null; snapshot() }
            "update_all" -> { updates++; snapshot() }
            "public_ip" -> buildJsonObject {
                put("ip", "203.0.113.${++ipRequests}")
                put("country", "Тестовая страна")
                put("isp", "Example")
                put("asn", 64500)
                if (ipRequests == 1) putJsonObject("reputation") {
                    put("network", "Hosting"); put("risk", 75)
                    put("vpn", true); put("proxy", false); put("attacks", 3)
                }
            }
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
        val trayAvailable: Boolean = desktop, trayEnabled: Boolean = false,
        val animateWallpaper: Boolean = false, val lake: Boolean = true, val water: Boolean = false,
        val protocol: String = "vless", val moon: Boolean = false,
        val initialAppearance: (() -> String?)? = null,
    ) : AutoCloseable {
        val client = Fixture(region, label, protocol).apply { minimizeToTray = trayEnabled }
        var minimizeCalls = 0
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
                override val canMinimizeToTray = trayAvailable
                override fun minimize() { minimizeCalls++ }
                override fun readAppearance() = if (initialAppearance != null) initialAppearance() else Appearance(theme="material", scheme=if(light) "light" else "dark",
                    animateTransitions=animate, showHall=showHall, showFlag=false, animateLandmarks=water,
                    showLandmarks=landmarks, nature=nature, font=typeface, liteMode=lite,fontScale=font,
                    pixelMode=pixelMode, liteLake=lake, moonCard=moon,
                    wallpaper=if (lake) WallpaperMode.Waves else WallpaperMode.Off).encode()
                override fun saveAppearance(value: String) { saved = Appearance.decode(value) }
                override fun copySubscriptionLink(link: String) {}
                override fun dateTime(epochSeconds: Double) = ""
            }
            scene.setContent { CompositionLocalProvider(LocalAtlasSource provides atlas) { LunarisApp(client,platform,{1_800_000_000_000L},animateWallpaper=animateWallpaper,systemDark=!light) } }
        }
        fun render(ms: Int=16) {
            stamp += ms * 1_000_000L
            scene.render(surface.canvas.asComposeCanvas(),stamp)
        }
        fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled=false) }
        fun hasMillisecondsText() = nodes().any { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any {
                Regex("""\d(?:[.,]\d+)?\s*(?:мс|ms)\b""", RegexOption.IGNORE_CASE).containsMatchIn(it.text)
            } == true
        }
        fun banner(): Rect? = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag)=="connection-banner" }?.boundsInRoot
        fun hasArt() = nodes().any { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Пейзаж:") } == true }
        private val expected: BufferedImage? by lazy {
            if (region !in atlasLandmarks) null else runBlocking {
                referenceAtlasBytes(region, pixelMode).decodeReferencePanorama()
            }
        }
        // A decoded texture can appear in the semantics tree one frame before the
        // crossfade draws it. Never export an empty backdrop as a panorama preview.
        fun hasVisibleArt(): Boolean = banner()?.let { matchesArt(it, cover = !desktop) } == true
        fun matchesArt(b: Rect, cover: Boolean = false): Boolean {
            val ref=expected ?: return false
            if (!hasArt()) return false
            val w = if (cover) maxOf(b.width.roundToInt(), (b.height * ref.width / ref.height).roundToInt()) else b.width.roundToInt()
            val offset = -((b.width - w) / 2f).roundToInt()
            val scaled = if (pixelMode) null else ref.scaledPhoto(w, b.height.roundToInt())
            val shot=screen(); var n=0; var same=0
            for (dy in 13 until b.height.toInt()-12 step 10) for(dx in 12 until b.width.toInt()-12 step 13) {
                val a=scaled?.getRGB(dx+offset,dy) ?: ref.getRGB(((dx+offset+.5)*ref.width/w).toInt(),((dy+.5)*ref.height/b.height).toInt())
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
        fun click(node: SemanticsNode) = clickAt(node.boundsInRoot.center)
        fun clickAt(point: Offset) {
            scene.sendPointerEvent(PointerEventType.Press,point); render()
            scene.sendPointerEvent(PointerEventType.Release,point); render()
        }
        fun touch(node: SemanticsNode) {
            val center = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, center, Offset.Zero, stamp / 1_000_000, PointerType.Touch)
            render()
            scene.sendPointerEvent(PointerEventType.Release, center, Offset.Zero, stamp / 1_000_000, PointerType.Touch)
            render()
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

    @Test fun newYearDecorKeepsThePowerActionOnPhoneAndDesktop() {
        for (lite in listOf(false, true)) for (desktop in listOf(false, true)) {
            val w = if (desktop) 1120 else 390
            val h = if (desktop) 768 else 810
            val appearance = Appearance(liteMode = lite, newYear = NewYearMode.Always)
            Home(w, h, "se", "🇸🇪 Stockholm", desktop, light = desktop, sysMotion = 0f,
                initialAppearance = appearance::encode).use { home ->
                home.waitFor { if (lite) home.power().size == 1 else home.power().size == 2 && home.hasVisibleArt() }
                home.render(250)
                home.save("new-year-${if (lite) "lite" else "standard"}-$w")
                home.click(if (lite) home.power().single() else home.currentButton())
                home.waitFor { home.client.toggles == 1 }
            }
        }
    }

    @Test fun newYearPickerSavesChangesWithoutReplacingTheWallpaper() {
        val settings = Appearance(liteMode = false, animateTransitions = false, wallpaper = WallpaperMode.Stars)
        Home(390,810,"se","🇸🇪 Stockholm",false,initialAppearance = settings::encode).use { home ->
            fun option(title: String) = home.nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true
            }
            home.waitFor { home.hasVisibleArt() }
            home.click(home.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Оформление") == true
            })
            home.waitFor { home.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "studio-category-motion" } }
            // The offscreen mobile tab is reachable through its semantics without a horizontal swipe.
            val motionTab = home.nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == "studio-category-motion" }
            assertTrue(motionTab.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            var current = settings.newYear
            for (mode in listOf(NewYearMode.Always, NewYearMode.Off)) {
                home.waitFor { option(current.title) != null }
                home.click(requireNotNull(option(current.title)))
                home.waitFor { option(mode.title) != null }
                repeat(12) { home.render() }
                home.save("new-year-menu-${mode.id}")
                home.click(requireNotNull(option(mode.title)) { mode.id })
                // Material keeps the old list in the scene during its exit transition.
                home.waitFor { home.saved?.newYear == mode && option(current.title) == null }
                repeat(12) { home.render() }
                assertEquals(settings.wallpaper, home.saved?.wallpaper)
                current = mode
            }
        }
    }

    @Test fun newYearSnowRespectsMotionAndVisibility() {
        fun sample(mode: NewYearMode, visible: Boolean = true, motion: Float = 1f): Pair<IntArray, IntArray> {
            val settings = Appearance(liteMode = false, newYear = mode, showHall = false, wallpaper = WallpaperMode.Off)
            return Home(320,680,"se","🇸🇪 Stockholm",false,animateWallpaper = visible, sysMotion = motion,
                initialAppearance = settings::encode).use { home ->
                home.waitFor { home.banner() != null && home.power().size == 2 }
                repeat(5) { home.render(200) }
                val banner = home.banner()!!
                val sky = banner.copy(bottom = banner.top + 13f)
                val before = home.sample(sky)
                repeat(10) { home.render(80) }
                before to home.sample(sky)
            }
        }
        val (still, later) = sample(NewYearMode.Always, motion = 0f)
        assertContentEquals(still, later)
        assertFalse(still.contentEquals(sample(NewYearMode.Off).first))
        val (hidden, paused) = sample(NewYearMode.Always, visible = false)
        assertContentEquals(hidden, paused)
        val (moving, next) = sample(NewYearMode.Always)
        assertFalse(moving.contentEquals(next))
    }

    @Test fun standardMoonWallpaperOnPhoneAndDesktopKeepsCountryCardAndReadableHeader() {
        fun rgbPart(c: Int, shift: Int) = (c ushr shift) and 255
        fun luma(c: Int): Double {
            fun channel(shift: Int): Double {
                val x = rgbPart(c, shift) / 255.0
                return if (x <= .04045) x / 12.92 else Math.pow((x + .055) / 1.055, 2.4)
            }
            return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
        }
        for (desktop in listOf(false, true)) for (day in listOf(false, true)) {
            val w = if (desktop) 1280 else 390
            val h = if (desktop) 768 else 844
            fun renderWallpaper(off: Boolean): BufferedImage {
                val stored: () -> String? = {
                    when {
                        off -> Appearance(liteMode = false, wallpaper = WallpaperMode.Off).encode()
                        buildEditionIsLite -> Appearance(liteMode = false).encode()
                        else -> null // Actual first launch with no appearance store.
                    }
                }
                return Home(w, h, "se", "🇸🇪 Stockholm", desktop, light = day, sysMotion = 0f,
                    initialAppearance = stored).use { home ->
                    home.waitFor { home.power().size == 2 && home.hasVisibleArt() }
                    assertNotNull(home.banner())
                    assertEquals(0, home.client.toggles)
                    val image = home.screen()
                    if (!off) {
                        val out = File("build/reports/standard-moon").also { it.mkdirs() }
                        val layout = if (desktop) "desktop" else "phone"
                        val scheme = if (day) "light" else "dark"
                        check(ImageIO.write(image, "png", File(out, "$layout-$scheme.png")))
                    }
                    image
                }
            }
            val on = renderWallpaper(false)
            val off = renderWallpaper(true)
            // Right content gutter stays outside the header controls, cards, and bottom navigation.
            val sample = (6 until h * 8 / 10 step 3)
            val pixels = sample.map { on.getRGB(w - 3, it) }
            val changed = sample.count { y -> on.getRGB(w - 3, y) != off.getRGB(w - 3, y) }
            assertTrue(changed >= sample.count() * .85, "Full window did not change")
            assertTrue(pixels.toSet().size >= 32, "Expected real textured scenery, not a flat fill")
            val titleInk = luma(if (day) 0x19312C else 0xF0F5F1)
            for (y in 6..54 step 4) {
                val bg = luma(on.getRGB(w - 3, y))
                assertTrue((maxOf(bg, titleInk) + .05) / (minOf(bg, titleInk) + .05) >= 4.5,
                    "Insufficient header contrast: desktop=$desktop day=$day y=$y")
            }
        }
    }

    @Test fun phoneAppearanceMoonRemainsVisibleAndTouchOpensRenamedDialog() {
        assertEquals(Glyph.Moon, appearanceHeaderGlyph(desktop = true, lite = false))
        assertEquals(Glyph.Settings, appearanceHeaderGlyph(desktop = true, lite = true))
        for (lite in listOf(false, true)) {
            assertEquals(appearanceHeaderGlyph(desktop = true, lite = false), appearanceHeaderGlyph(desktop = false, lite = lite))
            for ((width, font) in listOf(320 to "120", 390 to "100")) {
                Home(width, 680, "se", "SE-03", desktop = false, showHall = false,
                    lite = lite, animate = false, font = font, trayEnabled = true).use { home ->
                    fun button() = home.nodes().firstOrNull {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Оформление") == true
                    }
                    fun dialog() = home.nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "appearance-studio" }
                    home.waitFor { button() != null }
                    val icon = assertNotNull(button())
                    val bounds = icon.boundsInRoot
                    assertTrue(bounds.width >= 47f && bounds.height >= 47f, "Touch target: $bounds")
                    assertTrue(bounds.left > width / 2f && bounds.right <= width && bounds.top >= 0f && bounds.bottom < 110f,
                        "Appearance action is clipped or misplaced: $bounds")
                    assertFalse(home.nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Свернуть в трей") == true })
                    home.touch(icon)
                    home.waitFor { dialog() != null && home.nodes().any { n ->
                        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Оформление" } == true
                    } }
                    assertFalse(home.nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Студия оформления" } == true })
                    val done = assertNotNull(home.nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "studio-done" })
                    home.touch(done); home.waitFor { dialog() == null && button() != null }
                    assertEquals(0, home.client.toggles)
                    assertNull(home.saved)
                }
            }
        }
    }

    @Test fun trayActionSitsLeftOfAppearanceInBothDesktopModesAndUsesOnlyMinimize() {
        for (lite in listOf(false, true)) {
            Home(1000, 640, "se", "SE-03", desktop = true, showHall = false,
                lite = lite, animate = false, trayEnabled = true).use { home ->
                fun action(label: String) = home.nodes().firstOrNull {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                }
                home.waitFor { action("Свернуть в трей") != null && action("Оформление") != null }
                val tray = assertNotNull(action("Свернуть в трей"))
                val settings = assertNotNull(action("Оформление")).boundsInRoot
                val box = tray.boundsInRoot
                assertTrue(box.left > home.width / 2 && box.bottom < home.height / 4)
                assertTrue(abs(box.center.y - settings.center.y) <= 1f)
                assertTrue(settings.left - box.right in 6f..8f)
                home.click(tray)
                assertEquals(1, home.minimizeCalls)
                assertEquals(0, home.client.toggles)
                home.client.minimizeToTray = false
                home.waitFor { action("Свернуть в трей") == null }
                assertNotNull(action("Оформление"))
            }
        }
    }

    @Test fun liteDoesNotOfferTrayOnPhoneOrWithoutAUsableDesktopTray() {
        for (desktop in listOf(false, true)) {
            Home(if (desktop) 1000 else 360, 640, "se", "SE-03", desktop = desktop,
                lite = true, animate = false, trayAvailable = false, trayEnabled = true).use { home ->
                home.waitFor { home.power().size == 1 }
                assertFalse(home.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Свернуть в трей") == true
                })
            }
        }
    }

    @Test fun liteLakeAnimatesOnlySkyAndWaterWhenVisibleWithMotionEnabled() {
        fun checkLake(desktop: Boolean, lake: Boolean = true, visible: Boolean = true,
                      motion: Float = 1f, water: Boolean = true) {
            val w = if (desktop) 1000 else 360
            val h = if (desktop) 640 else 740
            Home(w,h,"se","🇸🇪 Стокгольм · SE-03",desktop,lite=true,lake=lake,
                animateWallpaper=visible,sysMotion=motion,water=water).use { home ->
                home.waitFor { home.power().size == 1 }
                repeat(3) { home.render(60) }
                val before = home.screen()
                repeat(7) { home.render(100) }
                val after = home.screen()
                fun changed(start: Int, end: Int): Boolean {
                    fun rows(image: BufferedImage) = image.getRGB(0,start,w,end-start,null,0,w)
                    return !rows(before).contentEquals(rows(after))
                }
                val active = lake && visible && motion > 0f
                val sky = (h * .38f).roundToInt()
                val shore = (h * .70f).roundToInt()
                if (!desktop) assertFalse(changed(0,64), "Phone header")
                assertEquals(active, changed(0,sky), "Comets")
                assertFalse(changed(sky,shore), "Mountains and power button")
                assertEquals(active && water, changed(shore,h), "Lake reflections")
                if (active && water) home.save(if (desktop) "lite-lake-desktop" else "lite-lake-phone")
            }
        }
        checkLake(desktop=true)
        checkLake(desktop=false)
        checkLake(desktop=true, water=false)
        checkLake(desktop=true, lake=false)
        checkLake(desktop=true, visible=false)
        checkLake(desktop=false, motion=0f)
    }

    @Test fun liteServerCardStaysBelowMoonAndTracksSelection() {
        for ((w,h,desktop) in listOf(Triple(360,740,false), Triple(640,280,false), Triple(1000,640,true))) {
            val name = if (h < 350) "🇸🇪 Stockholm · " + "северный маршрут ".repeat(9).trimEnd()
                else "🇸🇪 Стокгольм · SE-03"
            Home(w,h,"se",name,desktop,animate=false,lite=true,font=if (h < 350) "120" else "100").use { home ->
                home.client.phase = "connected"  // Fixture only; do not start a connection.
                fun text(copy: String) = home.nodes().firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == copy } == true
                }
                home.waitFor { home.power().size == 1 && text("Швеция") != null && text(name.drop(4).trimStart()) != null }
                val button = home.power().single().boundsInRoot
                val country = text("Швеция")!!.boundsInRoot
                val subtitle = text(name.drop(4).trimStart())!!.boundsInRoot
                assertTrue(abs(button.center.x - w / 2f) <= 2 && button.height >= 48)
                assertTrue(button.bottom <= country.top && country.bottom <= subtitle.top)
                assertTrue(abs(country.left - subtitle.left) <= 2)
                assertTrue(text("Подключено")!!.boundsInRoot.bottom <= text("00:40:27")!!.boundsInRoot.top)
                assertTrue(text("00:40:27")!!.boundsInRoot.bottom <= button.top)
                assertTrue(subtitle.left >= 8 && subtitle.right <= w - 8 && subtitle.bottom <= h)
                val center = button.center
                // Sample the illuminated disk between the power symbol and the rim.
                val face = home.screen().getRGB((center.x + button.width * .30f).toInt(), center.y.toInt())
                assertTrue((face shr 16 and 255) > 180, "The connected moon must be lit immediately")
                home.save("lite-selected-server-" + if (desktop) "desktop" else if (h < 350) "landscape" else "phone")
                home.client.currentName = "Relay 🇫🇮"
                home.waitFor { text("Relay 🇫🇮") != null && text("Швеция") == null }
                assertNull(text("Финляндия"))
                home.client.currentKey = "missing"
                home.waitFor { text("Relay 🇫🇮") == null }
            }
        }
    }

    @Test fun liteProbeUsesSelectedOnlyAndCanCancelWithoutMovingThePowerButton() {
        for (protocol in listOf("vless", "qwdtt")) Home(320,680,"se","🇸🇪 SE-03",false,
            animate=false,lite=true,protocol=protocol).use { home ->
            home.client.probeMethod = if (protocol == "qwdtt") "incy" else "proxy"
            fun button(copy: String) = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(copy) == true
            }
            val run = "Проверить задержку выбранного сервера"
            val stop = "Остановить замер задержки"
            home.waitFor { home.power().size == 1 && button(run) != null }
            val control = button(run)!!.boundsInRoot; val orb = home.power().single().boundsInRoot
            assertTrue(control.top > orb.bottom && control.center.x > orb.center.x && control.right <= home.width)
            home.save("lite-offline")
            assertEquals("Нет результата", button(run)!!.config[SemanticsProperties.StateDescription])
            home.click(button(run)!!)
            home.waitFor { home.client.probes == 1 && button(stop) != null }
            assertEquals("proxy", home.client.checkedMethod)
            assertEquals(orb, home.power().single().boundsInRoot)
            home.click(button(stop)!!)
            home.waitFor { home.client.cancellations == 1 && button(run) != null }
            home.client.checkedMs = 800.0
            home.waitFor { button(run)?.config?.getOrNull(SemanticsProperties.StateDescription) == "Средняя задержка" }
            assertFalse(home.hasMillisecondsText())
            assertEquals(control, button(run)!!.boundsInRoot)
            home.client.currentKey = "gone"
            home.waitFor { button(run)?.config?.getOrNull(SemanticsProperties.StateDescription) == "Сервер не выбран" }
        }
    }

    @Test fun liteProbeShowsOnlyColorForAllMethodsAndReturnsToBlackWithoutAResult() {
        Home(360, 740, "se", "🇸🇪 SE-03", desktop = false, animate = false, lite = true).use { home ->
            val run = "Проверить задержку выбранного сервера"
            fun button() = home.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(run) == true
            }
            fun assertIndicator(ms: Double?, caption: String, rgb: Int) {
                home.client.checkedMs = ms
                home.waitFor { button()?.config?.getOrNull(SemanticsProperties.StateDescription) == caption }
                home.render()
                val bounds = assertNotNull(button()).boundsInRoot
                assertTrue(bounds.width >= 48f && bounds.height >= 48f)
                assertFalse(home.hasMillisecondsText(), "Lite must never render the numerical backend label")
                assertFalse(home.nodes().any { n -> bounds.contains(n.boundsInRoot.center) &&
                    n.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true
                }, "The ping button must not contain any visible text, even a number without a unit")
                assertTrue(home.sample(bounds).count { (it and 0xffffff) == rgb } >= 20,
                    "Expected the actual Lite latency control to paint " + rgb.toString(16) + " at " + ms)
            }
            for ((method, values) in mapOf(
                "proxy" to listOf(799.0, 1000.0, 1001.0), "incy" to listOf(79.9, 80.0, 120.0),
                "tcp" to listOf(40.0, 80.0, 81.0), "icmp" to listOf(40.0, 41.0, 81.0)
            )) {
                home.client.probeMethod = method
                assertIndicator(null, "Нет результата", 0x000000)
                assertIndicator(values[0], "Низкая задержка", 0x69EBC1)
                assertIndicator(values[1], "Средняя задержка", 0xFFDC91)
                assertIndicator(values[2], "Высокая задержка", 0xFF999F)
            }
            home.client.checkFailed = true
            assertIndicator(41.0, "Проверка не удалась", 0x000000)
            home.client.checkFailed = false
            home.client.checkedMethod = "proxy" // Latency was measured with a different method.
            assertIndicator(41.0, "Нет результата", 0x000000)
            home.client.checkedMethod = "icmp"
            assertIndicator(41.0, "Средняя задержка", 0xFFDC91)
            assertIndicator(null, "Нет результата", 0x000000) // Engine dropped the expired sample.
        }
    }

    @Test fun ordinaryProbeStillDisplaysMilliseconds() {
        Home(440, 900, "se", "SE-03", desktop = true, showHall = false, animate = false).use { home ->
            home.client.probeMethod = "proxy"
            home.client.checkedMs = 808.0
            home.waitFor { home.hasMillisecondsText() }
            assertTrue(home.nodes().any { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "808.0 мс" } == true
            })
        }
    }

    @Test fun liteCorePhaseAndErrorAreVisibleWithoutOverlapAndCanCancel() {
        for ((w,h,desktop) in listOf(Triple(360,740,false), Triple(640,280,false), Triple(1000,640,true))) {
            val name = "🇸🇪 Стокгольм · SE-03"
            Home(w,h,"se",name,desktop,animate=false,lite=true,font=if(h<350) "120" else "100").use { home ->
                fun text(copy: String) = home.nodes().firstOrNull { n ->
                    n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == copy } == true
                }
                fun orb(caption: String) = home.nodes().firstOrNull { n ->
                    n.config.getOrNull(SemanticsProperties.StateDescription) == caption &&
                        n.config.getOrNull(SemanticsProperties.Role) == Role.Button
                }
                fun assertPlacement(caption: String) {
                    val button = orb(caption)!!.boundsInRoot
                    val status = text(caption)!!.boundsInRoot
                    val country = text("Швеция")!!.boundsInRoot
                    val subtitle = text(name.drop(4).trimStart())!!.boundsInRoot
                    assertTrue(abs(button.center.x - w / 2f) <= 2 && button.height >= 48)
                    assertTrue(status.bottom <= button.top && button.bottom <= country.top && country.bottom <= subtitle.top)
                    assertTrue(status.left >= 8 && status.right <= w - 8 && subtitle.bottom <= h)
                }
                val selecting = "Подбираем ядро для подключения…"
                home.client.phase = "connecting"; home.client.coreSelecting = true
                home.waitFor { orb(selecting) != null && text(selecting) != null && text(name.drop(4).trimStart()) != null }
                assertPlacement(selecting)
                if(h>=350) home.save("lite-selecting-core-" + if(desktop) "desktop" else "phone")
                home.click(orb(selecting)!!)
                home.waitFor { home.client.toggles == 1 && text("Отключаем VPN…") != null }
                home.client.coreSelecting = false; home.client.phase = "error"; home.client.connectionErrorCode = "all_cores_failed"
                val failed = "Ни один способ не сработал. Выберите другой сервер."
                home.waitFor { orb(failed) != null && text(failed) != null && text(name.drop(4).trimStart()) != null }
                assertPlacement(failed)
                if (h < 350) {
                    home.waitFor { text("Исправить") != null }
                    val recover = home.nodes().first { n ->
                        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Исправить" } == true
                    }
                    // The button may merge its label into its clickable parent.
                    var clickable: SemanticsNode? = recover
                    while (clickable != null && clickable.config.getOrNull(SemanticsActions.OnClick) == null)
                        clickable = clickable.parent
                    assertTrue(clickable?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    home.waitFor { text("Восстановление подключения") != null && text("Отчёт об ошибке") != null }
                    val close = text("Закрыть")!!
                    var closeButton: SemanticsNode? = close
                    while (closeButton != null && closeButton.config.getOrNull(SemanticsActions.OnClick) == null)
                        closeButton = closeButton.parent
                    assertTrue(closeButton?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    home.waitFor { text("Восстановление подключения") == null }
                }
                assertNull(text("diagnostic-only-fake-secret"))
                if(h>=350) home.save("lite-friendly-error-" + if(desktop) "desktop" else "phone")
                home.client.connectionErrorCode = null; home.client.phase = "connected"
                home.waitFor { text(failed) == null && text(name.drop(4).trimStart()) != null && orb("Подключено") != null }
            }
        }
    }

    @Test fun liteRefreshWithAllSourcesUpdatesAllSubscriptions() {
        Home(360,740,"se","🇸🇪 Стокгольм · SE-03",false,animate=false,lite=true).use { home ->
            home.client.autoSource = "all"
            fun refresh() = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Обновить все подписки") == true
            }
            home.waitFor { refresh() != null }
            home.click(refresh()!!)
            home.waitFor { home.client.updates == 1 }
        }
    }

    @Test fun liteServerDialogChecksServersAndDistinguishesFailedFromUntested() {
        Home(360,740,"nl","🇳🇱 Амстердам",false,animate=false,lite=true).use { home ->
            home.client.extraProfiles = listOf(buildJsonObject {
                put("key","se"); put("name","🇸🇪 Стокгольм"); put("protocol","qwdtt")
            })
            fun named(text: String) = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            fun mark(description: String) = home.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Проверка задержки: $description") == true
            }
            home.waitFor { named("Нидерланды") != null }
            home.click(named("Нидерланды")!!)
            home.waitFor { named("Проверить сервера") != null && named("🇸🇪 Стокгольм") != null }
            home.click(named("Проверить сервера")!!)
            home.waitFor { named("Остановить") != null }
            assertEquals(listOf("nl", "se"), home.client.measuredKeys)
            assertEquals("proxy", home.client.checkedMethod)
            home.click(named("Остановить")!!)
            home.waitFor { home.client.cancellations == 1 && named("Проверить сервера") != null }
            home.click(named("Проверить сервера")!!)
            home.waitFor { home.client.probes == 2 }
            home.client.checkFailed = true
            home.client.checkedMs = 42.0
            home.client.checkRunning = false
            home.waitFor { mark("Проверка не удалась") != null && named("Проверить сервера") != null }
            home.render()
            val failed = home.sample(assertNotNull(mark("Проверка не удалась")).boundsInRoot)
            val unknown = home.sample(assertNotNull(mark("Нет результата")).boundsInRoot)
            // The top left of the signal is blank unless the diagonal is drawn.
            assertTrue((failed[8 * 26 + 8] and 0xff) > 160)
            assertEquals(0, unknown[8 * 26 + 8] and 0xffffff)
            assertNull(home.client.manualSelection)
            home.save("lite-server-check")
            home.client.checkFailed = false
            home.waitFor { mark("Низкая задержка") != null }
        }
    }

    @Test fun liteServerDialogSelectsManuallyAndSwitchRestoresAutomaticSelection() {
        Home(390,788,"nl","🇳🇱 Амстердам",false,animate=false,lite=true).use { home ->
            fun named(copy: String) = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == copy } == true
            }
            home.client.autoSource = "all"
            home.client.phase = "connected"
            home.client.checkedMs = 24.0
            home.client.probeMethod = "tcp"
            home.waitFor { named("00:40:27") != null && home.nodes().any {
                it.config.getOrNull(SemanticsProperties.StateDescription) == "Низкая задержка"
            } }
            assertFalse(home.hasMillisecondsText())
            home.render(32); home.render(300)
            home.save("lite-connected")
            home.click(named("Нидерланды")!!)
            home.waitFor { named("Готово") != null && named("🇳🇱 Амстердам") != null }
            assertNotNull(named("При выборе вручную автовыбор отключится."))
            fun mark(description: String) = home.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Проверка задержки: $description") == true
            }
            val rowStatus = assertNotNull(mark("Низкая задержка"))
            assertFalse(home.hasMillisecondsText(), "The Lite server picker must not leak the numeric label either")
            assertTrue(home.sample(rowStatus.boundsInRoot).count { (it and 0xffffff) == 0x69EBC1 } >= 20)
            home.client.checkedMethod = "proxy" // Cached probe does not belong to selected TCP method.
            home.waitFor { mark("Нет результата") != null }
            home.render()
            assertTrue(home.sample(assertNotNull(mark("Нет результата")).boundsInRoot).count { (it and 0xffffff) == 0 } >= 20)
            home.click(named("🇳🇱 Амстердам")!!)
            home.waitFor { home.client.manualSelection == "nl" && named("Готово") == null }
            home.click(named("Автовыбор сервера")!!)
            home.waitFor { home.client.autoRequests == 1 && home.client.autoSource == "all" }
            home.click(named("Автовыбор сервера")!!)
            home.waitFor { home.client.autoSource == null }
            assertEquals(0, home.client.toggles)
        }
    }

    @Test fun liteCustomizationOpensConnectionSettingsAndReturnsToLite() {
        Home(400,780,"se","🇸🇪 SE-03",false,animate=false,lite=true).use { home ->
            fun named(text: String) = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            fun moon() = home.nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Оформление") == true
            }
            home.waitFor { home.power().size == 1 && moon() != null }
            home.click(moon()!!)
            home.waitFor { named("Настройки подключения") != null }
            home.click(named("Настройки подключения")!!)
            home.waitFor { named("Назад в Lite") != null && named("Подключение") != null }
            home.click(named("Назад в Lite")!!)
            home.waitFor { named("Назад в Lite") == null && named("Швеция") != null && home.power().size == 1 }
            assertNull(home.saved)
        }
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
                        assertEquals(desktop, home.title("Время сессии") || home.title("Сеанс"))
                        home.assertConnectionDetailsPlacement()
                    } else {
                        if (!desktop) {
                            home.assertConnectionDetailsPlacement()
                            home.save("hall-$w")
                        }
                        assertTrue(banner.bottom-power.bottom>=14f)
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

    @Test fun standardMoonKeepsServerControlsAndStatistics() {
        for ((w,h,desktop) in listOf(Triple(320,740,false), Triple(412,860,false), Triple(1120,900,true))) {
            Home(w,h,"lv","🇱🇻 Рига",desktop,animate=false,moon=true,light=true,font=if(w==320) "120" else "100").use { home ->
                home.waitFor { home.power().size == 2 && home.hasArt() }
                assertTrue(home.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Пейзаж: Лунное озеро") == true
                })
                home.assertConnectionDetailsPlacement()
                home.save("moon-$w")
                home.click(home.currentButton())
                home.waitFor { home.client.toggles == 1 && home.title("Подключается…") }
                home.client.phase="connected"
                home.waitFor { home.power().size == 2 && home.title("Подключено") }
                home.save("moon-$w-online")
                val delay = home.nodes().first { n ->
                    n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Задержка" } == true
                }
                home.click(delay)
                home.waitFor { home.client.probes == 1 }
            }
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
                home.assertConnectionDetailsPlacement(overlay = false)
                home.save(if (pixel) "nl-narrow-pixel" else "nl-narrow")
            }
        }
    }

    private fun Home.assertConnectionDetailsPlacement(overlay: Boolean = desktop) {
        val frame = requireNotNull(banner())
        for (text in listOf("Получено", "Отправлено", "Задержка", "Проверка сайтов", label)) {
            val node = nodes().first { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            val bounds = node.boundsInRoot
            if (overlay) assertTrue(frame.contains(bounds.center), text)
            else assertTrue(bounds.top >= frame.bottom, "$text $bounds, banner $frame")
        }
    }

    @Test fun customizationSwitchSavesAndRestoresTheTypeface() {
        Home(1120,900,"hk","🇭🇰 Гонконг",true,animate=false,typeface="serif").use { home ->
            fun settings() = home.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Оформление") == true
            }
            fun toggle() = home.nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Пиксельный режим" } == true
            }
            home.waitFor { settings() != null && home.hasVisibleArt() }
            home.click(requireNotNull(settings()))
            home.waitFor { home.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "studio-category-text" } }
            val fonts = home.nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == "studio-category-text" }
            assertTrue(fonts.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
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

    @Test fun publicIpOnlyLoadsOnClickAndClosesWhenSwitching() {
        for (lite in listOf(false, true)) Home(412, 860, "lv", "🇱🇻 Рига", false, animate = false, lite = lite).use { home ->
            fun find(label: String) = home.nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            }
            home.waitFor { find("IP") != null && (lite || home.hasVisibleArt()) }
            assertEquals(0, home.client.ipRequests)
            home.click(requireNotNull(find("IP")))
            home.waitFor { find("203.0.113.1") != null }
            assertTrue(find("Example · AS64500") != null)
            assertNotNull(find("Дата-центр"))
            assertNotNull(find("75"))
            assertNotNull(find("Обнаружено"))
            assertNotNull(find("Нет записей"))
            assertNotNull(find("Нет данных"))
            assertNotNull(find("Записей — 3"))
            // Wait for the bottom sheet to slide into the viewport before clicking.
            home.waitFor { (find("Обновить")?.boundsInRoot?.bottom ?: Float.MAX_VALUE) in 1f..860f }
            repeat(24) { home.render() }
            val refresh = requireNotNull(find("Обновить")).boundsInRoot
            home.clickAt(Offset(refresh.left + 130f, refresh.center.y))
            home.waitFor { find("203.0.113.2") != null }
            assertNull(find("Дата-центр"))
            repeat(24) { home.render() }
            val close = requireNotNull(find("Закрыть")).boundsInRoot
            home.clickAt(Offset(close.left + 130f, close.center.y))
            home.waitFor { find("Внешний IP") == null }
            home.click(requireNotNull(find("IP")))
            home.waitFor { home.client.ipRequests == 3 && find("Внешний IP") != null }
            home.client.phase = "connecting"
            home.waitFor { find("Внешний IP") == null }
            assertEquals(3, home.client.ipRequests)
        }
    }

    @Test fun narrowDesktopKeepsControlsAndStatsOnThePanoramaWhileCheckingSites() {
        for (width in listOf(600, 768)) Home(width,900,"lv","🇱🇻 Рига",true,animate=false,light=true).use { home ->
            home.waitFor { home.hasVisibleArt() && home.title("Проверка сайтов") }
            assertTrue(home.title("IP"))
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

