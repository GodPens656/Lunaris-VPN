package dev.sever.vpn

import android.app.*
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import android.system.OsConstants
import go.Seq
import io.nekohasekai.libbox.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface as JavaInterface
import java.net.URL
import java.net.URLEncoder
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.Collections

private typealias SidecarStarter = (String, ProcessBuilder, ((String) -> Unit)?) -> java.lang.Process

internal const val QWDTT_LOG_MESSAGE = 12

/** Independent :vpn process: TUN, network changes, health checks and traffic counters. */
open class SeverVpnService(private val proxyOnly: Boolean = false) : VpnService(), PlatformInterface, CommandServerHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serial = Mutex()
    private var command: CommandServer? = null
    private var sidecar: java.lang.Process? = null
    private var sidecarLabel = ""
    private var sidecarLogs: Job? = null
    @Volatile private var mihomoActive = false
    @Volatile private var concord: ConcordRuntime? = null
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var network: Network? = null
    @Volatile private var qwdttRecoveryDeadline = 0L
    private var interfaceListener: InterfaceUpdateListener? = null
    private lateinit var connectivity: ConnectivityManager
    @Volatile private var state = "disconnected"
    // Read/written on the service looper. Set only for an admitted CONNECT, never for a busy rejeсtion.
    private var connectionAttempt: String? = null
    @Volatile private var serverName = ""
    @Volatile private var initializing = false
    @Volatile private var error: String? = null
    private var upload = 0L
    private var download = 0L
    private var started = 0L
    private var mixedPort = 0
    private var apiPort = 0
    private var apiSecret = ""
    private var coreMemoryMiB: Int? = null
    private fun readCoreBudget(doc: JSONObject) {
        coreMemoryMiB = (doc.remove("lunaris_core_memory_mib") as? Number)?.toInt()?.takeIf { it == 64 || it == 128 }
    }
    private var probeUrl = ""
    private var verifyConnection = true
    private var poll: Job? = null
    private var startup: Job? = null
    private var proxyProbeId: String? = null
    private var notificationMonitor: Job? = null
    @Volatile private var mobileOptions = MobileSessionOptions()
    private val rateMeter = MobileRateMeter()
    @Volatile private var lastRateLabel: String? = null
    private var powerLock: android.os.PowerManager.WakeLock? = null
    private val wakeLease = MobileWakeLease(SystemClock::elapsedRealtime,
        held = { powerLock?.isHeld == true },
        acquire = { timeout ->
            val lock = powerLock ?: getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Lunaris:ActiveVPN")
                .apply { setReferenceCounted(false) }.also { powerLock = it }
            lock.acquire(timeout)
        }, release = { powerLock?.release() })
    @Volatile private var trafficBlocker: ParcelFileDescriptor? = null
    @Volatile private var ordinarySessionConnected = false
    @Volatile private var blockerEstablishedAt = -1L
    private var replacementReceiverRegistered = false
    // Each native core lives in its own process. Stop an older blackhole only AFTER
    // another core in this same app has obtained a real TUN; ignore stale broadcasts.
    private val replacementReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == MobileOptionStore.RELEASE_BLOCKER) { releaseUserGuard(); return }
            if (intent.action != REPLACED_TUN || intent.getStringExtra("owner") == this@SeverVpnService.javaClass.name) return
            val establishedAt = intent.getLongExtra("elapsed_nanos", -1)
            scope.launch { serial.withLock {
                if (state != "error" || tun != null || trafficBlocker == null ||
                    blockerEstablishedAt < 0 || establishedAt <= blockerEstablishedAt) return@withLock
                stopping = true
                cleanup()
                state = "disconnected"; error = null; broadcast()
                // The new service now owns this package's notification ID.
                stopForeground(STOP_FOREGROUND_DETACH); stopSelf()
            } }
        }
    }
    private var wakeReceiverRegistered = false
    @Volatile private var stopping = false
    @Volatile private var apiConnection: HttpURLConnection? = null
    private var networkRegistered = false
    private val subscribers = mutableSetOf<Messenger>()
    private val main = Handler(Looper.getMainLooper())
    private val notifications = VpnNotificationKeeper<android.app.Notification>(
        show = { notice ->
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, notice)
            // Publish explicitly as well: foreground registration alone is not a visibility check.
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notice)
        },
        isVisible = {
            getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == NOTIFICATION_ID }
        },
        nowMillis = { SystemClock.elapsedRealtime() }, // Includes time spent in deep sleep.
    )
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_USER_PRESENT) {
                // Do not wait for the delayed timer when the device wakes from Doze/deep sleep.
                scope.launch { runCatching { notifications.restore() } }
            }
        }
    }
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (proxyOnly) {
                if (msg.what == ProxyProbeBinding.START) startProxyProbe(msg)
                if (msg.what == ProxyProbeBinding.STOP && msg.data.getString("id") == proxyProbeId) startup?.cancel()
                return
            }
            if (msg.what == 3) {
                msg.replyTo?.let { subscribers.remove(it) }
                return
            }
            msg.replyTo?.let { subscribers.add(it) }
            if (msg.what == 2) requestStop(msg.replyTo)
            else broadcast()
        }
    })

    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(ConnectivityManager::class.java)
        if (this is ConcordVpnService || this is ConcordProxyProbeService)
            ConcordRuntime.cleanInterrupted(this, proxyOnly)
        if (proxyOnly) return
        if (this is MihomoVpnService) File(filesDir, "mihomo-core/config.yaml").delete()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("sever-vpn", "Lunaris client", NotificationManager.IMPORTANCE_LOW))
        val wakeFilter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_USER_PRESENT) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wakeReceiver, wakeFilter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(wakeReceiver, wakeFilter)
        wakeReceiverRegistered = true
        val onlyOurPackage = "$packageName.permission.INTERNAL_TUN"
        val internalSignals = IntentFilter(REPLACED_TUN).apply { addAction(MobileOptionStore.RELEASE_BLOCKER) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(replacementReceiver, internalSignals,
            onlyOurPackage, null, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(replacementReceiver, internalSignals, onlyOurPackage, null)
        replacementReceiverRegistered = true
    }

    override fun onBind(intent: Intent): IBinder? {
        return if (intent.action == SERVICE_INTERFACE) super.onBind(intent) else messenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (proxyOnly) { stopSelfResult(startId); return START_NOT_STICKY }
        if (intent?.action == RESTORE_NOTIFICATION) {
            notifications.restore()
            // A late dismissal must never restart a stopped VPN or leave an idle service.
            if (!notifications.active) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == "STOP") { requestStop(); return START_NOT_STICKY }
        if (intent?.action != "CONNECT") { stopSelf(); return START_NOT_STICKY }
        if (initializing || hasCore() || state == "disconnecting") return START_NOT_STICKY
        initializing = true
        // This transition and snapshot() run on the same looper. No new ID is ever attached to
        // the previous connection's 'connected' status. The ID survives teardown for its STOP ack.
        state = "connecting"
        error = null
        connectionAttempt = intent.getStringExtra(MobileConnectionAttempt.EXTRA)
        stopping = false
        mobileOptions = MobileOptionStore.from(intent)
        ordinarySessionConnected = false
        rateMeter.reset(); lastRateLabel = null
        notifications.start()
        serverName = intent.getStringExtra("server_name")?.trim().orEmpty()
        foreground("Подключается…") // Before potentially slow native initialization.
        runCatching { wakeLease.start(mobileOptions.holdWakeLock) }
        notificationMonitor?.cancel()
        notificationMonitor = scope.launch {
            // Independent of both the UI looper and potentially slow core API requests.
            while (isActive && notifications.active) {
                delay(2000)
                runCatching { notifications.checkVisibility() }
                runCatching { wakeLease.tick() }
            }
        }
        val config = intent.getStringExtra("config")
        val probe = intent.getStringExtra("probe")
        if (config == null || probe == null) { scope.launch { fail("Отсутствует конфигурация VPN.") }; return START_NOT_STICKY }
        broadcast()
        startup = scope.launch {
            serial.withLock {
                ensureActive()
                if (hasCore()) { return@withLock }
                var startupStep = "Не удалось подготовить конфигурацию Android VPN."
                try {
                    if (prepare(this@SeverVpnService) != null)
                        throw ProbeFailure("Android не предоставил разрешение VPN. Разрешите подключение и повторите запуск.")
                    val doc = JSONObject(config)
                    require(androidCoreRoute(doc) != AndroidCoreRoute.BATCH)
                    readCoreBudget(doc)
                    val mihomoConfig = doc.optJSONObject("sever_mihomo")
                    val concordConfig = doc.optJSONObject("sever_concord")
                    val ordinaryTransport = MobileOptionStore.isOrdinaryTransport(doc, concordConfig ?: mihomoConfig)
                    val qwdtt = doc.has("sever_qwdtt")
                    check((this@SeverVpnService is MihomoVpnService) == (mihomoConfig != null))
                    check((this@SeverVpnService is ConcordVpnService) == (concordConfig != null))
                    mixedPort = (concordConfig ?: mihomoConfig)?.getInt("mixed-port")
                        ?: doc.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port")
                    probeUrl = probe
                    verifyConnection = intent.getBooleanExtra("verify_connection", true)
                    if (concordConfig != null) {
                        startupStep = "Не удалось запустить Concord. Проверьте установку модуля и настройки сервера."
                        val runtime = ConcordRuntime(this@SeverVpnService, false).also { concord = it }
                        runtime.configure(concordConfig, probeUrl, this@SeverVpnService, coreMemoryMiB)
                        establishClashTun(concordConfig, runtime::attach)
                    } else if (mihomoConfig != null) {
                        startupStep = "Не удалось создать VPN-туннель FlClashCore."
                        startMihomo(mihomoConfig)
                    } else {
                        if (doc.has("sever_xray") || qwdtt) {
                            coroutineScope {
                                // Only process setup is independent of the sidecar's assigned port.
                                val setup = async { prepareLibbox() }
                                if (doc.has("sever_xray")) {
                                    startupStep = "Не удалось запустить Xray на Android."
                                    startXrayBridge(doc)
                                }
                                if (qwdtt) {
                                    startupStep = "Не удалось запустить qWDTT. Проверьте профиль и хеши VK-звонков."
                                    startQwdttBridge(doc)
                                    reportQwdttStage("qWDTT: получена конфигурация туннеля, локальный прокси готов.")
                                }
                                setup.await()
                            }
                        }
                        startupStep = "Не удалось создать Android VPN-туннель sing-box. Проверьте разрешение VPN."
                        startSingBox(doc)
                    }
                    ensureActive()
                    if (tun == null) throw IllegalStateException()
                    if (qwdtt && verifyConnection) reportQwdttStage("qWDTT: проверяем HTTPS через туннель.")
                    probeConnection()
                    ensureActive()
                    upload = 0; download = 0
                    started = SystemClock.elapsedRealtime()
                    // Positively identify the ordinary transport; unknown profiles don't inherit
                    // a promise of fail-closed routing from an unrelated backend.
                    ordinarySessionConnected = ordinaryTransport
                    state = "connected"
                    if (qwdtt) reportQwdttStage("qWDTT: подключение установлено.")
                    initializing = false
                    foreground()
                    broadcast()
                    poll = scope.launch {
                        var failures = 0
                        while (isActive) {
                            delay(1000)
                            if (sidecar?.isAlive == false) { fail("$sidecarLabel завершился. VPN остановлен."); break }
                            try {
                                val runtime = concord
                                if (runtime != null || mihomoActive) {
                                    val (up, down) = runtime?.totals() ?: MihomoNative.traffic()
                                    upload = up; download = down
                                } else {
                                    val counters = api("/connections")
                                    upload = counters.getLong("uploadTotal")
                                    download = counters.getLong("downloadTotal")
                                }
                                failures = 0
                                if (state == "connected" && mobileOptions.showSpeed && !stopping) {
                                    val rates = rateMeter.sample(upload, download, SystemClock.elapsedRealtime())
                                    val label = rates?.label() ?: VpnRates(0, 0).label()
                                    if (label != lastRateLabel) {
                                        lastRateLabel = label
                                        runCatching { foreground(rates = label) }
                                    }
                                }
                                broadcast()
                            } catch (_: Exception) {
                                if (!isActive) break
                                if (++failures >= 3) { fail("Потеряна связь с ядром VPN."); break }
                            }
                            if (state == "connecting" && qwdttRecoveryDeadline != 0L &&
                                SystemClock.elapsedRealtime() >= qwdttRecoveryDeadline) {
                                fail("qWDTT не восстановил подключение после смены сети. Повторите подключение.")
                                break
                            }
                            val currentNetwork = network
                            if (state == "connecting" && currentNetwork != null) {
                                runCatching {
                                    probeConnection()
                                    if (isActive && !stopping && network == currentNetwork && hasCore()) {
                                        qwdttRecoveryDeadline = 0
                                        state = "connected"; foreground(); broadcast()
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    cleanup()
                    throw cancelled
                } catch (failure: ProbeFailure) { if (!stopping) failLocked(failure.safeMessage) }
                catch (failure: ConcordProfileIncompatible) { if (!stopping) failLocked(failure.safeMessage) }
                catch (_: Exception) { if (!stopping) failLocked(startupStep) }
                catch (_: LinkageError) { if (!stopping) failLocked(startupStep) }
            }
        }
        return START_NOT_STICKY // No plaintext config is persisted for automatic restart.
    }

    private fun foreground(status: String? = null, rates: String? = null, blocked: Boolean = false) {
        if (rates == null) { lastRateLabel = null; rateMeter.reset() }
        val content = vpnNoticeContent(serverName, status, rates)
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val open = launch?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val stop = if (blocked) PendingIntent.getBroadcast(this, 3,
            Intent(MobileOptionStore.RELEASE_BLOCKER).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        else PendingIntent.getService(this, 1, Intent(this, javaClass).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val restore = PendingIntent.getService(this, 2,
            Intent(this, javaClass).setAction(RESTORE_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = android.app.Notification.Builder(this, "sever-vpn")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(content.title)
            .apply {
                content.body?.let { body ->
                    setContentText(body)
                    setStyle(android.app.Notification.BigTextStyle().bigText(body))
                }
            }
            .setOngoing(true).setOnlyAlertOnce(true).setDeleteIntent(restore)
            .setContentIntent(open).addAction(android.app.Notification.Action.Builder(null,
                if (blocked) "Снять блокировку" else "Отключить", stop).build())
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }.build()
        notifications.update(notice)
    }

    private fun api(path: String): JSONObject {
        val conn = URL("http://127.0.0.1:$apiPort$path").openConnection() as HttpURLConnection
        apiConnection = conn
        conn.setRequestProperty("Authorization", "Bearer $apiSecret")
        conn.connectTimeout = 12000; conn.readTimeout = 12000
        try {
            if (conn.responseCode != 200) throw IllegalStateException()
            return conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            conn.disconnect()
            if (apiConnection === conn) apiConnection = null
        }
    }

    private class ProbeFailure(val safeMessage: String) : Exception()

    private fun probeConnection() {
        val runtime = concord
        if (!verifyConnection) {
            // Still require a responsive core, including after a network change.
            if (runtime != null) runtime.healthy() else api("/version")
            return
        }
        // URL-test dials the selected outbound directly. A SOCKS sidecar can
        // resolve its hostname remotely even while the TUN's DNS is broken.
        // Exercise sing-box's configured DNS (the same resolver as hijack-dns)
        // as well, before reporting a usable connection.
        val host = URL(probeUrl).host
        val numericHost = host.contains(':') || host.split('.').let { parts ->
            parts.size == 4 && parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
        }
        // A user-supplied literal-IP probe does not need DNS resolution.
        if (!numericHost && runtime != null) {
            if (!runCatching { runtime.dnsWorks(host) }.getOrDefault(false))
                throw ProbeFailure("DNS через VPN не вернул адрес сайта проверки.")
        } else if (!numericHost) {
            val dns = try {
                api("/dns/query?type=A&name=" + URLEncoder.encode(host, "UTF-8"))
            } catch (_: Exception) {
                throw ProbeFailure("DNS через VPN не отвечает. Проверьте DNS в настройках и доступность VPN-сервера.")
            }
            val answers = dns.optJSONArray("Answer")
            if (dns.optInt("Status", -1) != 0 || answers == null ||
                (0 until answers.length()).none { answers.getJSONObject(it).optInt("type") == 1 }) {
                throw ProbeFailure("DNS через VPN не вернул адрес сайта проверки.")
            }
        }
        val passed = try {
            if (runtime != null) runtime.checkProxy(probeUrl)
            else if (mihomoActive) MihomoNative.checkProxy(probeUrl)
            else api("/proxies/proxy/delay?timeout=10000&url=" + URLEncoder.encode(probeUrl, "UTF-8")).has("delay")
        } catch (_: Exception) {
            throw ProbeFailure("HTTPS через VPN недоступен. Проверьте сервер и адрес проверки соединения.")
        }
        if (!passed) throw ProbeFailure("HTTPS-проверка VPN не завершилась.")
    }

    private fun startProxyProbe(message: Message) {
        val id = message.data.getString("id") ?: return
        val url = message.data.getString("probe_url") ?: return
        val reply = message.replyTo ?: return
        @Suppress("DEPRECATION")
        val config = message.data.getParcelable<ParcelFileDescriptor>("config") ?: return
        fun report(error: String? = null) {
            runCatching {
                reply.send(Message.obtain(null, ProxyProbeBinding.READY, if (error == null) 1 else 0, 0).apply {
                    if (error != null) data.putString("error", error)
                })
            }
        }
        startup?.cancel()
        proxyProbeId = id
        startup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val document = withContext(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(config).bufferedReader().use { it.readText() }
                }
                // A rebound service waits for its previous core and sidecars to stop.
                proxyCore.withLock {
                    try {
                        val doc = JSONObject(document)
                        androidCoreRoute(doc) // Validate mutually exclusive engine markers before opening any sockets.
                        readCoreBudget(doc)
                        supervisorScope {
                            withTimeout(if (doc.has("sever_qwdtt")) 130_000 else 26_000) {
                                val underlying = physicalNetwork()
                                    ?: throw ProbeFailure("Нет активной сети для проверки прокси")
                                if (!connectivity.bindProcessToNetwork(underlying))
                                    throw ProbeFailure("Не удалось привязать проверку прокси к активной сети")
                                val mihomo = doc.optJSONObject("sever_mihomo")
                                check((this@SeverVpnService is MihomoProxyProbeService) == (mihomo != null))
                                val cc = doc.optJSONObject("sever_concord")
                                check((this@SeverVpnService is ConcordProxyProbeService) == (cc != null))
                                if (cc != null) {
                                    val runtime = ConcordRuntime(this@SeverVpnService, true).also { concord = it }
                                    runtime.configure(cc, url, null, coreMemoryMiB)
                                } else if (mihomo != null) {
                                    mihomoActive = true
                                    MihomoNative.configure(File(filesDir, "probe-mh"), mihomo, url)
                                    MihomoNative.startProbeListener()
                                } else {
                                    val sidecars = doc.remove("sever_probe_sidecars") as? org.json.JSONArray
                                    if (sidecars != null) {
                                        repeat(sidecars.length()) { index ->
                                            val sidecar = sidecars.getJSONObject(index)
                                            this@supervisorScope.launch { runProbeSidecar(sidecar) }
                                        }
                                    }
                                    startXrayBridge(doc)
                                    startQwdttBridge(doc)
                                    startSingBox(doc)
                                }
                                ensureActive()
                                report()
                            }
                            awaitCancellation()
                        }
                    } finally {
                        cleanup()
                        connectivity.bindProcessToNetwork(null)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                report("Истекло время запуска локального прокси")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ProbeFailure) {
                report(failure.safeMessage)
            } catch (failure: ConcordProfileIncompatible) {
                report(failure.safeMessage)
            } catch (_: Exception) {
                report("Ядро Android не смогло запустить прокси для этого профиля")
            } catch (_: LinkageError) {
                report("Ядро проверки прокси отсутствует в сборке Android")
            } finally {
                runCatching { config.close() }
            }
        }
    }

    private suspend fun runProbeSidecar(sidecar: JSONObject) {
        var process: java.lang.Process? = null
        var logs: Job? = null
        val start: SidecarStarter = { _, builder, reportFailure ->
            builder.redirectErrorStream(true).start().also {
                process = it
                logs = drainSidecar(it, reportFailure)
            }
        }
        try {
            val port = sidecar.getInt("port")
            val config = sidecar.getJSONObject("config")
            if (sidecar.getBoolean("qwdtt")) startQwdtt(config, port, start)
            else startXray(config.toString(), port, start)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // This candidate's unresponsive SOCKS port is observed by its checker.
        } finally {
            runCatching { process?.destroyForcibly() }
            logs?.cancel()
        }
    }

    private suspend fun startXrayBridge(doc: JSONObject) {
        if (androidCoreRoute(doc) != AndroidCoreRoute.XRAY) return
        val port = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val config = checkNotNull(bindXrayLoopback(doc, port))
        startXray(config.toString(), port)
    }

    private suspend fun startXray(
        config: String, port: Int,
        start: SidecarStarter = ::startSidecar,
    ) {
        // An executable in nativeLibraryDir is permitted by Android 10+ W^X policy.
        // Keep it in a separate process: libbox and Xray each embed a Go runtime.
        val executable = File(applicationInfo.nativeLibraryDir, "libxray.so")
        if (!executable.canExecute()) throw IllegalStateException("Xray is missing for this ABI")
        // Android replaces the packaged binary only when the app process is restarted.
        xrayVersionLock.withLock {
            if (!xrayVerified) {
                val version = ProcessBuilder(executable.absolutePath, "version").redirectErrorStream(true).start()
                try {
                    check(runInterruptible { version.waitFor(10, TimeUnit.SECONDS) })
                    check(version.exitValue() == 0 && version.inputStream.bufferedReader().use { it.readText() }.startsWith("Xray 26.12.22 "))
                    xrayVerified = true
                } finally {
                    if (version.isAlive) version.destroyForcibly()
                }
            }
        }
        val builder = ProcessBuilder(executable.absolutePath, "run", "-c", "stdin:")
        coreMemoryMiB?.let { builder.environment()["GOMEMLIMIT"] = "${it}MiB" }
        val process = start("Xray", builder, null)
        process.outputStream.use { it.write(config.toByteArray(Charsets.UTF_8)) }
        repeat(86) { attempt ->
            if (!process.isAlive) throw IllegalStateException()
            if (runCatching { Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 100) }; true }.getOrDefault(false)) return
            delay(if (attempt < 10) 20L else 50L)
        }
        throw IllegalStateException()
    }

    private suspend fun startQwdttBridge(doc: JSONObject) {
        reportQwdttStage("qWDTT: запускаем ядро.")
        val config = doc.remove("sever_qwdtt") as? JSONObject ?: return
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        doc.getJSONArray("outbounds").getJSONObject(0).put("server_port", port)
        startQwdtt(config, port)
    }

    private suspend fun startQwdtt(
        config: JSONObject, port: Int,
        start: SidecarStarter = ::startSidecar,
    ) {
        val core = File(applicationInfo.nativeLibraryDir, "libqwdtt.so")
        if (!core.canExecute()) throw ProbeFailure("Ядро qWDTT отсутствует в этой сборке Android.")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val udpPort = DatagramSocket(0, loopback).use { it.localPort }
        config.put("listen", "127.0.0.1:$udpPort")
        config.put("socks", "127.0.0.1:$port")
        config.put("probe_only", proxyOnly)
        val underlying = physicalNetwork() ?: throw ProbeFailure("Для подключения qWDTT нет активной сети.")
        val dns = connectivity.getLinkProperties(underlying)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
        val fallbackDns = config.optJSONArray("network_dns")?.let { fallback ->
            (0 until fallback.length()).map(fallback::getString)
        }.orEmpty()
        config.put("network_dns", org.json.JSONArray((dns + fallbackDns).distinct().take(32)))
        val directory = File(noBackupFilesDir, if (proxyOnly) "qwdtt-probe" else "qwdtt-vpn").apply { mkdirs() }
        val file = File.createTempFile("qwdtt-", ".json", directory)
        try {
            file.writeText(config.toString())
            val command = ProcessBuilder(core.absolutePath, "-config", file.absolutePath)
            val peer = config.getString("peer").encodeToByteArray()
            val cacheKey = java.security.MessageDigest.getInstance("SHA-256").digest(peer)
                .take(12).joinToString("") { "%02x".format(it) }
            command.environment()["XDG_CACHE_HOME"] = File(directory, cacheKey).absolutePath
            if (proxyOnly) {
                command.environment()["LUNARIS_QWDTT_NETWORK"] = java.lang.Long.toUnsignedString(underlying.networkHandle)
            }
            val failure = AtomicReference<String?>(null)
            val process = start("qWDTT", command) { failure.compareAndSet(null, it) }
            val startupTimeout = if (!proxyOnly && config.optString("vk_auth_mode") == "account") {
                QWDTT_ACCOUNT_STARTUP_TIMEOUT
            } else {
                QWDTT_STARTUP_TIMEOUT
            }
            val ready = withTimeoutOrNull(startupTimeout) {
                while (process.isAlive) {
                    failure.get()?.let { throw ProbeFailure(it) }
                    val open = runCatching {
                        Socket().use { it.connect(java.net.InetSocketAddress(loopback, port), 100) }
                    }.isSuccess
                    if (open) return@withTimeoutOrNull true
                    delay(75)
                }
                false
            }
            // The final diagnostic may still be in the child's output pipe when it exits.
            if (ready == false && failure.get() == null) delay(150)
            failure.get()?.let { throw ProbeFailure(it) }
            if (ready == null) throw ProbeFailure("qWDTT не получил конфигурацию туннеля за ${startupTimeout / 1000} секунд. Проверьте адрес сервера и хеши VK-звонков.")
            if (!ready) throw ProbeFailure("Ядро qWDTT завершилось при подключении. Проверьте профиль и хеши VK-звонков.")
        } finally {
            file.delete()
            if (!proxyOnly) {
                config.optString("vk_creds_file").takeIf { it.isNotEmpty() }?.let { path ->
                    runCatching { File(path).delete() }
                }
            }
        }
    }

    private fun startSidecar(label: String, builder: ProcessBuilder, reportFailure: ((String) -> Unit)?): java.lang.Process {
        val process = builder.redirectErrorStream(true).start()
        sidecar = process
        sidecarLabel = label
        sidecarLogs = drainSidecar(process, reportFailure)
        return process
    }

    private fun drainSidecar(process: java.lang.Process, reportFailure: ((String) -> Unit)?): Job = scope.launch {
        // Map known failures to fixed messages. Provider output can carry credentials.
        runCatching {
            if (reportFailure == null) process.inputStream.use { input ->
                val discard = ByteArray(4096)
                while (input.read(discard) != -1) { }
            } else process.inputStream.bufferedReader().useLines { lines ->
                val stages = mutableSetOf<String>()
                lines.forEach { line ->
                    val stage = when {
                        "] Запрос кредов (хеш: vkteams...)" in line -> "qWDTT: запрашиваем параметры TURN через VK Teams."
                        "] Запрос кредов (хеш:" in line -> "qWDTT: запрашиваем параметры звонка VK."
                        "] Креды OK, TURN:" in line -> "qWDTT: параметры TURN получены. Подключаемся к ретранслятору."
                        line == "LUNARIS_QWDTT_STAGE relay_allocated" -> "qWDTT: соединение с ретранслятором TURN установлено."
                        line == "LUNARIS_QWDTT_STAGE config_requested" -> "qWDTT: запрашиваем конфигурацию туннеля у сервера."
                        line == "LUNARIS_QWDTT_STAGE config_retry" -> "qWDTT: сервер ещё не вернул конфигурацию. Повторяем запрос через новое соединение."
                        line == "LUNARIS_QWDTT_STAGE direct_retry" -> "qWDTT: пробуем подключиться через порт Direct из профиля."
                        line == "LUNARIS_QWDTT_STAGE route_check" -> "qWDTT: проверяем, какие режимы подключения доступны на сервере."
                        line == "LUNARIS_QWDTT_STAGE route_profile" -> "qWDTT: подключаемся по параметрам профиля VK Teams."
                        line == "LUNARIS_QWDTT_STAGE route_direct" -> "qWDTT: сервер подтвердил режим Direct."
                        line == "LUNARIS_QWDTT_STAGE route_raw" -> "qWDTT: сервер подтвердил режим RAW."
                        line == "LUNARIS_QWDTT_STAGE route_dtls" -> "qWDTT: найден доступный маршрут к порту DTLS."
                        "[DTLS] Рукопожатие (Handshake)" in line -> "qWDTT: начинаем рукопожатие DTLS с сервером."
                        "WRAP_AUTH_TIMEOUT: DTLS timeout" in line -> "qWDTT: сервер не ответил на рукопожатие DTLS."
                        "[TURN] Квота relay исчерпана" in line -> "qWDTT: ретранслятор TURN временно исчерпал квоту соединений."
                        else -> null
                    }
                    if (stage != null && !proxyOnly && stages.add(stage)) reportQwdttStage(stage)
                    if (line.startsWith("VK_AUTH_REQUIRED|")) {
                        val hash = line.substringAfter("VK_AUTH_REQUIRED|").trim()
                        if (hash.isNotEmpty()) {
                            scope.launch { refreshQwdttVkTurn(process, hash) }
                        }
                    } else {
                        qwdttStartupError(line)?.let(reportFailure)
                    }
                }
            }
        }
    }

    private fun reportQwdttStage(stage: String) {
        main.post {
            subscribers.toList().forEach { subscriber ->
                val message = Message.obtain(null, QWDTT_LOG_MESSAGE).apply {
                    data = Bundle().apply { putString("stage", stage) }
                }
                try { subscriber.send(message) }
                catch (_: RemoteException) { subscribers.remove(subscriber) }
            }
        }
    }

    private suspend fun refreshQwdttVkTurn(process: java.lang.Process, hash: String) {
        val line = runCatching {
            withTimeout(315_000L) {
                val replyDeferred = kotlinx.coroutines.CompletableDeferred<String>()
                val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
                    override fun handleMessage(msg: Message) {
                        if (msg.what == VkAuthRefreshService.MSG_REFRESH_TURN_REPLY) {
                            replyDeferred.complete(msg.data.getString("line") ?: "TURN_CREDS|error:cancelled\n")
                        }
                    }
                })
                var conn: android.content.ServiceConnection? = null
                try {
                    val connected = kotlinx.coroutines.CompletableDeferred<Messenger?>()
                    val connection = object : android.content.ServiceConnection {
                        override fun onServiceConnected(name: android.content.ComponentName, binder: IBinder) {
                            connected.complete(Messenger(binder))
                        }
                        override fun onServiceDisconnected(name: android.content.ComponentName) {
                            if (!connected.isCompleted) connected.complete(null)
                            if (!replyDeferred.isCompleted) replyDeferred.complete("TURN_CREDS|error:cancelled\n")
                        }
                    }
                    conn = connection
                    val bound = bindService(Intent(this@SeverVpnService, VkAuthRefreshService::class.java), connection, Context.BIND_AUTO_CREATE)
                    if (!bound) return@withTimeout "TURN_CREDS|error:cancelled\n"
                    val service = connected.await() ?: return@withTimeout "TURN_CREDS|error:cancelled\n"
                    val request = Message.obtain(null, VkAuthRefreshService.MSG_REFRESH_TURN).apply {
                        data = Bundle().apply { putString("hash", hash) }
                        replyTo = replyMessenger
                    }
                    service.send(request)
                    replyDeferred.await()
                } finally {
                    conn?.let { runCatching { unbindService(it) } }
                }
            }
        }.getOrDefault("TURN_CREDS|error:cancelled\n")
        if (process.isAlive) {
            runCatching {
                synchronized(process) {
                    process.outputStream.write(line.toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                }
            }
        }
    }

    private fun qwdttStartupError(line: String): String? = when {
        line.startsWith("LUNARIS_QWDTT_VK_ERROR ") -> when (line.substringAfter(' ').trim()) {
            "invalid_room_code" -> "VK отклонил код комнаты звонка."
            "room_unavailable" -> "VK не нашёл комнату звонка или она закрыта."
            "room_rejected" -> "VK отказал во входе в комнату звонка."
            "verification_required" -> "Для входа в комнату VK требуется подтверждение."
            "vk_account_cancelled" -> "Вход в аккаунт VK для qWDTT был отменён."
            "vk_account_timeout" -> "Истекло время ожидания входа в аккаунт VK."
            "vk_account_login_required" -> "Сначала войдите в аккаунт VK."
            "vk_account_browser_unavailable" -> "Не удалось запустить браузер для входа в VK."
            "network" -> "qWDTT не удалось связаться с VK для получения параметров звонка."
            "teams_unavailable" -> "Не удалось получить параметры TURN через VK Teams."
            "credentials_unavailable" -> "VK не вернул данные TURN для комнаты звонка."
            else -> null
        }
        "FATAL_AUTH: " in line -> when (line.substringAfter("FATAL_AUTH: ").substringBefore(" | ").trim()) {
            "неверный пароль подключения" -> "Сервер qWDTT отклонил пароль подключения."
            "срок действия пароля истёк" -> "Срок действия пароля qWDTT истёк."
            "пароль привязан к другому устройству", "достигнут лимит устройств", "доступ запрещён (device_limit)" ->
                "Достигнут лимит устройств qWDTT. Освободите место в профиле или обратитесь к администратору сервера."
            "пароль отключён", "доступ запрещён (deactivated)" -> "Пароль qWDTT отключён на сервере."
            else -> "Сервер qWDTT отказал в доступе."
        }
        "[КЛИЕНТ] Ошибка разбора пира:" in line -> "Не удалось разрешить адрес сервера qWDTT."
        "[qWDTT] Config:" in line -> "Ядро qWDTT не смогло загрузить конфигурацию."
        "[qWDTT] VK требует ручное решение капчи." in line -> "VK требует ручного подтверждения для qWDTT."
        else -> null
    }

    private fun hasCore() = command != null || mihomoActive || concord != null

    private fun prepareLibbox() = synchronized(libboxLock) {
        val base = File(filesDir, if (proxyOnly) "probe-sb" else "native-core")
        if (libboxBase == base && base.isDirectory) {
            // The Go runtime lives across reconnects. Restore this Android process's original
            // automatic GC policy when the user switches back from an explicit soft budget.
            if (libboxHadMemoryBudget && coreMemoryMiB == null) Libbox.reloadSetupOptions(SetupOptions())
            libboxHadMemoryBudget = coreMemoryMiB != null
            return@synchronized
        }
        libboxBase = null
        Seq.setContext(applicationContext)
        base.mkdirs()
        Libbox.setup(SetupOptions().apply {
            basePath = base.absolutePath
            workingPath = base.absolutePath
            tempPath = cacheDir.absolutePath
            fixAndroidStack = true
            logMaxLines = 0
            debug = false
        })
        check(Libbox.version() == "1.14.10")
        libboxBase = base
        libboxHadMemoryBudget = coreMemoryMiB != null
    }

    private fun startSingBox(doc: JSONObject) {
        val nativeConfig = doc.toString()
        val api = doc.getJSONObject("experimental").getJSONObject("clash_api")
        apiPort = api.getString("external_controller").substringAfterLast(':').toInt()
        apiSecret = api.getString("secret")
        prepareLibbox()
        Libbox.checkConfig(nativeConfig)
        if (!proxyOnly) registerNetwork()
        val server = CommandServer(this, this)
        command = server
        server.start()
        server.startOrReloadService(nativeConfig, OverrideOptions())
    }

    private fun startMihomo(config: JSONObject) {
        apiPort = config.getString("external-controller").substringAfterLast(':').toInt()
        apiSecret = config.getString("secret")
        val home = File(filesDir, "mihomo-core")
        mihomoActive = true
        MihomoNative.configure(home, config, probeUrl)
        establishClashTun(config) { descriptor, addresses, dns -> MihomoNative.attach(this, descriptor, addresses, dns) }
    }

    private fun establishClashTun(config: JSONObject, attach: (ParcelFileDescriptor, List<String>, String) -> Unit) {
        registerNetwork()
        val dns = "172.19.0.2"
        val addresses = mutableListOf("172.19.0.1/30")
        val builder = Builder().setSession("Lunaris client").setMtu(1500)
            .addAddress("172.19.0.1", 30).addDnsServer(dns)
            .addRoute("0.0.0.0", 0).addRoute("::", 0)
            .setUnderlyingNetworks(network?.let { arrayOf(it) })
        if (config.optBoolean("ipv6")) {
            builder.addAddress("fdfe:dcba:9876::1", 126)
            addresses += "fdfe:dcba:9876::1/126"
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        MobileOptionStore.applyPackages(builder, mobileOptions, packageName, excludeOwn = false)
        val descriptor = checkNotNull(builder.establish())
        tun = descriptor
        onRealTunEstablished() // Only after Android has switched to the real interface.
        attach(descriptor, addresses, dns)
    }

    private fun resetCoreNetwork() {
        val runtime = concord
        if (runtime != null) {
            val dns = network?.let { connectivity.getLinkProperties(it)?.dnsServers }.orEmpty().mapNotNull {
                it.hostAddress?.let { s -> if (':' in s) "[$s]:53" else "$s:53" }
            }
            scope.launch { runCatching { runtime.networkChanged(dns) } }
        } else if (mihomoActive) MihomoNative.resetNetwork() else command?.resetNetwork()
    }

    private fun snapshot(): Bundle = Bundle().apply {
        val status = state
        putString("status", status)
        putBoolean("can_start", !initializing && !hasCore() && status != "disconnecting")
        connectionAttempt?.let { putString(MobileConnectionAttempt.EXTRA, it) }
        // The NOT_VPN request tracks the physical network, including Wi-Fi to Wi-Fi handovers.
        network?.let { putLong("uplink", it.networkHandle) }
        putBoolean("failure_guard_active", trafficBlocker != null)
        putInt("site_proxy_port", if (status == "connected") mixedPort else 0)
        putLong("site_proxy_session", if (status == "connected") started else 0L)
        putString("core", when (this@SeverVpnService) {
            is ConcordVpnService -> "concord"
            is MihomoVpnService -> "mihomo"
            else -> "sing-box"
        })
        putBoolean("mihomo", this@SeverVpnService is MihomoVpnService)
        error?.let { putString("error", it) }
        putLong("upload", upload); putLong("download", download)
        putLong("duration", if (started > 0 && status == "connected") (SystemClock.elapsedRealtime() - started) / 1000 else 0)
    }
    private fun broadcast() { main.post {
        val message = snapshot()
        subscribers.toList().forEach { subscriber ->
            try { subscriber.send(Message.obtain(null, 10).apply { data = message }) }
            catch (_: RemoteException) { subscribers.remove(subscriber) }
        }
    } }

    private fun requestStop(requester: Messenger? = null) {
        stopping = true
        stopNotificationRecovery()
        state = "disconnecting"; broadcast()
        startup?.cancel()
        runCatching { apiConnection?.disconnect() }
        scope.launch {
            stopVpn()
            requester?.let { target -> main.post {
                runCatching { target.send(Message.obtain(null, 11).apply { data = snapshot() }) }
            } }
        }
    }
    private suspend fun stopVpn() { serial.withLock {
        state = "disconnecting"; broadcast()
        cleanup()
        state = "disconnected"; error = null; broadcast()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    } }
    private suspend fun fail(message: String) { serial.withLock { failLocked(message) } }
    private fun releaseUserGuard() {
        scope.launch { serial.withLock {
            // A stale notification must never stop a subsequent real VPN session.
            if (state != "error" || tun != null || trafficBlocker == null) return@withLock
            stopping = true
            cleanup()
            state = "disconnected"; error = null; broadcast()
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        } }
    }

    @Synchronized private fun closeBlocker() {
        runCatching { trafficBlocker?.close() }
        trafficBlocker = null; blockerEstablishedAt = -1L
    }
    private fun onRealTunEstablished() {
        val at = SystemClock.elapsedRealtimeNanos()
        closeBlocker()
        sendBroadcast(Intent(REPLACED_TUN).setPackage(packageName)
            .putExtra("owner", javaClass.name).putExtra("elapsed_nanos", at),
            "$packageName.permission.INTERNAL_TUN")
    }

    /** Replace the failing interface before letting its core release the old fd.
     * No reader and no forwarding path: captured IPv4, IPv6 and DNS can only be dropped.
     * This is intentionally a service-lifetime feature, not Android always-on lockdown. */
    @Synchronized private fun installBlocker(): Boolean {
        if (stopping || prepare(this) != null) return false
        if (trafficBlocker != null && tun == null) return true
        val builder = Builder().setSession("Lunaris · трафик заблокирован").setMtu(1500)
            .addAddress("192.0.2.1", 32).addAddress("2001:db8::1", 128)
            .addRoute("0.0.0.0", 0).addRoute("::", 0)
            .addDnsServer("192.0.2.2").addDnsServer("2001:db8::2")
        MobileOptionStore.applyPackages(builder, mobileOptions, packageName, excludeOwn = true)
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        val next = builder.establish() ?: return false
        val previous = trafficBlocker
        trafficBlocker = next; blockerEstablishedAt = SystemClock.elapsedRealtimeNanos()
        runCatching { previous?.close() }
        return true
    }

    private fun failLocked(message: String) {
        initializing = true
        val requested = shouldArmFailureGuard(mobileOptions.guardOnFailure, ordinarySessionConnected && tun != null,
            trafficBlocker != null, stopping, proxyOnly)
        val blocked = requested && runCatching { installBlocker() }.getOrDefault(false)
        error = when {
            blocked -> "$message Трафик заблокирован. Переподключитесь или снимите блокировку в уведомлении или настройках."
            requested -> "$message Защиту от утечки включить не удалось."
            else -> message
        }
        state = "error"; broadcast()
        cleanup(keepBlocker = blocked)
        if (blocked) {
            foreground("Трафик заблокирован", blocked = true)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }
    private fun cleanup(keepBlocker: Boolean = false) {
        runCatching { wakeLease.stop() }
        rateMeter.reset(); lastRateLabel = null
        if (!keepBlocker) { stopNotificationRecovery(); closeBlocker() }
        poll?.cancel(); poll = null
        runCatching { apiConnection?.disconnect() }; apiConnection = null
        if (networkRegistered) runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        networkRegistered = false
        // Release Android's descriptor before waiting for native workers, as
        // the upstream Android client does. libbox owns its duplicated fd.
        runCatching { tun?.close() }; tun = null
        val server = command
        command = null
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        val previousConcord = concord
        concord = null
        runCatching { previousConcord?.close() }
        if (mihomoActive) {
            mihomoActive = false
            runCatching { MihomoNative.stop(proxyOnly) }
        }
        sidecar?.let { process ->
            runCatching {
                process.destroy()
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(3, TimeUnit.SECONDS)
                }
            }
        }
        sidecar = null
        sidecarLogs?.cancel(); sidecarLogs = null
        network = null; interfaceListener = null
        qwdttRecoveryDeadline = 0
        if (!proxyOnly) runCatching { setUnderlyingNetworks(null) }
        apiSecret = ""; started = 0
        initializing = false
    }
    private fun stopNotificationRecovery() {
        notifications.stop()
        notificationMonitor?.cancel()
        notificationMonitor = null
    }

    private companion object {
        const val NOTIFICATION_ID = 4001
        const val RESTORE_NOTIFICATION = "dev.sever.vpn.RESTORE_NOTIFICATION"
        const val REPLACED_TUN = "dev.sever.vpn.REPLACED_TUN"
        const val QWDTT_STARTUP_TIMEOUT = 120_000L
        const val QWDTT_ACCOUNT_STARTUP_TIMEOUT = 310_000L
        const val QWDTT_RECOVERY_TIMEOUT = 45_000L
        val proxyCore = Mutex()
        private val libboxLock = Any()
        private var libboxBase: File? = null
        private var libboxHadMemoryBudget = false
        private val xrayVersionLock = Mutex()
        private var xrayVerified = false
    }
    override fun onRevoke() {
        if (proxyOnly) { main.post { startup?.cancel() }; return }
        // Android has switched to another VPN (or the user disconnected in
        // Settings). Cancel startup/probes immediately and release our session
        // normally, so the next tap can take ownership back through prepare().
        main.post { requestStop() }
    }
    override fun onDestroy() {
        stopping = true
        if (proxyOnly) {
            scope.cancel()
            super.onDestroy()
            return
        }
        cleanup()
        if (wakeReceiverRegistered) runCatching { unregisterReceiver(wakeReceiver) }
        wakeReceiverRegistered = false
        if (replacementReceiverRegistered) runCatching { unregisterReceiver(replacementReceiver) }
        replacementReceiverRegistered = false
        scope.cancel()
        if (state != "error") state = "disconnected"
        broadcast()
        super.onDestroy()
    }
    override fun onTaskRemoved(rootIntent: Intent?) { /* Foreground service survives UI task removal. */ }

    private fun recoverNetwork(message: String) {
        if (sidecarLabel == "qWDTT") qwdttRecoveryDeadline = SystemClock.elapsedRealtime() + QWDTT_RECOVERY_TIMEOUT
        state = "connecting"; foreground(message); broadcast()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(next: Network) {
            if (!networkRegistered || stopping) return
            val changed = network != next
            network = next
            if (changed && state == "connected") recoverNetwork("Проверяем новую сеть…")
            updateInterface()
            if (changed && !initializing) resetCoreNetwork()
        }
        override fun onLinkPropertiesChanged(next: Network, properties: LinkProperties) {
            if (networkRegistered && !stopping && network == next) updateInterface()
        }
        override fun onLost(lost: Network) {
            if (!networkRegistered || stopping) return
            if (network == lost) {
                network = null; setUnderlyingNetworks(null); updateInterface(); resetCoreNetwork()
                if (state == "connected") recoverNetwork("Ожидаем сеть…")
            }
        }
        override fun onCapabilitiesChanged(next: Network, caps: NetworkCapabilities) {
            if (networkRegistered && !stopping && network == next) updateInterface()
        }
    }
    private fun registerNetwork() {
        networkRegistered = true
        connectivity.requestNetwork(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), networkCallback)
        // Seed a physical network before the asynchronous callback arrives.
        network = physicalNetwork()
    }
    private fun physicalNetwork(): Network? {
        fun physical(candidate: Network): Boolean {
            val caps = connectivity.getNetworkCapabilities(candidate) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        return connectivity.activeNetwork?.takeIf(::physical) ?: connectivity.allNetworks
            .filter(::physical).maxByOrNull {
                if (connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) 1 else 0
            }
    }
    private fun updateInterface() {
        val current = network
        val props = current?.let { connectivity.getLinkProperties(it) }
        val name = props?.interfaceName ?: ""
        val index = if (name.isNotEmpty()) runCatching { JavaInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1) else -1
        if (!proxyOnly) setUnderlyingNetworks(current?.let { arrayOf(it) })
        interfaceListener?.updateDefaultInterface(name, index, current?.let { connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false } ?: false, false)
    }

    override fun usePlatformAutoDetectInterfaceControl() = !proxyOnly
    override fun autoDetectInterfaceControl(fd: Int) { if (!protect(fd)) throw IllegalStateException() }
    override fun openTun(options: TunOptions): Int {
        check(!proxyOnly)
        if (prepare(this) != null) throw IllegalStateException()
        val builder = Builder().setSession("Lunaris client").setMtu(options.mtu)
        // Child cores cannot call VpnService.protect themselves. Excluding
        // this app's UID keeps its physical TCP/DNS sockets outside the tunnel.
        MobileOptionStore.applyPackages(builder, mobileOptions, packageName, excludeOwn = sidecar != null)
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        val addresses4 = options.inet4Address
        var has4 = false
        while (addresses4.hasNext()) { val p = addresses4.next(); builder.addAddress(p.address(), p.prefix()); has4 = true }
        val addresses6 = options.inet6Address
        var has6 = false
        while (addresses6.hasNext()) { val p = addresses6.next(); builder.addAddress(p.address(), p.prefix()); has6 = true }
        if (has4) builder.addRoute("0.0.0.0", 0)
        if (has6) builder.addRoute("::", 0)
        if (!has6) builder.addRoute("::", 0) // Capture and reject IPv6 rather than bypassing the VPN.
        if (options.dnsMode.value != Libbox.DNSModeDisabled) {
            val dns = options.dnsServerAddress
            while (dns.hasNext()) builder.addDnsServer(dns.next())
        }
        tun = builder.establish() ?: throw IllegalStateException()
        onRealTunEstablished()
        return tun!!.fd
    }
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) { interfaceListener = listener; updateInterface() }
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) { interfaceListener = null }
    override fun getInterfaces(): NetworkInterfaceIterator {
        val values = connectivity.allNetworks.mapNotNull { n ->
            val caps = connectivity.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            val props = connectivity.getLinkProperties(n) ?: return@mapNotNull null
            val j = JavaInterface.getByName(props.interfaceName) ?: return@mapNotNull null
            io.nekohasekai.libbox.NetworkInterface().apply {
                name = j.name; index = j.index; mtu = if (props.mtu > 0) props.mtu else j.mtu
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING or if (j.isLoopback) OsConstants.IFF_LOOPBACK else 0
                addresses = Strings(props.linkAddresses.map { it.toString() })
                dnsServer = Strings(props.dnsServers.mapNotNull { it.hostAddress })
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    else -> Libbox.InterfaceTypeOther
                }
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = values.hasNext()
            override fun next() = values.next()
        }
    }
    private class Strings(values: List<String>) : StringIterator {
        private val iterator = values.iterator()
        private val size = values.size
        override fun hasNext() = iterator.hasNext()
        override fun next() = iterator.next()
        override fun len() = size
    }
    override fun localDNSTransport(): LocalDNSTransport = object : LocalDNSTransport {
        override fun raw() = false
        override fun exchange(ctx: ExchangeContext, message: ByteArray) { ctx.errorCode(2) }
        override fun lookup(ctx: ExchangeContext, name: String, family: String) {
            try {
                val physical = network ?: throw IllegalStateException()
                val addresses = physical.getAllByName(name).filter { family != "ip4" || it is Inet4Address }.filter { family != "ip6" || it is Inet6Address }
                ctx.success(addresses.joinToString("\n") { it.hostAddress ?: "" })
            } catch (_: Exception) { ctx.errorCode(2) }
        }
    }
    override fun findConnectionOwner(protocol: Int, source: String, sourcePort: Int, dest: String, destPort: Int): ConnectionOwner = throw UnsupportedOperationException()
    override fun underNetworkExtension() = false
    override fun underAppStore() = false
    override fun includeAllNetworks() = false
    override fun readWIFIState(): WIFIState = Libbox.newWIFIState("", "")
    override fun clearDNSCache() {}
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {}
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun registerMyInterface(name: String) {}
    override fun usePlatformShell() = false
    override fun checkPlatformShell() { throw UnsupportedOperationException() }
    override fun openShellSession(user: PlatformUser, command: String, environ: StringIterator, term: String, rows: Int, cols: Int): ShellSession = throw UnsupportedOperationException()
    override fun lookupUser(username: String): PlatformUser = throw UnsupportedOperationException()
    override fun lookupSFTPServer(): String = throw UnsupportedOperationException()
    override fun readSystemSSHHostKey(): String = throw UnsupportedOperationException()
    override fun tailscaleHostname() = "Lunaris"
    override fun usePlatformBridge() = false
    override fun createBridge(options: BridgeOptions): BridgeSession = throw UnsupportedOperationException()
    override fun serviceStop() {
        if (stopping) return
        if (proxyOnly || !mobileOptions.guardOnFailure || !ordinarySessionConnected) { requestStop(); return }
        scope.launch { serial.withLock {
            if (!stopping && hasCore()) failLocked("Ядро VPN остановилось.")
        } }
    }
    override fun serviceReload() { throw UnsupportedOperationException() }
    override fun getSystemProxyStatus() = SystemProxyStatus()
    override fun setSystemProxyEnabled(enabled: Boolean) { throw UnsupportedOperationException() }
    override fun triggerNativeCrash() { throw UnsupportedOperationException() }
    override fun writeDebugMessage(message: String?) { /* Secrets must never reach Logcat. */ }
    override fun connectSSHAgent() = -1
}

/** Separate Go runtime and lifecycle for the FlClash VPN core. */
class ConcordVpnService : SeverVpnService()
class ConcordProxyProbeService : SeverVpnService(proxyOnly = true)
class MihomoVpnService : SeverVpnService()
class SingBoxProxyProbeService : SeverVpnService(proxyOnly = true)
class MihomoProxyProbeService : SeverVpnService(proxyOnly = true)
