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
class NativeBridge(owner: Context) {
    // The JNI engine may already be running when the launcher or Quick Settings opens.
    // Keep the shared connection/Binder in the app process, never an Activity strongly.
    private var screen: java.lang.ref.WeakReference<Activity>? = null
    private val activity: Activity? get() = screen?.get()?.takeUnless { it.isDestroyed || it.isFinishing }

    fun attachActivity(value: Activity) {
        screen = java.lang.ref.WeakReference(value)
        VkAuthWebViewManager.setHostActivity(value)
        value.intent?.let(::acceptIntent)
    }

    fun detachActivity(value: Activity) {
        if (screen?.get() === value) {
            screen = null
            VkAuthWebViewManager.setHostActivity(null)
        }
    }

    private companion object {
        val guardStatus = MobileGuardStatus()
        val connectionAttempt = MobileConnectionAttempt()
    }
    private val context: Context = owner.applicationContext
    private val vpnPrefs = context.getSharedPreferences("vpn_service", Context.MODE_PRIVATE)
    private var vpnCore = vpnPrefs.getString("core", null)?.takeIf { it in setOf("concord", "mihomo", "sing-box") }
        ?: if (vpnPrefs.getBoolean("mihomo", false)) "mihomo" else "sing-box"
    private val tileBindingLoss = mutableSetOf<() -> Unit>()
    fun addTileBindingLoss(listener: () -> Unit) { tileBindingLoss.add(listener) }
    fun removeTileBindingLoss(listener: () -> Unit) { tileBindingLoss.remove(listener) }
    private fun invalidateTileBinding() { tileBindingLoss.toList().forEach { it() } }
    private var service: Messenger? = null
    private var connection: VpnBinding? = null
    private var reply: Messenger? = null
    private val importLinks = java.util.ArrayDeque<String>()
    private val qwdttLogs = java.util.ArrayDeque<String>()
    private var snapshot: Map<String, Any?> = mapOf("status" to "disconnected")
    private val pendingSnapshots = mutableListOf<(Map<String, Any?>?) -> Unit>()
    private val pendingStops = mutableListOf<NativeResult>()
    private var stopSource: Messenger? = null
    private var checkingStart: NativeResult? = null
    private var permissionResult: NativeResult? = null
    private var pendingConfig: String? = null
    private var pendingProbe: String? = null
    private var pendingVerifyConnection = true
    private var pendingServerName: String? = null
    private val permissionRequest = VpnPermissionRequest<Intent>(
        prepare = {
            VpnService.prepare(context)
        },
        requestPermission = { intent ->
            VpnPermissionActivity.launch(checkNotNull(activity), intent) { granted -> onPermissionResult(granted) }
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
    private fun receiver(source: Messenger) = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            // Even the same core can have queued replies from a previous binding.
            if (closed || source !== service) return
            if (message.what == QWDTT_LOG_MESSAGE) {
                message.data.getString("stage")?.let(::addQwdttLog)
                return
            }
            if (message.what != 10 && message.what != 11) return
            val reporting = message.data.getString("core") ?: if (message.data.getBoolean("mihomo")) "mihomo" else "sing-box"
            if (reporting != vpnCore) return
            if (!connectionAttempt.accept(message.data.getString(MobileConnectionAttempt.EXTRA),
                    message.data.getString("status"))) return
            val fresh = message.data.keySet().associateWith { message.data.get(it) }
            snapshot = guardStatus.reconcile(snapshot, fresh, pendingStops.isNotEmpty())
            // A queued pre-stop snapshot is not an acknowledgement of STOP.
            if ((message.what == 11 || source !== stopSource) && snapshot["status"] == "disconnected") completeStops()
            completeSnapshots(snapshot)
        }
    })
    private inner class VpnBinding : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (connection !== this) return
            val source = Messenger(binder)
            service = source
            reply = receiver(source)
            requestSnapshot()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            if (connection !== this) return
            invalidateTileBinding()
            // Android can reconnect this binding. Wait for the new endpoint to
            // confirm the session instead of retiring the token on IPC loss.
            service = null
            reply = null
        }
        override fun onBindingDied(name: ComponentName) {
            if (connection === this) bindVpnService()
        }
        override fun onNullBinding(name: ComponentName) {
            if (connection === this) unbindVpnService()
        }
    }

    init {
        if (owner is Activity) attachActivity(owner)
        bindVpnService()
    }

    private fun vpnServiceClass() = when (vpnCore) {
        "concord" -> ConcordVpnService::class.java
        "mihomo" -> MihomoVpnService::class.java
        else -> SeverVpnService::class.java
    }

    private fun bindVpnService() {
        unbindVpnService()
        if (closed) return
        val next = VpnBinding()
        connection = next
        val bound = runCatching {
            context.bindService(Intent(context, vpnServiceClass()), next, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) unbindVpnService()
    }

    /** The engine can outlive both screens. Release an idle binding; a future snapshot
     * rebinds and verifies service state. Never unbind mid-command or from a live guard. */
    fun unbindIfIdle() {
        if (snapshot["status"] in setOf("disconnected", "error") && snapshot["failure_guard_active"] != true &&
            pendingStops.isEmpty() && pendingSnapshots.isEmpty() && permissionResult == null && checkingStart == null)
            unbindVpnService()
    }

    private fun unbindVpnService() {
        val old = connection ?: return
        invalidateTileBinding()
        connection = null
        runCatching { service?.send(Message.obtain(null, 3).apply { replyTo = reply }) }
        service = null
        reply = null
        runCatching { context.unbindService(old) }
    }

    // Called on the Activity main thread. The UI only receives this as an import draft.
    fun enqueueSharedImport(text: String) {
        if (text.isNotBlank() && text.length <= 25000 && importLinks.size < 16) importLinks.addLast(text)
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
        unbindVpnService()
        handler.removeCallbacksAndMessages(null)
        completeSnapshots(null)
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
                    "already_running" -> "Состояние VPN изменилось. Обновляем данные подключения."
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
                else if (method == "connect") checkBeforeStart(NativeCall(method, JSONObject(arguments)), result)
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
        if (connection == null) bindVpnService()
        try {
            service?.send(Message.obtain(null, 1).apply { replyTo = reply })
        } catch (_: RemoteException) {
            bindVpnService()
        }
    }

    private fun awaitSnapshot(callback: (Map<String, Any?>?) -> Unit) {
        pendingSnapshots.add(callback)
        requestSnapshot()
        handler.postDelayed({
            if (callback in pendingSnapshots && service == null) bindVpnService()
        }, 1200)
        handler.postDelayed({
            if (pendingSnapshots.remove(callback)) {
                bindVpnService()
                callback(null)
            }
        }, 5000)
    }

    /** Main looper only. No cached fallback on binder timeout, no side effects on the tunnel. */
    fun readTileServiceState(callback: (Map<String, Any?>?) -> Unit) {
        if (closed) callback(null) else awaitSnapshot(callback)
    }

    private fun completeSnapshots(value: Map<String, Any?>?) {
        val waiting = pendingSnapshots.toList()
        pendingSnapshots.clear()
        waiting.forEach { it(value) }
    }

    private fun checkBeforeStart(call: NativeCall, result: NativeResult) {
        if (checkingStart != null || permissionResult != null || pendingStops.isNotEmpty()) {
            result.error("unavailable", "VPN busy", null)
            return
        }
        checkingStart = result
        awaitSnapshot { fresh ->
            if (checkingStart !== result) return@awaitSnapshot
            checkingStart = null
            // A busy service ignores a duplicate CONNECT, leaving the UI waiting
            // for a token the service will never send. Keep the live token instead.
            when {
                canStartVpn(fresh) -> try {
                    onNativeCall(call, result)
                } catch (_: Exception) { result.error("unavailable", "VPN start failed", null) }
                fresh == null -> result.error("unavailable", "VPN service unavailable", null)
                else -> result.error("already_running", "VPN is already active", null)
            }
        }
    }

    private fun completeStops() {
        stopSource = null
        pendingStops.toList().forEach { it.success(snapshot) }
        pendingStops.clear()
    }

    private fun onNativeCall(call: NativeCall, result: NativeResult) {
        when (call.method) {
            "bundled_core_directory" -> result.success(context.applicationInfo.nativeLibraryDir)
            "concord_package_root" -> result.success(ConcordLibrary.root(context))
            "physical_network" -> result.success(snapshot["uplink"])
            "subscription_device_model" -> result.success(mapOf(
                "manufacturer" to Build.MANUFACTURER.orEmpty(), "model" to Build.MODEL.orEmpty()))
            "startup_network_available" -> {
                val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
                // No network access or captive-portal check, only the OS's current route capability.
                val caps = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }
                result.success(caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            }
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
                    val outcome = activity?.let { VkAuthWebViewManager.loginOnly(it) }
                        ?: Result.failure(IllegalStateException("Откройте приложение, чтобы войти в аккаунт VK."))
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
                    checkNotNull(activity).startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    })
                    result.success(null)
                } catch (_: Exception) {
                    result.error("update_download_unavailable", "Browser unavailable", null)
                }
            }
            "snapshot" -> awaitSnapshot { fresh ->
                if (closed) result.error("unavailable", "Bridge closed", null)
                else result.success(fresh ?: guardStatus.timeout(snapshot))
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
                        val prepared = runCatching { prepareQwdttVkCreds(config, allowVisible = activity != null) }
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
                checkingStart?.error("cancelled", "VPN start cancelled", null)
                checkingStart = null
                permissionRequest.cancel()
                if (service == null) {
                    result.error("unavailable", "VPN service is not bound; retry stop", null)
                    return
                }
                pendingStops.add(result)
                stopSource = service
                try {
                    service!!.send(Message.obtain(null, 2).apply { replyTo = reply })
                    handler.postDelayed({
                        if (pendingStops.remove(result)) result.error("stop_timeout", "VPN stop did not complete", null)
                    }, 35000)
                } catch (_: RemoteException) {
                    pendingStops.remove(result)
                    bindVpnService()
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
        if (current != null && Build.VERSION.SDK_INT >= 33 &&
            current.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            current.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 43103)
        }
        val core = coreProcessId(JSONObject(checkNotNull(pendingConfig)))
        if (vpnCore != core) {
            vpnCore = core
            bindVpnService()
        }
        val token = java.util.UUID.randomUUID().toString()
        val intent = Intent(context, vpnServiceClass()).apply {
            action = "CONNECT"
            putExtra(MobileConnectionAttempt.EXTRA, token)
            putExtra(MobileOptionStore.EXTRA, MobileOptionStore.snapshot(context))
            putExtra("config", pendingConfig)
            putExtra("probe", pendingProbe)
            putExtra("verify_connection", pendingVerifyConnection)
            putExtra("server_name", pendingServerName)
        }
        try {
            context.startForegroundService(intent)
        } catch (failure: Exception) {
            snapshot = mapOf("status" to "error", "site_proxy_port" to 0,
                "error" to "Не удалось запустить VPN-службу Android.")
            throw failure
        }
        // Binder replies run on this same looper. A failed launch must not
        // invalidate the token of the service that is still bound.
        snapshot = connectionAttempt.begin(token, snapshot)
        vpnPrefs.edit().putString("core", vpnCore).putBoolean("mihomo", vpnCore == "mihomo").apply()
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
        val creds = VkAuthWebViewManager.authenticateAll(activity ?: context, allHashes.toList(), allowVisible)
        val file = VkAuthWebViewManager.writeCredsFile(context, creds)
        targets.forEach { it.put("vk_creds_file", file.absolutePath) }
        return doc.toString()
    }

}
