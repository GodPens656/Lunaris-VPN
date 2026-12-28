package dev.sever.vpn

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Only synthetic localhost profiles. No Android device, subscriptions, sockets or native runtime. */
class AndroidCoreRouteTest {
    private fun array(vararg items: JSONObject) = JSONArray(items.toList())
    private fun native(fragment: Boolean = false, mux: Boolean = false): JSONObject {
        val remote = obj("tag" to "proxy", "type" to "vless", "server" to "192.0.2.1",
            "server_port" to 443, "tls" to obj("enabled" to true, "server_name" to "example.invalid"))
        if (fragment) remote.getJSONObject("tls").put("record_fragment",true)
        if (mux) remote.put("multiplex", obj("enabled" to true,"protocol" to "smux"))
        return obj("outbounds" to array(remote))
    }
    private fun bridge(fragment: Boolean = false, mux: Boolean = false): JSONObject {
        val stream = obj("network" to "tcp", "security" to "tls",
            "tlsSettings" to obj("serverName" to "example.invalid", "allowInsecure" to false))
        if (fragment) stream.put("finalmask", obj("tcp" to array(obj("type" to "fragment",
            "settings" to obj("packets" to "tlshello", "length" to "10-30", "delay" to "2-8")))))
        val remote = obj("tag" to "proxy", "protocol" to "vless", "streamSettings" to stream)
        if (mux) remote.put("mux", obj("enabled" to true, "concurrency" to 8, "xudpConcurrency" to -1,
            "xudpProxyUDP443" to "skip"))
        val local = obj("tag" to "proxy", "type" to "socks", "server" to "127.0.0.1",
            "server_port" to 0, "inet4_bind_address" to "127.0.0.1", "version" to "5", "username" to "sever",
            "password" to "synthetic-password")
        val inbound = obj("tag" to "sever-sidecar", "protocol" to "socks", "listen" to "127.0.0.1", "port" to 0,
            "settings" to obj("auth" to "password", "accounts" to array(obj("user" to "sever", "pass" to "synthetic-password"))))
        return obj("outbounds" to array(local), "sever_xray" to obj("inbounds" to array(inbound), "outbounds" to array(remote)))
    }

    @Test fun singBoxBaselineAndOnlyOneOptionalFeatureRemainNativeAndUntouched() {
        for ((fragment,mux) in listOf(false to false,true to false,false to true)) {
            val doc = native(fragment,mux)
            val snapshot = doc.toString()
            assertEquals(AndroidCoreRoute.NATIVE,androidCoreRoute(doc))
            assertEquals("sing-box", coreProcessId(doc))
            assertNull(bindXrayLoopback(doc, 25001))
            assertEquals(snapshot,doc.toString())
        }
    }

    @Test fun xrayBaselineFragmentAndMuxReallyRunTheXraySidecar() {
        for ((fragment,mux) in listOf(false to false,true to false,false to true)) {
            val separate = bridge(fragment,mux)
            val original = separate.getJSONObject("sever_xray").getJSONArray("outbounds").toString()
            assertEquals(AndroidCoreRoute.XRAY, androidCoreRoute(separate))
            assertEquals("sing-box", coreProcessId(separate))
            val config = checkNotNull(bindXrayLoopback(separate, 25002))
            assertEquals(original, config.getJSONArray("outbounds").toString())
            assertEquals(25002, config.getJSONArray("inbounds").getJSONObject(0).getInt("port"))
            assertEquals(25002, separate.getJSONArray("outbounds").getJSONObject(0).getInt("server_port"))
            assertFalse(separate.has("sever_xray"))
            val outbound = config.getJSONArray("outbounds").getJSONObject(0)
            assertEquals(fragment, outbound.getJSONObject("streamSettings").has("finalmask"))
            assertEquals(mux, outbound.has("mux"))
        }
    }

    @Test fun invalidXrayMarkerCannotSilentlyUseNativeSingBox() {
        val doc = native().put("sever_xray","bad")
        assertThrows(org.json.JSONException::class.java) { coreProcessId(doc) }
        assertThrows(org.json.JSONException::class.java) { bindXrayLoopback(doc,25003) }
        val invalid = bridge()
        invalid.getJSONObject("sever_xray").getJSONArray("inbounds").getJSONObject(0).put("listen","0.0.0.0")
        assertThrows(IllegalStateException::class.java) { bindXrayLoopback(invalid,25003) }
        assertTrue(invalid.has("sever_xray")) // Did not half-consume a failed candidate.
    }

    @Test fun localhostAndMatchingAuthenticationAreRequired() {
        val incorrectAuth = bridge()
        incorrectAuth.getJSONArray("outbounds").getJSONObject(0).put("password","different")
        assertThrows(IllegalStateException::class.java) { bindXrayLoopback(incorrectAuth,25004) }
        val unrelatedOutbound = bridge()
        unrelatedOutbound.getJSONObject("sever_xray").getJSONArray("outbounds").getJSONObject(0).put("protocol","direct")
        assertThrows(IllegalStateException::class.java) { bindXrayLoopback(unrelatedOutbound,25004) }
    }

    @Test fun noMultipleConflictingCandidateMarkersOrBatchFallThrough() {
        for (marker in listOf("sever_concord","sever_qwdtt","sever_mihomo")) {
            val doc = bridge().put(marker,JSONObject())
            assertThrows(IllegalArgumentException::class.java) { androidCoreRoute(doc) }
        }
        val batch = JSONObject().put("sever_probe_sidecars",JSONArray())
        assertEquals(AndroidCoreRoute.BATCH, androidCoreRoute(batch))
        assertNull(bindXrayLoopback(batch,25005))
        assertThrows(IllegalArgumentException::class.java) {
            androidCoreRoute(bridge().put("sever_probe_sidecars",JSONArray()))
        }
        assertEquals(AndroidCoreRoute.MIHOMO,androidCoreRoute(obj("sever_mihomo" to JSONObject())))
        assertEquals(AndroidCoreRoute.CONCORD,androidCoreRoute(obj("sever_concord" to JSONObject())))
        assertEquals(AndroidCoreRoute.QWDTT,androidCoreRoute(obj("sever_qwdtt" to JSONObject())))
    }
    @Test fun encryptedVlessRealityKeepsExactRemoteAuthenticationAndNeverSwitchesToNative() {
        val doc = bridge()
        val remote = doc.getJSONObject("sever_xray").getJSONArray("outbounds").getJSONObject(0)
        val encryption = "mlkem768x25519plus.native.0rtt.synthetic-fixture-key"
        remote.put("settings", obj("vnext" to array(obj("address" to "192.0.2.1", "port" to 443,
            "users" to array(obj("id" to "11111111-1111-4111-8111-111111111111", "encryption" to encryption,
                "flow" to "xtls-rprx-vision"))))))
        val stream = remote.getJSONObject("streamSettings")
        stream.put("security", "reality")
        stream.remove("tlsSettings")
        stream.put("realitySettings", obj("serverName" to "example.invalid", "fingerprint" to "chrome",
            "publicKey" to "q".repeat(43), "shortId" to "0123abcd", "spiderX" to "/path/fixture",
            "mldsa65Verify" to "fixture-signature-key"))
        val orig = remote.toString()
        assertEquals(AndroidCoreRoute.XRAY, androidCoreRoute(doc))
        val xray = checkNotNull(bindXrayLoopback(doc, 25006))
        val handedOff = xray.getJSONArray("outbounds").getJSONObject(0)
        assertEquals(orig, handedOff.toString())
        assertEquals(encryption, handedOff.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0).getString("encryption"))
        assertEquals("reality", handedOff.getJSONObject("streamSettings").getString("security"))
        assertEquals("socks", doc.getJSONArray("outbounds").getJSONObject(0).getString("type"))
    }

}
