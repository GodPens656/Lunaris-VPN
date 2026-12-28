package dev.sever.client

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.jetbrains.skia.Surface
import kotlin.test.*

/** Drives the actual card and modal with fake local native responses; no clipboard or VPN. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class SubscriptionReplaceWorkflowTest {
    private val secret = "https://example.invalid/s?private=synthetic-secret"
    private val summary = buildJsonObject { put("ticket","once"); put("before",2); put("after",3); put("retained",1); put("removed",1); put("added",2); put("rejected",1); put("duplicates",0) }

    private inner class Fixture(kind: String = "http", inSettings: Boolean = false) : AutoCloseable {
        private val size = IntSize(460, 750)
        private val owners = mutableListOf<SemanticsOwner>()
        private val paint = Surface.makeRasterN32Premul(size.width,size.height)
        private val context = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo by PlatformContext.Empty.windowInfo { override val containerSize = size }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner:SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner:SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner:SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner:SemanticsOwner,semanticsNodeId:Int) = Unit
            }
        }
        private val scene = CanvasLayersComposeScene(size=size,platformContext=context,
            coroutineContext=Dispatchers.Unconfined+object:MotionDurationScale{override val scaleFactor=0f})
        private var stamp = 1_000_000_000L
        private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val calls = mutableListOf<String>()
        val inputs = mutableListOf<String>()
        var failOnce = false
        var hold: CompletableDeferred<Unit>? = null
        private val native = object : Client {
            override suspend fun start() = json()
            override suspend fun request(method:String,args:JsonObject):JsonElement {
                calls += method
                assertEquals("s",args.text("id"))
                return when(method) {
                    "preview_subscription_url" -> {
                        inputs += requireNotNull(args.text("url")); hold?.await()
                        if (failOnce) { failOnce=false; error("private platform message: " + secret) }
                        summary
                    }
                    "discard_subscription_url" -> { assertEquals("once",args.text("ticket")); JsonNull }
                    "apply_subscription_url" -> {
                        assertEquals(setOf("id","ticket"),args.keys)
                        buildJsonObject { put("saved",true);put("count",3);putJsonObject("snapshot"){
                            put("status","disconnected");putJsonObject("settings"){} } }
                    }
                    else -> error("Unexpected RPC: " + method)
                }
            }
        }
        val model = LunarisModel(native,scope)
        init {
            scene.setContent { MaterialTheme { CompositionLocalProvider(LocalScreenTransitions provides false) {
                val sub = buildJsonObject { put("id","s"); put("kind",kind); put("name","Test"); put("count",2) }
                if (inSettings) SubscriptionReplaceSettingsEntry(buildJsonObject { putJsonArray("subscriptions") {
                    add(sub); add(buildJsonObject { put("id","q"); put("kind","qwdtt") })
                } }, model) else SubscriptionReplaceAction(sub,model)
            } } }
        }
        private fun nodes() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled=false) }
        private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        fun has(label:String) = nodes().any { label in it.labels() }
        fun until(condition:()->Boolean) {
            val end = System.nanoTime()+6_000_000_000L
            do {
                stamp+=16_000_000L; scene.render(paint.canvas.asComposeCanvas(),stamp)
                if(condition()) return
                Thread.sleep(6)
            } while(System.nanoTime()<end)
            fail("Expected subscription editor state was not reached")
        }
        fun tap(label:String) {
            until { has(label) }
            var node:SemanticsNode?=nodes().last { label in it.labels() }
            while(node!=null && node.config.getOrNull(SemanticsActions.OnClick)?.action==null) node=node.parent
            assertTrue(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke()==true,label)
        }
        fun enter(text:String) {
            until { nodes().any { it.config.getOrNull(SemanticsActions.SetText)?.action!=null } }
            val field=nodes().last { it.config.getOrNull(SemanticsActions.SetText)?.action!=null }
            assertTrue(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text)) == true)
        }
        override fun close(){ scene.close(); scope.cancel(); paint.close() }
    }

    @Test fun failedCheckRetainsDraftAndNothingIsSavedWithoutSeparateConfirmation() {
        Fixture().use { f ->
            f.tap("Заменить ссылку"); f.enter(secret); f.failOnce=true; f.tap("Проверить")
            f.until { f.has("Ответ не получен. Проверьте состояние подписки и повторите попытку.") }
            assertFalse(f.has("private platform message: " + secret))
            f.tap("Проверить"); f.until { f.has("Серверов сейчас: 2. По новой ссылке: 3.") }
            assertTrue(f.has("Сохранятся вместе с настройками: 1. Новых серверов: 2."))
            assertTrue(f.has("Исчезнут из подписки: 1. У новой ссылки больше нет этих серверов."))
            assertEquals(listOf(secret,secret),f.inputs)
            assertFalse("apply_subscription_url" in f.calls)
            f.tap("Заменить"); f.until { f.model.notice=="Ссылка заменена. Серверов: 3." }
            assertEquals(listOf("preview_subscription_url","preview_subscription_url","apply_subscription_url"),f.calls)
        }
    }
    @Test fun cancellationDuringFetchDiscardsLatePreviewAndSpecialCardsNeverOfferReplacement() {
        Fixture().use { f ->
            f.hold=CompletableDeferred()
            f.tap("Заменить ссылку"); f.enter(secret); f.tap("Проверить")
            f.until { f.has("Проверяем…") }; f.tap("Отмена")
            f.hold!!.complete(Unit); f.until { "discard_subscription_url" in f.calls }
            assertFalse("apply_subscription_url" in f.calls)
        }
        Fixture("qwdtt").use { f -> f.until { true }; assertFalse(f.has("Заменить ссылку"));assertTrue(f.calls.isEmpty()) }
    }
    @Test fun searchableSettingsReachTheEditorDirectlyWithoutSwitchingLiteOff() {
        assertTrue(findSettingEntries("замена ссылки", desktop=false, mobile=true, tutorial=false).any { it.target == "subscription-replace" })
        Fixture(inSettings=true).use { f ->
            f.tap("Заменить ссылку подписки"); f.until { f.has("Новая ссылка подписки") }
            f.tap("Отмена"); assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun rejectsMalformedCountsAndNeverEchoesArbitraryNativeMessages() {
        for (p in listOf(json(),JsonObject(summary+("after" to JsonPrimitive(0))),JsonObject(summary+("duplicates" to JsonPrimitive(-1))))) {
            assertFails { SubscriptionUrlPreview.read(p) }
        }
        val msg = subscriptionReplacementError(IllegalStateException("got " + secret))
        assertFalse("private" in msg); assertFalse("https:" in msg)
    }
}
