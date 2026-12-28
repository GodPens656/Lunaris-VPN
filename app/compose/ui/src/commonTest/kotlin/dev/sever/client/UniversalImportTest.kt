package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlinx.serialization.json.*

class UniversalImportTest {
    @Test fun detectHttpSubscriptionBeforeManualImport() {
        val input = identifyImport("  https://example.invalid/sub \n")
        assertEquals(ImportKind.Subscription, input.kind)
        assertEquals("https://example.invalid/sub", input.text)
    }

    @Test fun detectSingleLocalQwdttAndDeepLink() {
        assertEquals(ImportKind.Qwdtt, identifyImport("QWDTT://config?name=Demo").kind)
        assertEquals(ImportKind.Qwdtt, identifyImport("lunaris://import://qwdtt://config?name=Demo").kind)
        assertEquals(ImportKind.Subscription, identifyImport("lunaris://import//https://example.invalid/sub").kind)
    }

    @Test fun detectManualListAndJson() {
        assertEquals(ImportKind.Servers, identifyImport("vless://fake\ntrojan://fake").kind)
        assertEquals(ImportKind.Servers, identifyImport("""{"version":1,"links":["vless://fake"]}""").kind)
        assertEquals(ImportKind.Servers, identifyImport("dmxlc3M6Ly9mYWtl").kind)
        assertEquals(ImportKind.Empty, identifyImport("  ").kind)
    }

    @Test fun mixedSubscriptionAndServerNeverBecomeNetworkRequest() {
        for (text in listOf(
            "https://example.invalid/sub\nvless://fake", "vless://fake\nqwdtt://config?name=Demo",
            "https://example.invalid/a\nhttps://example.invalid/b", "lunaris://other/fake"
        )) {
            assertEquals(ImportKind.Invalid, identifyImport(text).kind)
            assertNotNull(identifyImport(text).error)
        }
    }

    @Test fun preserveManualLineNumbersAndSafeExplanations() {
        val result = importOutcome(buildJsonObject {
            put("imported", 0); put("duplicates", 1)
            putJsonArray("rejected") {
                addJsonObject { put("line", 2); put("reason", "Не распознан формат ссылки.") }
                addJsonObject { put("line", 5); put("reason", "Ошибка https://example.invalid/private") }
            }
        })
        assertEquals(0, result.added)
        assertEquals(1, result.duplicates)
        assertEquals(2 to "Не распознан формат ссылки.", result.rejected.first())
        assertEquals(5, result.rejected.last().first)
        assertFalse(result.rejected.last().second.contains("example.invalid"))
    }

    @Test fun offerConnectOnlyForActualSelectedOrScopedServer() {
        val base = buildJsonObject {
            put("selected", "new")
            put("server_source", "manual")
            putJsonArray("profiles") {
                addJsonObject { put("key", "new"); put("name", "Demo"); put("source_id", "other") }
            }
            putJsonObject("settings") { put("auto_server", false) }
        }
        assertEquals("Demo", importConnectionTarget(base))
        val auto = JsonObject(base + ("settings" to buildJsonObject { put("auto_server", true) }))
        assertNull(importConnectionTarget(auto))
        assertEquals("автовыбор · все источники", importConnectionTarget(JsonObject(auto + ("server_source" to JsonPrimitive("all")))))
    }
}
