package dev.sever.vpn

import com.follow.clash.core.FrameReceiver
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Offline only: these use the real request/session/config implementation, never native VPN,
 * device configuration, a profile, or the user's network. */
class ConcordContractTest {
    private class Peer(val answer: (JSONObject) -> JSONObject?) {
        lateinit var receiver: FrameReceiver
        val frames = mutableListOf<JSONObject>()
        val released = AtomicInteger()
        val rpc = ConcordRpc(open = { receiver = it; 7L }, send = { handle, bytes ->
            assertEquals(7L, handle)
            val frame = JSONObject(bytes.decodeToString())
            synchronized(frames) { frames += frame }
            if (frame.has("id")) {
                val result = answer(frame)
                if (result != null)
                    receiver.onFrame(obj("id" to frame.getLong("id"), "result" to result).toString().encodeToByteArray())
            }
            true
        }, release = { assertEquals(7L, it); released.incrementAndGet() })
    }

    private fun hello(os: String = "android", protect: Boolean = true) = obj("protocol" to 1,
        "server" to obj("implementation" to "concord"),
        "platform" to obj("os" to os, "capabilities" to JSONArray(listOf("tun.inherited") +
            if (protect) listOf("host.protect") else emptyList<String>())),
        "limits" to obj("maxMessage" to 1_000_000))

    @Test fun negotiatesThePinnedMobileProtocol() {
        val p = Peer { hello() }
        p.rpc.use { it.hello() }
        assertEquals(1, p.released.get())
        val f = p.frames.single()
        assertEquals("core.hello", f.getString("method"))
        assertEquals(1, f.getJSONObject("params").getJSONObject("protocol").getInt("min"))
        assertEquals(1, f.getJSONObject("params").getJSONObject("protocol").getInt("max"))
    }
    @Test fun mismatchedHostOrMissingSocketProtectionRejected() {
        for (invalid in listOf(hello("windows"), hello(protect = false))) {
            val p = Peer { invalid }
            p.rpc.use { assertThrows(IllegalStateException::class.java) { it.hello() } }
        }
    }
    @Test fun snapshotUsesZeroCreditAndCancelsExactlyTheOpenedRequest() {
        val p = Peer { obj("sub" to 9, "snapshot" to obj("totalUp" to 17, "totalDown" to 23)) }
        p.rpc.use {
            assertEquals(17, it.snapshot("traffic.watch").getInt("totalUp"))
            assertEquals(0, p.frames[0].getJSONObject("params").getInt("credit"))
            assertEquals("\$/cancel",p.frames[1].getString("method"))
            assertEquals(p.frames[0].getLong("id"),p.frames[1].getJSONObject("params").getLong("id"))
        }
    }
    @Test fun timeoutCancelsRequestAndLateReplyCannotSatisfyNextRequest() {
        val p = Peer { if (it.getString("method") == "timely") obj("result" to 2) else null }
        p.rpc.use {
            assertThrows(TimeoutException::class.java) { it.call("late", timeout = 20) }
            val id = p.frames.first().getLong("id")
            assertEquals("\$/cancel",p.frames[1].getString("method"))
            assertTrue(p.receiver.onFrame(obj("id" to id, "result" to obj("result" to 99)).toString().encodeToByteArray()))
            assertEquals(2, it.call("timely").getInt("result"))
        }
    }
    @Test fun remoteCloseWakesPendingCallAndAlwaysReleasesExactlyOnce() {
        val waiting = CountDownLatch(1)
        val p = Peer { waiting.countDown(); null }
        val call = CompletableFuture.runAsync { p.rpc.call("engine.start",timeout=10_000) }
        assertTrue(waiting.await(2, TimeUnit.SECONDS))
        p.receiver.onClosed()
        assertThrows(java.util.concurrent.ExecutionException::class.java) { call.get(1,TimeUnit.SECONDS) }
        assertFalse(p.receiver.onFrame(byteArrayOf()))
        p.rpc.close(); p.rpc.close()
        assertEquals(1,p.released.get())
    }
    @Test fun malformedWireFailsWithoutExposingNativeMessage() {
        val p=Peer { null }
        p.rpc.use {
            assertFalse(p.receiver.onFrame("not-json".encodeToByteArray()))
            assertFalse(p.receiver.onFrame(ByteArray(2*1024*1024+1)))
        }
    }
    @Test fun configUsesLoopbackOnlyRemovesControlSecretAndDisablesAutomaticTun() {
        val original = obj("mixed-port" to 10808, "bind-address" to "127.0.0.1", "allow-lan" to false,
            "external-controller" to "127.0.0.1:8080", "secret" to "test-only",
            "tun" to obj("enable" to true), "authentication" to JSONArray(listOf("local:fixture")))
        val clean=concordInput(original)
        assertFalse(clean.has("external-controller")); assertFalse(clean.has("secret"))
        assertFalse(clean.getJSONObject("tun").getBoolean("enable"))
        assertEquals("local:fixture",clean.getJSONArray("authentication").getString(0))
        assertTrue(original.has("secret"))
        for ((key,value) in listOf("allow-lan" to true,"bind-address" to "0.0.0.0", "mixed-port" to 0))
            assertThrows(IllegalArgumentException::class.java) { concordInput(JSONObject(original.toString()).put(key,value)) }
    }
    @Test fun choosesDedicatedCoreProcessAndNoCrossEngineFallback() {
        assertEquals("sing-box", coreProcessId(JSONObject()))
        assertEquals("mihomo", coreProcessId(obj("sever_mihomo" to JSONObject())))
        assertEquals("concord", coreProcessId(obj("sever_concord" to JSONObject())))
        assertThrows(IllegalArgumentException::class.java) {
            coreProcessId(obj("sever_mihomo" to JSONObject(),"sever_concord" to JSONObject()))
        }
    }
    @Test fun disablesExternalControllerAndResetsOrAppliesExactMemoryLimit() {
        for (m in listOf(null,64,128)) {
            val cmd = concordRequest("/private/fixture", "https://example.invalid/", m)
            assertEquals("", cmd.getJSONObject("host").getString("externalController"))
            assertEquals((m ?: 0)*1024L*1024L,cmd.getJSONObject("options").getLong("memoryLimit"))
        }
        assertThrows(IllegalArgumentException::class.java) { concordRequest("/private/fixture","",12) }
    }
    @Test fun realityAndVlessEncryptionPreservedByConcordInputAndYamlEncoding() {
        val encrypted = "mlkem768x25519plus.native.0rtt.synthetic-fixture-key"
        val proxy = obj("name" to "proxy", "type" to "vless", "tls" to true,
            "servername" to "example.invalid", "client-fingerprint" to "chrome",
            "flow" to "xtls-rprx-vision", "encryption" to encrypted,
            "reality-opts" to obj("public-key" to "A".repeat(43), "short-id" to "0123abcd",
                "support-x25519mlkem768" to true))
        val raw = obj("mixed-port" to 10808, "bind-address" to "127.0.0.1", "allow-lan" to false,
            "proxies" to JSONArray(listOf(proxy)))
        val file = JSONObject(MihomoConfigEncoding.toYamlJson(concordInput(raw).toString()))
        assertEquals(proxy.toString(), file.getJSONArray("proxies").getJSONObject(0).toString())
    }

    /** Exercise the native profile boundary used by both prepare/probe and real VPN start.
     * The optional Xray fallback path is kept in the canonical profile, not passed as an
     * unsupported native security option. No production key, endpoint, or VLESS share here. */
    @Test fun firefoxTcpRealityWithoutVisionRetainsBothPublicKeysAndShortId() {
        fun publicFixture(offset: Int) = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32) { (it + offset).toByte() })
        val vlessKey = publicFixture(13)
        val realityKey = publicFixture(39)
        assertEquals(43, vlessKey.length)
        val proxy = obj("name" to "proxy", "type" to "vless", "server" to "origin.example.invalid",
            "port" to 10443, "uuid" to "00000000-0000-4000-8000-000000000001", "tls" to true,
            "servername" to "front.example.invalid", "client-fingerprint" to "firefox",
            "encryption" to "mlkem768x25519plus.native.0rtt.$vlessKey",
            "reality-opts" to obj("public-key" to realityKey, "short-id" to "a1",
                "support-x25519mlkem768" to true))
        val source = obj("mixed-port" to 10808, "bind-address" to "127.0.0.1", "allow-lan" to false,
            "proxies" to JSONArray(listOf(proxy)))
        val native = JSONObject(MihomoConfigEncoding.toYamlJson(concordInput(source).toString()))
            .getJSONArray("proxies").getJSONObject(0)
        assertEquals("origin.example.invalid", native.getString("server"))
        assertEquals("front.example.invalid", native.getString("servername"))
        assertEquals("firefox", native.getString("client-fingerprint"))
        assertEquals("mlkem768x25519plus.native.0rtt.$vlessKey", native.getString("encryption"))
        assertFalse(native.has("flow"))
        assertFalse(native.optBoolean("skip-cert-verify", false))
        val auth = native.getJSONObject("reality-opts")
        assertEquals(realityKey, auth.getString("public-key"))
        assertEquals("a1", auth.getString("short-id"))
        assertTrue(auth.getBoolean("support-x25519mlkem768"))
    }

    @Test fun knownConcordSecurityDowngradeCodesAreRejectedButBenignInfoIsNot() {
        val real = obj("name" to "proxy", "type" to "vless", "tls" to true,
            "encryption" to "mlkem768x25519plus.native.0rtt.synthetic-fixture-key",
            "reality-opts" to obj("public-key" to "A".repeat(43), "short-id" to "ab"))
        val profile = obj("proxies" to JSONArray(listOf(real)))
        val privateFixture = "fixture-secret-value"
        fun notes(code: String, key: String, level: String = "info") =
            JSONArray(listOf(obj("code" to code, "key" to key, "level" to level,
                "message" to "Do not leak: $privateFixture")))
        for ((code,key) in listOf("not_applied" to "reality-opts", "unknown_key" to "reality-opts.short-id",
                "not_applied" to "encryption", "unknown_key" to "client-fingerprint")) {
            val result = assertThrows(ConcordProfileIncompatible::class.java) {
                requireConcordProfileWarnings(profile, notes(code, key))
            }
            assertFalse(result.safeMessage.contains(privateFixture))
        }
        // A benign alias/deprecation or unrelated info is not a security refusal.
        requireConcordProfileWarnings(profile, notes("deprecated", "client-fingerprint"))
        requireConcordProfileWarnings(profile, notes("unknown_key", "some-other-key"))
        requireConcordProfileWarnings(obj("proxies" to JSONArray(listOf(obj("type" to "vless",
            "encryption" to "none")))), notes("not_applied", "encryption"))
        assertThrows(ConcordProfileIncompatible::class.java) {
            requireConcordProfileWarnings(profile, notes("unsupported_option", "transport", "warning"))
        }
    }

}
