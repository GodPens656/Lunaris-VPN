package dev.sever.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.follow.clash.core.PlatformHost
import com.follow.clash.core.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/** One instance per leased operation in its own non-exported VPN or probe process. */
internal class ConcordRuntime(private val context: Context, private val probeOnly: Boolean) : AutoCloseable {
    private var rpc: ConcordRpc? = null
    private var hostSet = false
    private var engineRequested = false
    private var tunnelRequested = false
    private val open = AtomicBoolean(true)
    private val home = File(context.cacheDir.canonicalFile, if (probeOnly) "concord-probe-v1" else "concord-vpn-v1")
    private val api: ConcordRpc get() = checkNotNull(rpc)

    companion object {
        // Concord's config.apply normally saves a replay header and immutable profile body.
        // Our UI owns the encrypted profile and never asks the core to replay plaintext.
        private fun remove(path: File) {
            if (path.canonicalFile == path.absoluteFile && path.isDirectory)
                path.listFiles()?.forEach(::remove)
            check(path.delete() || !path.exists())
        }
        private fun cleanProfile(home: File) {
            if (home.canonicalFile != home.absoluteFile) error("Недопустимый каталог Concord.")
            listOf("pending.yaml", "accepted.json", "accepted").forEach { remove(File(home, it)) }
        }
        fun cleanInterrupted(context: Context, probeOnly: Boolean) {
            val dir = File(context.cacheDir.canonicalFile, if (probeOnly) "concord-probe-v1" else "concord-vpn-v1")
            if (dir.isDirectory) cleanProfile(dir)
        }
    }

    private fun platform(service: VpnService): PlatformHost = object : PlatformHost {
        override fun protect(fd: Int): Boolean = runCatching { service.protect(fd) }.getOrDefault(false)
        override fun resolveUid(protocol: Int, source: String, target: String): Int {
            if (Build.VERSION.SDK_INT < 29) return -1
            fun address(raw: String): InetSocketAddress {
                val uri = URI("tcp://" + raw)
                require(uri.userInfo == null && uri.port in 1..65535)
                val literal = checkNotNull(uri.host).removePrefix("[").removeSuffix("]")
                return InetSocketAddress(InetAddresses.parseNumericAddress(literal), uri.port)
            }
            return runCatching {
                service.getSystemService(ConnectivityManager::class.java)
                    .getConnectionOwnerUid(protocol, address(source), address(target))
            }.getOrDefault(-1)
        }
        override fun resolvePackage(uid: Int): String =
            runCatching { service.packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty() }.getOrDefault("")
    }

    fun configure(config: JSONObject, probeUrl: String, service: VpnService?, memoryMiB: Int?) {
        check((service == null) == probeOnly && open.get())
        ConcordLibrary.load(context)
        val client = ConcordRpc().also { rpc = it }
        client.hello()
        if (service != null) {
            Mobile.setPlatformHost(platform(service))
            hostSet = true
        }
        check(home.canonicalFile == home.absoluteFile && (home.isDirectory || home.mkdirs()))
        cleanProfile(home)
        client.call("core.init", obj("home" to home.absolutePath, "sdkInt" to Build.VERSION.SDK_INT))
        // There is no passwordless control listener. Core control is through our in-process JNI
        // session; the ordinary mixed listener is intentionally unchanged (including probe auth).
        val doc = concordInput(config)
        val file = File(home, "pending.yaml")
        try {
            check(file.createNewFile())
            file.writeText(MihomoConfigEncoding.toYamlJson(doc.toString()))
            val whole = concordRequest(file.absolutePath, probeUrl, memoryMiB)
            val result = client.call("config.apply", obj("source" to obj("whole" to whole)))
            requireConcordProfileWarnings(doc, result.getJSONArray("warnings"))
        } finally { cleanProfile(home) }
        client.call("traffic.reset")
        engineRequested = true
        client.call("engine.start")
        healthy()
    }

    fun attach(descriptor: ParcelFileDescriptor, addresses: List<String>, dns: String) {
        check(!probeOnly && hostSet && open.get())
        // concord_adopt_fd takes ownership even on failure. Only the duplicate is transferred.
        val handle = Mobile.adoptFd(ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd())
        check(handle > 0) { "Concord не принял VPN-интерфейс." }
        tunnelRequested = true
        api.call("tun.start", obj("source" to obj("kind" to "inherited", "handle" to handle),
            "mtu" to 1500, "address" to JSONArray(addresses), "dns" to JSONArray(listOf(dns))))
        healthy()
    }

    fun healthy() {
        val state = api.snapshot("engine.state")
        check(state.getString("state") == "running" && (state.optJSONArray("faults")?.length() ?: 0) == 0) {
            "Concord сообщил об ошибке локального сервиса."
        }
    }

    fun dnsWorks(host: String): Boolean {
        val r = api.call("dns.query", obj("name" to host, "qtype" to "A"))
        val a = r.getJSONArray("answers")
        return r.getInt("rcode") == 0 && (0 until a.length()).any { a.getJSONObject(it).optInt("rtype") == 1 }
    }

    fun checkProxy(url: String): Boolean =
        api.call("delay.test", obj("proxy" to "proxy", "url" to url, "timeout" to 10000)).getInt("value") > 0

    fun totals(): Pair<Long, Long> {
        healthy()
        val traffic = api.snapshot("traffic.watch")
        return traffic.getLong("totalUp") to traffic.getLong("totalDown")
    }

    fun networkChanged(dns: List<String>) {
        if (!open.get()) return
        val params = obj("interfaceChanged" to true)
        if (dns.isNotEmpty()) params.put("dnsServers", JSONArray(dns))
        api.call("network.update", params, 4000)
    }

    override fun close() {
        if (!open.getAndSet(false)) return
        try {
            val client = rpc
            if (client != null && tunnelRequested) runCatching { client.call("tun.stop", timeout = 1200) }
            if (client != null && engineRequested) runCatching { client.call("engine.stop", timeout = 1200) }
        } finally {
            if (hostSet) runCatching { Mobile.setPlatformHost(null) }
            rpc?.close(); rpc = null
            runCatching { cleanProfile(home) }
        }
    }
}

/** Common config is generated by Rust, not accepted from a remote file. Verify the policy again
 * before exposing the ordinary listener; the control API is the in-process RPC, not TCP. */
internal fun concordInput(config: JSONObject): JSONObject {
    require(config.getString("bind-address") == "127.0.0.1" && !config.getBoolean("allow-lan"))
    require(config.getInt("mixed-port") in 1024..65535)
    return JSONObject(config.toString()).apply {
        remove("external-controller"); remove("secret")
        put("tun", obj("enable" to false))
    }
}
internal fun concordRequest(path: String, probeUrl: String, memoryMiB: Int?): JSONObject {
    require(memoryMiB == null || memoryMiB == 64 || memoryMiB == 128)
    return obj("path" to path, "selection" to JSONObject(),
        "options" to obj("testUrl" to probeUrl, "memoryLimit" to ((memoryMiB ?: 0) * 1024L * 1024L)),
        "host" to obj("externalController" to "", "secret" to ""))
}

/** Never expose the core's raw warning text, which may contain a server address or key. */
internal class ConcordProfileIncompatible(val safeMessage: String) : IllegalStateException(safeMessage)

/** The pinned core acknowledges even some ignored parameters as "info", including its
 * intentional WebSocket + TLS/REALITY downgrade. No warning about a demanded authentication
 * or encryption mode may result in a usable but weaker connection. Benign info stays allowed. */
internal fun requireConcordProfileWarnings(config: JSONObject, warnings: JSONArray) {
    val proxies = config.optJSONArray("proxies") ?: JSONArray()
    val enforced = mutableSetOf<String>()
    for (i in 0 until proxies.length()) {
        val proxy = proxies.getJSONObject(i)
        if (proxy.optJSONObject("reality-opts") != null) {
            enforced += setOf("reality-opts", "public-key", "short-id", "support-x25519mlkem768", "client-fingerprint")
        }
        val encryption = proxy.optString("encryption", "")
        if (encryption.isNotBlank() && encryption != "none") enforced += "encryption"
    }
    for (i in 0 until warnings.length()) {
        val warning = warnings.getJSONObject(i)
        val key = warning.optString("key", "")
        // Pinned lenient::Fields::ignore/note_skipped emit not_applied; note_unknown emits unknown_key.
        // Do not reject another informational code merely for mentioning a security field.
        val explicitlyDiscarded = warning.optString("code", "") in setOf("not_applied", "unknown_key")
        if (explicitlyDiscarded && enforced.any { field -> field in key.split('.') }) {
            throw ConcordProfileIncompatible("Concord не может полностью применить параметры шифрования или REALITY этого сервера. Выберите sing-box / Xray.")
        }
        if (warning.optString("level") == "warning")
            throw ConcordProfileIncompatible("Concord не поддерживает один из параметров этого сервера. Попробуйте другое ядро.")
    }
}
