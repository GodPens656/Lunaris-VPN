package dev.sever.client

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import kotlin.test.*

/** Drives both shared Settings entry points. Only a synthetic local client is ever used. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class ServerReserveSceneTest {
    private val fakeNames = mapOf("hy" to "🇸🇪 Север", "q" to "🇫🇮 Берег",
        "v" to "🇱🇻 Город", "excluded" to "🇷🇺 Озеро", "foreign" to "🇵🇱 Другая подписка", "own" to "Ручной")
    private val fakeProtocols = mapOf("hy" to "hysteria2", "q" to "qwdtt", "v" to "vless",
        "excluded" to "hysteria2", "foreign" to "vless", "own" to "trojan")

    private inner class Fixture {
        val overrides = mutableMapOf<String, Boolean>()
        val changes = mutableListOf<Pair<String, Boolean?>>()
        val unexpected = mutableListOf<String>()
        var source = "alpha"
        fun data() = buildJsonObject {
            put("version", "1.2.0"); put("status", "disconnected"); put("server_source", source)
            putJsonObject("settings") {
                put("auto_server", true); put("mode", "proxy"); put("core", "mihomo")
                put("server_exclusions", strings(listOf("excluded")))
            }
            putJsonArray("subscriptions") { add(buildJsonObject { put("id", "alpha"); put("name", "Северная подписка") })
                add(buildJsonObject { put("id", "beta"); put("name", "Южная подписка") }) }
            putJsonArray("profiles") {
                for ((key, name) in fakeNames) add(buildJsonObject {
                    val type = fakeProtocols.getValue(key)
                    put("key", key); put("name", name); put("protocol", type)
                    if (key != "own") put("source_id", if (key == "foreign") "beta" else "alpha")
                    put("auto_reserve", overrides[key] ?: (type == "hysteria2" || type == "qwdtt"))
                    put("auto_reserve_override", overrides[key]?.let(::JsonPrimitive) ?: JsonNull)
                })
            }
        }
        val client = object : Client {
            override suspend fun start() = data()
            override suspend fun request(method: String, args: JsonObject): JsonElement = when (method) {
                "snapshot" -> data()
                "set_server_reserve" -> {
                    assertEquals(setOf("key", "reserve"), args.keys)
                    val key = requireNotNull(args.text("key"))
                    val value = (args["reserve"] as JsonPrimitive).booleanOrNull
                    if (value == null) { assertEquals(JsonNull, args["reserve"]); overrides.remove(key) }
                    else overrides[key] = value
                    changes += key to value
                    data()
                }
                "toggle", "select_auto_server", "settings", "select", "set_server_source",
                "set_server_exclusion", "measure" -> { unexpected += method; error("Unexpected RPC: $method") }
                else -> JsonNull
            }
        }
    }

    private inner class Screen(val f: Fixture, val lite: Boolean, val desktop: Boolean) : AutoCloseable {
        private val size = if (desktop) IntSize(1024, 800) else IntSize(390, 844)
        private val owners = mutableListOf<SemanticsOwner>()
        private val surface = Surface.makeRasterN32Premul(size.width, size.height)
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo { override val containerSize = size }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        private val scene = CanvasLayersComposeScene(size = size, platformContext = context,
            coroutineContext = Dispatchers.Unconfined + object : MotionDurationScale { override val scaleFactor = 0f })
        private var stamp = 1_000_000_000L
        private val platform = object : AppPlatform {
            override val desktop = this@Screen.desktop
            override fun readAppearance() = Appearance(theme = if (lite) "glass" else "material", liteMode = lite, liteLake = false, animateTransitions = false,
                showHall = false, wallpaper = WallpaperMode.Off).encode()
            override fun saveAppearance(value: String) = Unit
            override fun copySubscriptionLink(link: String) = Unit
            override fun dateTime(epochSeconds: Double) = ""
        }
        init { scene.setContent { LunarisApp(f.client, platform, { 88_000L }, openSettings = 1,
            animateWallpaper = false, systemDark = lite) } }
        private fun nodes(merged: Boolean = false) = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
        private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        fun has(label: String) = nodes().any { label in it.labels() }
        fun until(condition: () -> Boolean) {
            val end = System.nanoTime() + 8_000_000_000L
            do {
                stamp += 16_000_000; scene.render(surface.canvas.asComposeCanvas(), stamp)
                if (condition()) return
                Thread.sleep(8)
            } while (System.nanoTime() < end)
            fail("Missing settings control (lite=$lite desktop=$desktop): " + nodes().flatMap { it.labels() }.takeLast(80))
        }
        fun tap(label: String) {
            until { has(label) }
            var node: SemanticsNode? = nodes().last { label in it.labels() }
            while (node != null && node.config.getOrNull(SemanticsActions.OnClick)?.action == null) node = node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true, label)
        }
        fun open() {
            fun list(): SemanticsNode? = nodes().firstNotNullOfOrNull { child ->
                if (child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Оформление" } != true) return@firstNotNullOfOrNull null
                var n: SemanticsNode? = child
                while (n != null && n.config.getOrNull(SemanticsActions.ScrollToIndex) == null) n = n.parent
                n
            }
            until { list() != null }
            assertTrue(list()!!.config[SemanticsActions.ScrollToIndex].action!!.invoke(if (desktop) 5 else 4))
            tap("Автоподбор, резерв и исключения"); tap("Настроить резерв")
            until { has("По умолчанию в резерве Hysteria2 и qWDTT.") }
        }
        fun isReserve(key: String) = nodes(true).first { fakeNames.getValue(key) in it.labels() &&
            it.config.getOrNull(SemanticsProperties.ToggleableState) != null }.config[SemanticsProperties.ToggleableState] == ToggleableState.On
        fun query(term: String) {
            val n = nodes().last { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertTrue(n.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(term)) == true)
        }
        fun capture() {
            val dir = File("build/reports/server-reserve").apply { mkdirs() }
            surface.makeImageSnapshot().use { pic -> pic.encodeToData(EncodedImageFormat.PNG)!!.use { data ->
                File(dir, if (lite) "lite-phone.png" else "standard-desktop.png").writeBytes(data.bytes)
            } }
        }
        override fun close() { scene.close(); surface.close() }
    }

    @Test fun bothSettingsScreensEditOnlyThisProfileAndRespectExclusionsAndSource() {
        for ((lite, desktop) in listOf(false to true, true to false)) {
            val f = Fixture()
            Screen(f, lite, desktop).use { s ->
                s.open()
                s.until { s.has(fakeNames.getValue("excluded")) && s.has("Источник: Северная подписка") }
                assertTrue(s.isReserve("hy")); assertTrue(s.isReserve("q")); assertFalse(s.isReserve("v"))
                assertFalse(s.has(fakeNames.getValue("foreign"))); assertFalse(s.has(fakeNames.getValue("own")))
                assertTrue(s.has("Hysteria2 · Исключён из автоподбора"))
                s.capture()
                s.tap(fakeNames.getValue("hy")); s.until { !s.isReserve("hy") }
                s.tap(fakeNames.getValue("v")); s.until { s.isReserve("v") }
                s.tap("Только резервные"); s.until { !s.has(fakeNames.getValue("hy")) && s.has(fakeNames.getValue("v")) }
                s.tap("Вернуть по умолчанию: " + fakeNames.getValue("v"))
                s.until { !s.has(fakeNames.getValue("v")) && s.has(fakeNames.getValue("q")) }
                s.tap("Только резервные"); s.until { s.has(fakeNames.getValue("v")) }
                s.query("qwdtt"); s.until { !s.has(fakeNames.getValue("hy")) && s.has(fakeNames.getValue("q")) }
                s.query("ни одного совпадения"); s.until { s.has("Совпадений нет. Измените запрос.") }
                // A subscription refresh can change the active scope while this dialog is open.
                // No stale search, old row or write is allowed to cross to the new source.
                f.source = "beta"; s.until { s.has("Источник: Южная подписка") && s.has(fakeNames.getValue("foreign")) }
                assertFalse(s.has(fakeNames.getValue("hy"))); assertFalse(s.has(fakeNames.getValue("q")))
                f.source = "manual"; s.until { s.has("Источник: Вручную") && s.has(fakeNames.getValue("own")) }
                assertFalse(s.has(fakeNames.getValue("foreign")))
                s.tap("Готово"); s.until { !s.has("По умолчанию в резерве Hysteria2 и qWDTT.") }
                assertEquals(listOf("hy" to false, "v" to true, "v" to null), f.changes)
                assertTrue(f.unexpected.isEmpty(), f.unexpected.toString())
            }
        }
    }

    @Test fun scopesCountActiveReservesOnlyAndHonorBackendNotServerName() {
        val f = Fixture()
        assertEquals(2, reserveCatalog(f.data()).availableReserve)
        f.source = "all"
        assertEquals(6, reserveCatalog(f.data()).options.size)
        f.source = "manual"; assertEquals(listOf("own"), reserveCatalog(f.data()).options.map { it.key })
        f.source = "beta"; assertEquals("Южная подписка", reserveCatalog(f.data()).sourceName)
        f.source = "missing"; assertTrue(reserveCatalog(f.data()).options.isEmpty())
        f.source = "all"; f.overrides["q"] = false; f.overrides["v"] = true
        assertEquals(listOf("hy", "v", "excluded"), reserveCatalog(f.data()).options.filter { it.reserve }.map { it.key })
    }
}
