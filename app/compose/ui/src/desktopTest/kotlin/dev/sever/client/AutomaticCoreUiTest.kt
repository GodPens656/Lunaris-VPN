package dev.sever.client

import kotlinx.serialization.json.*
import kotlin.test.*

class AutomaticCoreUiTest {
    @Test fun stageAndRecipeAreOnlyDisplayedForCurrentConnectionAndProfile() {
        val recipe = buildJsonObject {
            put("profile_key", "p1"); put("core", "sing-box"); put("fragment", true); put("mux", "xray"); put("validated", true)
        }
        val state = buildJsonObject {
            put("selected", "p1"); put("status", "connecting"); put("core_selecting", true)
            put("automatic_core_stage", "Проверяем Xray с MUX…"); put("automatic_core_config", recipe)
        }
        assertEquals("Проверяем Xray с MUX…", state.automaticCoreStage())
        assertEquals("Подобранный вариант: sing-box / Xray · фрагментация + MUX.Cool", state.automaticCoreRecipe())
        val saved = JsonObject(recipe + ("validated" to JsonPrimitive(false)))
        assertTrue(JsonObject(state + ("automatic_core_config" to saved)).automaticCoreRecipe()!!.startsWith("Сохранённый вариант"))
        assertNull(JsonObject(state + ("selected" to JsonPrimitive("p2"))).automaticCoreRecipe())
        assertNull(JsonObject(state + ("status" to JsonPrimitive("error"))).automaticCoreStage())
        assertNull(JsonObject(state + ("core_selecting" to JsonPrimitive(false))).automaticCoreStage())
        assertEquals("Проверяем Xray с MUX…", liteConnectionPresentation(true, false, "connecting", true, true, false,
            null, state.automaticCoreStage()).caption)
        val failed = liteConnectionPresentation(true, false, "error", true, true, false, "all_cores_failed", state.automaticCoreStage())
        assertTrue(failed.failure); assertEquals("Ни один способ не сработал. Выберите другой сервер.", failed.caption)
    }

    @Test fun encryptedVlessDisclosureRequiresSelectedCapabilityAndConfirmedRuntime() {
        val selected = buildJsonObject {
            put("key", "p1"); put("protocol", "vless"); put("vless_encryption", true)
        }
        val state = buildJsonObject {
            put("selected", "p1"); put("status", "disconnected"); put("planned_core", "sing-box")
            put("profiles", buildJsonArray { add(selected) })
        }
        val plan = encryptedVlessDisclosure(state, "sing-box-only")!!
        assertTrue(plan.contains("при подключении")); assertTrue(plan.contains("сохраняется"))
        assertNull(encryptedVlessDisclosure(JsonObject(state - "planned_core"), "sing-box-only"))
        assertNull(encryptedVlessDisclosure(state, "concord"))
        val active = JsonObject(state + mapOf("status" to JsonPrimitive("connected"), "active" to JsonPrimitive("p1"),
            "effective_core" to JsonPrimitive("sing-box")))
        assertTrue(encryptedVlessDisclosure(active, "sing-box-only")!!.contains("сейчас соединение"))
        assertFalse(encryptedVlessDisclosure(JsonObject(active + ("active" to JsonPrimitive("p2"))), "sing-box-only")!!.contains("сейчас"))
        assertNull(encryptedVlessDisclosure(JsonObject(active + ("selected" to JsonPrimitive("p2"))), "sing-box-only"))
        val noEncryption = JsonObject(selected + ("vless_encryption" to JsonPrimitive(false)))
        assertNull(encryptedVlessDisclosure(JsonObject(state + ("profiles" to JsonArray(listOf(noEncryption)))), "sing-box-only"))
    }

    @Test fun concordSpiderXNoteOnlyAppliesToFlaggedSelectedProfileAndRelevantCore() {
        val profile = buildJsonObject {
            put("key", "p1"); put("protocol", "vless"); put("concord_spiderx_hint", true)
            put("spx", "/private-test-path")
        }
        val state = buildJsonObject {
            put("selected", "p1"); put("status", "disconnected")
            put("profiles", buildJsonArray { add(profile) })
        }
        assertEquals(CONCORD_SPIDERX_HINT, concordSpiderXDisclosure(state, "concord"))
        assertFalse(concordSpiderXDisclosure(state, "concord")!!.contains("private-test-path"))
        assertNull(concordSpiderXDisclosure(state, "mihomo"))
        assertNull(concordSpiderXDisclosure(state, "auto"))
        fun with(vararg fields: Pair<String, JsonElement>) = JsonObject(state + mapOf(*fields))
        val recipe = buildJsonObject { put("profile_key", "p1"); put("core", "concord") }
        assertEquals(CONCORD_SPIDERX_HINT, concordSpiderXDisclosure(with("automatic_core_config" to recipe), "auto"))
        assertNull(concordSpiderXDisclosure(with("automatic_core_config" to JsonObject(recipe +
            ("profile_key" to JsonPrimitive("p2")))), "auto"))
        val active = with("status" to JsonPrimitive("connected"), "active" to JsonPrimitive("p1"),
            "effective_core" to JsonPrimitive("concord"))
        assertEquals(CONCORD_SPIDERX_HINT, concordSpiderXDisclosure(active, "auto"))
        assertNull(concordSpiderXDisclosure(JsonObject(active + ("active" to JsonPrimitive("p2"))), "auto"))
        assertNull(concordSpiderXDisclosure(with("selected" to JsonPrimitive("p2")), "concord"))
        assertNull(concordSpiderXDisclosure(with("profiles" to JsonArray(listOf(JsonObject(profile -
            "concord_spiderx_hint")))), "concord"))
    }

    @Test fun unknownAndMissingVersionsAreNeverPaintedCurrent() {
        fun row(status: String, current: String?, latest: String?) = buildJsonObject {
            put("results", buildJsonArray { add(buildJsonObject {
                put("key", "concord"); put("name", "Concord"); put("status", status)
                put("current", current?.let(::JsonPrimitive) ?: JsonNull); put("latest", latest?.let(::JsonPrimitive) ?: JsonNull)
            }) })
        }.coreVersionRows().single()
        assertEquals(CoreVersionStatus.Unknown, row("current", null, "0.1.1").status)
        assertEquals(CoreVersionStatus.Unknown, row("current", "0.1.1", null).status)
        assertEquals(CoreVersionStatus.Unknown, row("unknown", "0.1.1", "0.1.1").status)
        assertEquals(CoreVersionStatus.Error, row("error", "0.1.1", "0.1.1").status)
        assertEquals(CoreVersionStatus.Missing, row("not_installed", null, "0.1.1").status)
        assertNull(row("not_installed", "0.1.1", "0.1.1").current)
        assertEquals(CoreVersionStatus.Current, row("current", "0.1.1", "0.1.1").status)
    }
}
