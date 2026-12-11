package dev.sever.vpn

import android.app.Activity
import android.content.*
import android.net.VpnService
import android.os.*
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private interface NativeResult {
    fun success(value: Any?)
    fun error(code: String, message: String, details: Any?)
    fun notImplemented() = error("unknown", "Unknown native command", null)
}
private class NativeCall(val method: String, private val args: JSONObject) {
    @Suppress("UNCHECKED_CAST")
    fun <T> argument(key: String): T? = if (args.isNull(key)) null else args.opt(key) as? T
}

/** Only permission, protected storage and Binder IPC; VPN packets stay in :vpn. */
class NativeBridge(private val activity: Activity) {
    private val context: Context = activity.applicationContext
    private val vpnPrefs = context.getSharedPreferences("vpn_service", Context.MODE_PRIVATE)
    private var useMihomo = vpnPrefs.getBoolean("mihomo", false)
    private var service: Messenger? = null
    private var bound = false
    private val importLinks = java.util.ArrayDeque<String>()
    private val qwdttLogs = java.util.ArrayDeque<String>()
    private var snapshot: Map<String, Any?> = mapOf("status" to "disconnected")
    private val pendingSnapshots = mutableListOf<NativeResult>()
    private val pendingStops = mutableListOf<NativeResult>()
    private var permissionResult: NativeResult? = null
    private var pendingConfig: String? = null
    private var pendingProbe: String? = null
    private var pendingVerifyConnection = true
    private var pendingServerName: String? = null
    private val permissionRequest = VpnPermissionRequest<Intent>(
        prepare = {
            VpnService.prepare(activity)
        },
        requestPermission = { intent ->
            VpnPermissionActivity.launch(activity, intent) { granted -> onPermissionResult(granted) }
        },
        start = { startVpn() },
        finish = { code ->
            val result = permissionResult
            permissionResult = null
            pendingConfig = null
            pendingProbe = null
            pendingVerifyConnection = true
            pendingServerName = null
            if (code == null) result?.success(mapOf("status" to "connecting"))
            else result?.error(code, "VPN permission or start unavailable", null)
        },
    )
    private val handler = Handler(Looper.getMainLooper())
    private val vkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val proxyProbe = ProxyProbeBinding(context, handler)
    private var closed = false
    private val reply = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            if (message.what == QWDTT_LOG_MESSAGE) {
                message.data.getString("stage")?.let(::addQwdttLog)
                return
            }
            if (message.what != 10 && message.what != 11) return
            if (message.data.getBoolean("mihomo") != useMihomo) return
            snapshot = message.data.keySet().associateWith { message.data.get(it) }
            pendingSnapshots.toList().forEach { it.success(snapshot) }
            pendingSnapshots.clear()
            // A queued pre-stop snapshot is not an acknowledgement of STOP.
            if (message.what == 11 && snapshot["status"] == "disconnected") completeStops()
        }
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (name.className != vpnServiceClass().name) return
            service = Messenger(binder)
            requestSnapshot()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            if (name.className != vpnServiceClass().name) return
            service = null
            snapshot = when {
                pendingStops.isNotEmpty() -> mapOf("status" to "disconnected", "site_proxy_port" to 0)
                snapshot["status"] == "error" -> snapshot
                else -> mapOf("status" to "error", "error" to "VPN service process stopped", "site_proxy_port" to 0)
            }
            pendingSnapshots.toList().forEach { it.success(snapshot) }
            pendingSnapshots.clear()
            completeStops()
        }
    }

    init {
        VkAuthWebViewManager.setHostActivity(activity)
        bindVpnService()
        activity.intent?.let { acceptIntent(it) }
    }

    private fun vpnServiceClass() =
        if (useMihomo) MihomoVpnService::class.java else SeverVpnService::class.java

    private fun bindVpnService() {
        bound = context.bindService(Intent(context, vpnServiceClass()), connection, Context.BIND_AUTO_CREATE)
    }

    fun acceptIntent(intent: Intent) {
        val link = intent.dataString ?: return
        if (intent.action == Intent.ACTION_VIEW && link.startsWith("lunaris://", ignoreCase = true) && link.length <= 25000 && importLinks.size < 16) {
            importLinks.addLast(link)
            intent.data = null
        }
    }

    private fun onPermissionResult(granted: Boolean) { permissionRequest.onResult(granted) }

    fun close() {
        closed = true
        VkAuthWebViewManager.setHostActivity(null)
        vkScope.cancel()
        proxyProbe.close()
        permissionRequest.cancel("unavailable")
        VpnPermissionActivity.cancel()
        if (bound) context.unbindService(connection)
        bound = false
        service = null
        handler.removeCallbacksAndMessages(null)
        pendingSnapshots.forEach { it.error("unavailable", "Bridge closed", null) }
        pendingSnapshots.clear()
        pendingStops.forEach { it.error("unavailable", "Bridge closed", null) }
        pendingStops.clear()
        // The foreground :vpn service keeps running after the UI is destroyed.
    }

    /** Rust calls this on a worker; Android operations always run on main. */
    fun call(method: String, arguments: String): String {
        val future = CompletableFuture<String>()
        val result = object : NativeResult {
            override fun success(value: Any?) {
                val json = JSONObject()
                json.put("ok", if (value is Map<*, *>) JSONObject(value) else value ?: JSONObject.NULL)
                future.complete(json.toString())
            }
            override fun error(code: String, message: String, details: Any?) {
                val safe = when (code) {
                    "vault_unavailable" -> "Защищённое хранилище Android недоступно."
                    "permission_denied" -> "Разрешение VPN не выдано. Проверьте режим постоянной VPN другого клиента."
                    "stop_timeout" -> "VPN-служба не подтвердила отключение. Повторите попытку."
                    "update_download_unavailable" -> "Не удалось открыть браузер для скачивания обновления."
                    "proxy_probe_failed", "vk_auth_failed" -> message
                    else -> "Android VPN-служба недоступна. Повторите попытку."
                }
                future.complete(JSONObject().put("error", safe).toString())
            }
        }
        handler.post {
            try {
                if (closed) result.error("unavailable", "Bridge closed", null)
                else onNativeCall(NativeCall(method, JSONObject(arguments)), result)
            }
            catch (_: Exception) { result.error("unavailable", "Native bridge unavailable", null) }
        }
        val timeout = when (method) {
            "qwdtt_vk_login", "connect" -> 330L
            "proxy_probe_start" -> 140L
            else -> 120L
        }
        return try { future.get(timeout, TimeUnit.SECONDS) }
        catch (_: Exception) {
            if (method == "connect") handler.post { permissionRequest.cancel("permission_denied") }
            JSONObject().put("error", "Android VPN-служба не ответила вовремя.").toString()
        }
    }

    private fun requestSnapshot() {
        try {
            service?.send(Message.obtain(null, 1).apply { replyTo = reply })
        } catch (_: RemoteException) {
            snapshot = mapOf("status" to "error", "error" to "VPN IPC unavailable")
        }
    }

    private fun completeStops() {
        pendingStops.toList().forEach { it.success(snapshot) }
        pendingStops.clear()
    }

    private fun onNativeCall(call: NativeCall, result: NativeResult) {
        when (call.method) {
            "take_import_link" -> result.success(importLinks.pollFirst())
            "take_qwdtt_logs" -> {
                result.success(org.json.JSONArray(qwdttLogs))
                qwdttLogs.clear()
            }
            "qwdtt_vk_status" -> result.success(mapOf("logged_in" to VkAuthWebViewManager.hasVkSessionCookie()))
            "qwdtt_vk_logout" -> {
                VkAuthWebViewManager.clearVkAuthCookies()
                result.success(mapOf("logged_in" to false))
            }
            "qwdtt_vk_login" -> {
                vkScope.launch {
                    val outcome = VkAuthWebViewManager.loginOnly(activity)
                    handler.post {
                        outcome.fold(
                            onSuccess = { result.success(mapOf("logged_in" to true)) },
                            onFailure = { error ->
                                result.error("vk_auth_failed", error.message ?: "Не удалось войти в аккаунт VK.", null)
                            },
                        )
                    }
                }
            }
            "vault_encrypt", "vault_decrypt" -> {
                try {
                    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    val alias = "sever.storage.v2"
                    var key = store.getKey(alias, null) as? SecretKey
                    if (key == null) {
                        if (call.method == "vault_decrypt") throw IllegalStateException()
                        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256).build())
                        key = generator.generateKey()
                    }
                    val bytes = Base64.decode(call.argument<String>("data"), Base64.DEFAULT)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    val output = if (call.method == "vault_encrypt") {
                        cipher.init(Cipher.ENCRYPT_MODE, key)
                        cipher.updateAAD("SEVER2".toByteArray())
                        cipher.iv + cipher.doFinal(bytes)
                    } else {
                        if (bytes.size < 28) throw IllegalStateException()
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                        cipher.updateAAD("SEVER2".toByteArray())
                        cipher.doFinal(bytes.copyOfRange(12, bytes.size))
                    }
                    result.success(Base64.encodeToString(output, Base64.NO_WRAP))
                } catch (_: Exception) { result.error("vault_unavailable", "Protected storage unavailable", null) }
            }
            "open_update_url" -> {
                val url = call.argument<String>("url") ?: ""
                val uri = android.net.Uri.parse(url)
                if (!url.startsWith("https://github.com/GodPens656/Lunaris-VPN/releases/download/") ||
                    uri.scheme != "https" || uri.host != "github.com" || uri.port != -1 ||
                    uri.userInfo != null || uri.query != null || uri.fragment != null ||
                    uri.pathSegments.size != 6 || url.any { it.isWhitespace() || it.isISOControl() }) {
                    result.error("update_download_unavailable", "Invalid release URL", null)
                    return
                }
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    })
                    result.success(null)
                } catch (_: Exception) {
                    result.error("update_download_unavailable", "Browser unavailable", null)
                }
            }
            "snapshot" -> {
                pendingSnapshots.add(result)
                requestSnapshot()
                handler.postDelayed({
                    if (pendingSnapshots.remove(result)) {
                        result.success(if (snapshot["status"] == "error") snapshot
                            else mapOf("status" to "error", "error" to "VPN service did not respond"))
                    }
                }, 5000)
            }
            "proxy_probe_start" -> {
                val id = call.argument<String>("id")
                val config = call.argument<String>("config")
                val url = call.argument<String>("probe_url")
                val mihomo = call.argument<Boolean>("mihomo") == true
                val qwdtt = call.argument<Boolean>("qwdtt") == true
                if (id == null || config == null || url == null) {
                    result.error("unavailable", "Invalid proxy probe configuration", null)
                    return
                }
                if (qwdtt && needsQwdttVkCreds(config)) {
                    vkScope.launch {
                        val prepared = runCatching { prepareQwdttVkCreds(config, allowVisible = false) }
                        handler.post {
                            if (closed) {
                                result.error("unavailable", "Bridge closed", null)
                                return@post
                            }
                            prepared.fold(
                                onSuccess = { nextConfig ->
                                    proxyProbe.start(id, nextConfig, url, mihomo, true) { error ->
                                        if (error == null) result.success(null)
                                        else result.error("proxy_probe_failed", error, null)
                                    }
                                },
                                onFailure = { error ->
                                    result.error("proxy_probe_failed", error.message ?: "Требуется вход в аккаунт VK.", null)
                                },
                            )
                        }
                    }
                    return
                }
                proxyProbe.start(id, config, url, mihomo, qwdtt) { error ->
                    if (error == null) result.success(null)
                    else result.error("proxy_probe_failed", error, null)
                }
            }
            "proxy_probe_stop" -> {
                call.argument<String>("id")?.let(proxyProbe::stop)
                result.success(null)
            }
            "connect" -> {
                val config = call.argument<String>("config")
                val probe = call.argument<String>("probe_url")
                if (config == null || probe == null || config.length > 262144 || permissionResult != null) {
                    result.error("unavailable", "VPN start is unavailable", null)
                    return
                }
                val verifyConnection = call.argument<Boolean>("verify_connection") ?: true
                val serverName = call.argument<String>("server_name")
                if (needsQwdttVkCreds(config)) {
                    addQwdttLog("qWDTT: получаем параметры звонка через аккаунт VK.")
                    permissionResult = result
                    vkScope.launch {
                        val prepared = runCatching { prepareQwdttVkCreds(config, allowVisible = true) }
                        handler.post {
                            if (closed || permissionResult !== result) return@post
                            prepared.fold(
                                onSuccess = { nextConfig ->
                                    addQwdttLog("qWDTT: параметры VK получены. Запускаем VPN-службу.")
                                    pendingConfig = nextConfig
                                    pendingProbe = probe
                                    pendingVerifyConnection = verifyConnection
                                    pendingServerName = serverName
                                    permissionRequest.begin()
                                },
                                onFailure = { error ->
                                    permissionResult = null
                                    result.error("vk_auth_failed", error.message ?: "Не удалось войти в аккаунт VK.", null)
                                },
                            )
                        }
                    }
                    return
                }
                if (JSONObject(config).has("sever_qwdtt")) {
                    addQwdttLog("qWDTT: запускаем VPN-службу с анонимным входом в звонок VK.")
                }
                pendingConfig = config
                pendingProbe = probe
                pendingVerifyConnection = verifyConnection
                pendingServerName = serverName
                permissionResult = result
                permissionRequest.begin()
            }
            "disconnect" -> {
                permissionRequest.cancel()
                if (service == null) {
                    result.error("unavailable", "VPN service is not bound; retry stop", null)
                    return
                }
                pendingStops.add(result)
                try {
                    service!!.send(Message.obtain(null, 2).apply { replyTo = reply })
                    handler.postDelayed({
                        if (pendingStops.remove(result)) result.error("stop_timeout", "VPN stop did not complete", null)
                    }, 35000)
                } catch (_: RemoteException) {
                    pendingStops.remove(result)
                    result.error("unavailable", "VPN stop failed", null)
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun addQwdttLog(stage: String) {
        if (qwdttLogs.size == 300) qwdttLogs.removeFirst()
        qwdttLogs.addLast(stage)
    }

    private fun startVpn() {
        val current = activity
        if (Build.VERSION.SDK_INT >= 33 &&
            current.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            current.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 43103)
        }
        val mihomo = JSONObject(checkNotNull(pendingConfig)).has("sever_mihomo")
        if (useMihomo != mihomo) {
            if (bound) context.unbindService(connection)
            service = null
            useMihomo = mihomo
            bindVpnService()
        }
        val intent = Intent(context, vpnServiceClass()).apply {
            action = "CONNECT"
            putExtra("config", pendingConfig)
            putExtra("probe", pendingProbe)
            putExtra("verify_connection", pendingVerifyConnection)
            putExtra("server_name", pendingServerName)
        }
        context.startForegroundService(intent)
        vpnPrefs.edit().putBoolean("mihomo", useMihomo).apply()
    }

    private fun needsQwdttVkCreds(configJson: String): Boolean {
        val doc = runCatching { JSONObject(configJson) }.getOrNull() ?: return false
        val single = doc.optJSONObject("sever_qwdtt")
        if (single?.optString("vk_auth_mode") == "account") return true
        val sidecars = doc.optJSONArray("sever_probe_sidecars") ?: return false
        for (index in 0 until sidecars.length()) {
            val item = sidecars.optJSONObject(index) ?: continue
            if (item.optBoolean("qwdtt") && item.optJSONObject("config")?.optString("vk_auth_mode") == "account") {
                return true
            }
        }
        return false
    }

    private suspend fun prepareQwdttVkCreds(configJson: String, allowVisible: Boolean): String {
        val doc = JSONObject(configJson)
        val targets = mutableListOf<JSONObject>()
        doc.optJSONObject("sever_qwdtt")?.takeIf { it.optString("vk_auth_mode") == "account" }?.let(targets::add)
        doc.optJSONArray("sever_probe_sidecars")?.let { sidecars ->
            for (index in 0 until sidecars.length()) {
                val item = sidecars.optJSONObject(index) ?: continue
                if (item.optBoolean("qwdtt")) {
                    item.optJSONObject("config")?.takeIf { it.optString("vk_auth_mode") == "account" }?.let(targets::add)
                }
            }
        }
        if (targets.isEmpty()) return configJson
        val allHashes = linkedSetOf<String>()
        targets.forEach { cfg ->
            val hashes = cfg.optJSONArray("hashes") ?: return@forEach
            for (i in 0 until hashes.length()) {
                val value = hashes.optString(i).trim()
                if (value.isNotEmpty()) allHashes.add(value)
            }
        }
        val creds = VkAuthWebViewManager.authenticateAll(activity, allHashes.toList(), allowVisible)
        val file = VkAuthWebViewManager.writeCredsFile(context, creds)
        targets.forEach { it.put("vk_creds_file", file.absolutePath) }
        return doc.toString()
    }

}
