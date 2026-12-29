package dev.sever.client

import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

interface Client {
    suspend fun start(): JsonObject
    suspend fun request(method: String, args: JsonObject = JsonObject(emptyMap())): JsonElement
}

interface AppPlatform {
    val mobileVpnControls: MobileVpnControls? get() = null
    val desktop: Boolean
    val canMinimizeToTray: Boolean get() = false
    fun readAppearance(): String?
    fun saveAppearance(value: String)
    suspend fun storeAppearanceDefaults(value: String) {
        saveAppearance(value)
        // The desktop writer treats failures as best-effort during ordinary customization.
        check(readAppearance() == value)
    }
    fun copySubscriptionLink(link: String)
    // Clipboard is read only after an explicit user tap, never during startup or polling.
    fun readImportClipboard(): String? = null
    val canReadImportQr: Boolean get() = false
    val canCaptureImportQr: Boolean get() = false
    fun readImportQr(camera: Boolean, result: (String?) -> Unit) { result(null) }
    fun dateTime(epochSeconds: Double): String
    fun minimize() {}
    fun reveal() {}
    fun quitForUpdate() {}
    fun windowPreferences(minimize: Boolean, close: Boolean) {}
    fun chooseWindowsExecutables(result: (List<String>) -> Unit) {}
}

internal fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
internal fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: json()
internal fun JsonObject.array(key: String) = this[key] as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.objects(key: String) = array(key).mapNotNull { it as? JsonObject }
internal fun JsonObject.strings(key: String) = array(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
internal fun json(vararg values: Pair<String, JsonElement>) = JsonObject(mapOf(*values))
internal fun arg(key: String, value: String) = json(key to JsonPrimitive(value))
internal fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

// Send only the build identity; changing Lite mode in Appearance must not switch update channels.
internal fun appUpdateArgs(lite: Boolean, version: String? = null): JsonObject = buildJsonObject {
    if (lite) put("edition", "lite") // absence keeps compatibility with the standard backend
    if (version != null) put("version", version)
}

internal fun updateForBuild(candidate: JsonObject?, lite: Boolean): JsonObject? =
    candidate?.takeIf { !lite || it.text("edition") == "lite" } // fail closed with an older backend

// Build list order outside composition. Keep rows stationary while probes arrive.
internal class ServerRows(state: JsonObject, previous: ServerRows?) {
    private val source = state.text("server_source") ?: "manual"
    private val raw = state.array("profiles")
    private val latency = state.obj("latency")
    private val measuring = state.flag("measuring")
    private val sameProfiles = previous != null && previous.raw == raw
    val all: List<JsonObject> = if (sameProfiles) previous!!.all else state.objects("profiles")
    val scoped: List<JsonObject> = if (sameProfiles && previous?.source == source) previous.scoped
        else if (source == "all") all else all.filter { (it.text("source_id") ?: "manual") == source }
    val sorted: List<JsonObject> = when {
        previous != null && previous.scoped === scoped &&
            (measuring || (!previous.measuring && previous.latency == latency)) -> previous.sorted
        latency.isEmpty() -> scoped
        else -> scoped.map { row ->
            val key = row.text("key").orEmpty()
            row to ((latency[key] as? JsonObject)?.number("milliseconds") ?: Double.POSITIVE_INFINITY)
        }.sortedBy { it.second }.map { it.first }
    }
}

internal class LunarisModel(private val client: Client, private val scope: CoroutineScope) {
    var serverRows by mutableStateOf<ServerRows?>(null)
        private set
    var snapshot by mutableStateOf<JsonObject?>(null, referentialEqualityPolicy())
        private set
    var startupError by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var togglePending by mutableStateOf(false)
        private set
    var siteChecking by mutableStateOf(false)
        private set
    var subscriptionUpdates by mutableStateOf(emptySet<String>())
        private set
    var updateChecking by mutableStateOf(false)
        private set
    var coreVersionsOpen by mutableStateOf(false)
        private set
    var coreVersionsRequesting by mutableStateOf(false)
        private set
    var coreVersionsRequestFailed by mutableStateOf(false)
        private set
    val coreVersionsChecking: Boolean get() = coreVersionsRequesting ||
        (!coreVersionsRequestFailed && snapshot?.obj("core_versions")?.text("status") == "checking")

    fun openCoreVersions() {
        coreVersionsOpen = true
        if (!coreVersionsChecking) checkCoreVersions()
    }

    fun closeCoreVersions() { coreVersionsOpen = false }

    fun checkCoreVersions() {
        if (coreVersionsChecking || resetPending) return
        coreVersionsRequestFailed = false
        coreVersionsRequesting = true
        scope.launch {
            try {
                commandGate.withLock {
                    val result = callAndApply("check_core_versions", json())
                    val next = (result as? JsonObject)?.let { it["snapshot"] as? JsonObject ?: it }
                    check(next?.get("settings") is JsonObject && next.obj("core_versions").text("status") in
                        listOf("checking", "done", "error"))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Do not display stale successful results or native diagnostics on malformed responses.
                coreVersionsRequestFailed = true
            } finally {
                coreVersionsRequesting = false
                pollWakeup.trySend(Unit)
            }
        }
    }
    var qwdttVkLoggedIn by mutableStateOf(false)
        private set
    var qwdttVkBusy by mutableStateOf(false)
        private set
    var siteResults by mutableStateOf<JsonArray?>(null)
        private set
    var update by mutableStateOf<JsonObject?>(null)
    var importLink by mutableStateOf<String?>(null)
    var connectionValues by mutableStateOf<Map<String, JsonElement>>(emptyMap())
        private set
    var settingsErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var retry by mutableIntStateOf(0)
        private set
    var resetPending by mutableStateOf(false)
        private set
    var resetError by mutableStateOf<String?>(null)
        private set
    var settingsGeneration by mutableIntStateOf(0)
        private set
    // Selection belongs to the explicit tap in this UI session, never to the mere presence
    // of an installed package. A different core selection, cancellation or reset disarms it.
    var concordCommand by mutableStateOf<String?>(null)
        private set
    var concordRequestError by mutableStateOf<String?>(null)
        private set
    private var concordSerial = 0L
    private var selectConcordAfterDownload = false

    private fun disarmConcord() {
        selectConcordAfterDownload = false
    }

    private val connectionAttempts = ConnectionAttemptTracker()
    var lastConnectionReport by mutableStateOf<ConnectionAttemptReport?>(null)
        private set

    private suspend fun prepareSnapshot(next: JsonObject, pollRevision: Int? = null) {
        val old = snapshot
        val rows = serverRows
        fun prepare() = if (old == next) null else ServerRows(next, rows)
        val prepared = if (next.array("profiles").size < 32 && (old?.array("profiles")?.size ?: 0) < 32)
            prepare() else withContext(Dispatchers.Default) { prepare() }
        if (pollRevision != null && (revision != pollRevision || commandGate.isLocked)) return
        if (prepared != null) {
            serverRows = prepared
            acceptSnapshot(next)
        }
    }

    private fun acceptSnapshot(next: JsonObject) {
        connectionAttempts.observe(snapshot, next)
        lastConnectionReport = connectionAttempts.last
        snapshot = next
        if (!selectConcordAfterDownload || concordCommand != null) return
        val transfer = next.concordTransfer() ?: run { disarmConcord(); return }
        when (transfer.phase) {
            ConcordPhase.Installed -> {
                disarmConcord()
                if (!resetPending) save("core", JsonPrimitive("concord"))
            }
            ConcordPhase.Downloading -> Unit
            else -> disarmConcord()
        }
    }

    fun leaveConcordSettings() = disarmConcord() // an in-flight download may safely finish without switching cores

    fun chooseConcord() {
        if (resetPending || concordCommand != null) return
        val current = snapshot?.concordTransfer()
        if (current?.cancelling == true) return
        when (current?.phase) {
            null, ConcordPhase.Unavailable -> {
                notify(current?.message ?: concordUnavailableHint)
                return
            }
            ConcordPhase.Installed -> { concordRequestError = null; save("core", JsonPrimitive("concord")); return }
            ConcordPhase.Downloading -> {
                // A download can outlive a screen or the original selection. Only a fresh
                // explicit tap is allowed to arm selection in that case.
                selectConcordAfterDownload = true
                concordRequestError = null
                return
            }
            else -> Unit
        }
        concordRequestError = null
        selectConcordAfterDownload = true
        sendConcordCommand("install")
    }

    fun cancelConcord() {
        val transfer = snapshot?.concordTransfer()
        if (concordCommand == "cancel" || transfer?.cancelling == true || resetPending ||
            (concordCommand != "install" && transfer?.phase != ConcordPhase.Downloading)) return
        disarmConcord() // also prevents a completion racing with the cancel from selecting it
        concordRequestError = null
        sendConcordCommand("cancel")
    }

    private fun sendConcordCommand(kind: String) {
        val token = ++concordSerial
        concordCommand = kind
        scope.launch {
            try {
                commandGate.withLock {
                    if (token != concordSerial) return@withLock
                    val result = callAndApply(if (kind == "install") "install_concord" else "cancel_concord", json())
                    val verified = (result as? JsonObject)?.let { it["snapshot"] as? JsonObject ?: it }
                    check(verified?.concordTransfer() != null && verified["settings"] is JsonObject) {
                        "Не удалось получить состояние установки. Перейдите к выбору ядра и повторите попытку."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token == concordSerial) {
                    disarmConcord()
                    concordRequestError = fail(e)
                }
            } finally {
                if (token == concordSerial) {
                    concordCommand = null
                    // A tiny download may already have completed in the command response.
                    snapshot?.let(::acceptSnapshot)
                    pollWakeup.trySend(Unit)
                }
            }
        }
    }

    private val commandGate = Mutex()
    private val pollWakeup = Channel<Unit>(Channel.CONFLATED)
    private var revision = 0
    private var lastUpdateCheck = 0L
    private val settingJobs = mutableMapOf<String, Job>()

    val settings: JsonObject by derivedStateOf {
        JsonObject(snapshot?.obj("settings").orEmpty() +
            ("automatic_core" to (if ("core" in connectionValues) JsonPrimitive(false) else snapshot?.get("automatic_core") ?: JsonPrimitive(false))) + connectionValues)
    }

    private fun idleForReset() = snapshot?.allowsSettingsReset() == true && !togglePending &&
        !siteChecking && subscriptionUpdates.isEmpty() && !qwdttVkBusy && concordCommand == null &&
        snapshot?.concordTransfer()?.phase != ConcordPhase.Downloading
    val canResetSettings: Boolean get() = !resetPending && !busy && idleForReset()
    fun clearResetError() { resetError = null }

    fun resetSettings(restoreLocal: suspend () -> List<String>, onFinished: () -> Unit) {
        if (!canResetSettings) return
        disarmConcord()
        concordRequestError = null
        resetPending = true
        resetError = null
        scope.launch {
            try {
                // Older debounced writes must finish before the reset, not after it.
                settingJobs.values.toSet().forEach { it.join() }
                commandGate.withLock {
                    check(idleForReset()) { resetUnavailableHint }
                    busy = true
                    try {
                        callAndApply("reset_settings", json())
                        connectionValues = emptyMap()
                        settingsErrors = emptyMap()
                        val notRestored = try { restoreLocal() } finally { settingsGeneration++ }
                        onFinished()
                        notify(if (notRestored.isEmpty()) "Настройки сброшены."
                            else "Настройки подключения сброшены. Не удалось восстановить: " +
                                notRestored.joinToString(", ") + ". Повторите сброс.")
                    } finally { busy = false }
                }
            } catch (error: Exception) {
                resetError = fail(error)
            } finally { resetPending = false }
        }
    }

    fun retry() { retry++ }
    fun clearNotice(message: String) { if (notice == message) notice = null }
    fun notify(message: String) { notice = message }

    private fun fail(error: Throwable): String {
        if (error is CancellationException) throw error
        return if (error is LinkageError) "Не удалось загрузить нативный бэкенд." else
            error.message ?: "Не удалось выполнить операцию."
    }

    suspend fun poll(now: () -> Long) {
        startupError = null
        try {
            val initial = client.start()
            // Android's engine can outlive the Activity and its Binder. Let
            // the first poll below populate the button from the live service.
            if (initial.text("platform") != "android") prepareSnapshot(initial)
            refreshQwdttVkStatus()
        } catch (error: Exception) {
            startupError = fail(error)
            return
        } catch (error: LinkageError) {
            startupError = fail(error)
            return
        }
        var fastPolls = 0
        while (true) {
            val captured = revision
            try {
                val current = client.request("snapshot") as JsonObject
                if (revision == captured && !commandGate.isLocked) prepareSnapshot(current, captured)
                if (importLink == null) {
                    importLink = (client.request("take_import_link") as? JsonPrimitive)?.contentOrNull
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (snapshot == null) startupError = fail(error)
            }
            if (lastUpdateCheck == 0L || now() - lastUpdateCheck >= 3_600_000) {
                checkUpdates(false, now())
            }
            // Wake even if the click landed just after a regular poll.
            val connecting = snapshot?.text("status") == "connecting"
            if (!connecting) fastPolls = 0
            val interval = when {
                connecting && (snapshot?.array("profiles")?.size ?: 0) >= 100 -> 250L
                connecting && fastPolls++ < 25 -> 80L
                snapshot?.concordTransfer()?.phase == ConcordPhase.Downloading || coreVersionsChecking -> 300L
                else -> 900L
            }
            if (withTimeoutOrNull(interval) { pollWakeup.receive() } != null) fastPolls = 0
        }
    }

    fun command(method: String, args: JsonObject = json(), after: (JsonElement) -> Unit = {}) {
        if (resetPending) return
        scope.launch {
            try {
                if (method in listOf("select", "select_auto_server", "measure")) {
                    settingJobs.values.toList().forEach { it.join() }
                }
                val result = commandGate.withLock {
                    busy = true
                    try { callAndApply(method, args) } finally { busy = false }
                }
                after(result)
            } catch (error: Exception) {
                notify(fail(error))
            }
        }
    }

    fun toggleConnection() = toggleConnection(null)

    // Lite may provide a preformatted local message: a native command error can contain
    // raw configuration or a backend implementation detail. Standard callers retain their behavior.
    fun toggleConnection(failureMessage: String?) = runConnectionAction(failureMessage, null)

    fun retryConnection(expectedCode: String) = runConnectionAction(liteConnectionFailure(expectedCode), expectedCode)

    private fun runConnectionAction(failureMessage: String?, retryErrorCode: String?) {
        if (togglePending || busy || resetPending) return
        // Capture the intent the button displayed, even if polling updates the
        // state while settings are being saved. A second tap must never invert it.
        val action = if (retryErrorCode != null) {
            val current = snapshot ?: return
            if (current.text("status") != "error" || connectionErrorCode(current) != retryErrorCode) return
            if (retryErrorCode == "disconnect_failed") "disconnect" else "connect"
        } else if (snapshot?.text("platform") != "android") "toggle" else when (snapshot?.text("status")) {
            "connected", "connecting" -> "disconnect"
            "disconnected", "error" -> "connect"
            else -> return
        }
        togglePending = true
        scope.launch {
            var attemptStarted = false
            try {
                settingJobs.values.toList().forEach { it.join() }
                commandGate.withLock {
                    busy = true
                    try {
                        if (action == "connect" || retryErrorCode != null) {
                            val current = callAndApply("snapshot", json()) as JsonObject
                            if (retryErrorCode != null &&
                                (current.text("status") != "error" || connectionErrorCode(current) != retryErrorCode))
                                return@withLock
                            if (action == "connect" && current.text("status") !in listOf("disconnected", "error"))
                                return@withLock
                        }
                        val current = snapshot
                        if (current != null && (action == "connect" || action == "toggle") &&
                            current.text("status") in listOf("disconnected", "error")) {
                            connectionAttempts.begin(current)
                            lastConnectionReport = connectionAttempts.last
                            attemptStarted = true
                        }
                        callAndApply(action, json())
                    } finally { busy = false }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (attemptStarted) snapshot?.let {
                    connectionAttempts.commandFailed(it)
                    lastConnectionReport = connectionAttempts.last
                }
                notify(failureMessage ?: fail(error))
            } finally {
                togglePending = false
            }
        }
    }

    private suspend fun callAndApply(method: String, args: JsonObject): JsonElement {
        revision++
        val result = client.request(method, args)
        val next = (result as? JsonObject)?.let { it["snapshot"] as? JsonObject ?: it }
        if (method == "reset_settings") {
            check(next?.get("settings") is JsonObject && next.text("status") != null) {
                "Не удалось подтвердить сброс настроек."
            }
        }
        if (next != null && next["settings"] is JsonObject) {
            prepareSnapshot(next)
            if (next.text("status") == "connecting") pollWakeup.trySend(Unit)
        }
        revision++
        return result
    }

    fun save(values: JsonObject, debounce: Boolean = false) {
        if (resetPending) return
        val keys = values.keys
        if ("core" in keys || "automatic_core" in keys) {
            disarmConcord()
            concordRequestError = null
        }
        keys.forEach { settingJobs[it]?.cancel() }
        connectionValues = connectionValues + values
        settingsErrors = settingsErrors - keys
        val job = scope.launch {
            if (debounce) delay(500)
            try {
                commandGate.withLock { callAndApply("settings", values) }
            } catch (error: Exception) {
                val message = fail(error)
                // Keep invalid text editable, but roll failed switches and lists back
                // to the saved settings that the next connection will actually use.
                if (debounce) settingsErrors = settingsErrors + keys.associateWith { message }
                else notify(message)
            } finally {
                if (keys.all { connectionValues[it] == values[it] } && keys.none { it in settingsErrors }) {
                    connectionValues = connectionValues - keys
                }
            }
        }
        keys.forEach { key -> settingJobs[key] = job }
        job.invokeOnCompletion { keys.forEach { key -> if (settingJobs[key] === job) settingJobs.remove(key) } }
    }

    fun save(key: String, value: JsonElement, debounce: Boolean = false) =
        save(json(key to value), debounce)

    fun updateSubscription(id: String, after: () -> Unit = {}) {
        if (id in subscriptionUpdates || "all" in subscriptionUpdates) return
        subscriptionUpdates = subscriptionUpdates + id
        scope.launch {
            try {
                callAndApply(if (id == "all") "update_all" else "update_subscription",
                    if (id == "all") json() else arg("id", id))
                after()
            } catch (error: Exception) {
                notify(fail(error))
            } finally {
                subscriptionUpdates = subscriptionUpdates - id
            }
        }
    }

    suspend fun previewSubscriptionReplacement(id: String, url: String): SubscriptionUrlPreview =
        SubscriptionUrlPreview.read(client.request("preview_subscription_url",
            json("id" to JsonPrimitive(id), "url" to JsonPrimitive(url))))

    suspend fun applySubscriptionReplacement(id: String, ticket: String): Int = commandGate.withLock {
        check(!resetPending)
        val reply = callAndApply("apply_subscription_url",
            json("id" to JsonPrimitive(id), "ticket" to JsonPrimitive(ticket))) as? JsonObject
        check(reply != null && reply.flag("saved") && reply.obj("snapshot")["settings"] is JsonObject)
        (reply["count"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: error("invalid response")
    }

    fun discardSubscriptionReplacement(id: String, ticket: String) {
        scope.launch {
            try { client.request("discard_subscription_url", json("id" to JsonPrimitive(id), "ticket" to JsonPrimitive(ticket))) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Unconfirmed candidates also expire in the backend. */ }
        }
    }

    fun copySubscriptionLink(id: String, copy: (String) -> Unit) {
        scope.launch {
            try {
                val link = (client.request("get_subscription_link", arg("id", id)) as? JsonPrimitive)?.contentOrNull
                    ?: error("Ссылка подписки недоступна.")
                try { copy(link) } catch (_: Exception) { error("Не удалось записать ссылку в буфер обмена.") }
                notify("Ссылка подписки скопирована.")
            } catch (error: Exception) {
                notify(fail(error))
            }
        }
    }

    fun importServers(text: String, onResult: (JsonObject) -> Unit, onError: (String) -> Unit) {
        if (resetPending) { onError("Дождитесь сброса настроек."); return }
        scope.launch {
            try {
                val result = commandGate.withLock {
                    busy = true
                    try { callAndApply("import", arg("text", text)) as JsonObject }
                    finally { busy = false }
                }
                onResult(result)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                onError(importSafeError(fail(error)))
            }
        }
    }

    // Only the explicit "Подключиться" action uses this. Never use a toggle:
    // an already connected client must not get disconnected by an import result.
    fun connectAfterImport() {
        if (resetPending || togglePending || busy) return
        togglePending = true
        scope.launch {
            try {
                settingJobs.values.toList().forEach { it.join() }
                commandGate.withLock {
                    busy = true
                    try {
                        val current = callAndApply("snapshot", json()) as JsonObject
                        if (current.text("status") in listOf("disconnected", "error")) {
                            callAndApply("connect", json())
                        }
                    } finally { busy = false }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                notify("Не удалось подключиться. Проверьте выбранный сервер.")
            } finally { togglePending = false }
        }
    }

    fun importSubscription(args: JsonObject, onResult: (JsonObject) -> Unit, onError: (String, Boolean) -> Unit) {
        if (resetPending) { onError("Дождитесь сброса настроек.", false); return }
        scope.launch {
            val previous = snapshot?.objects("subscriptions")?.mapNotNull { it.text("id") }?.toSet().orEmpty()
            try {
                val result = commandGate.withLock {
                    busy = true
                    try { callAndApply("add_subscription", args) as JsonObject }
                    finally { busy = false }
                }
                val added = result.objects("subscriptions").firstOrNull { it.text("id") !in previous }
                if (added != null && (added.number("count") ?: 0.0) > 0) onResult(added)
                else onError("В подписке пока нет доступных серверов.", added != null)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // The backend may retain a newly created subscription when refresh fails.
                // Do not encourage repeated creation of the same empty subscription.
                val after = try {
                    commandGate.withLock { callAndApply("snapshot", json()) as JsonObject }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
                val saved = after?.objects("subscriptions")?.any { it.text("id") !in previous } == true
                onError(importSafeError(fail(error)), saved)
            }
        }
    }

    fun addSubscription(args: JsonObject, onError: (String) -> Unit, after: () -> Unit) {
        scope.launch {
            try {
                callAndApply("add_subscription", args)
                after()
                notify("Подписка добавлена.")
            } catch (error: Exception) {
                onError(fail(error))
            }
        }
    }

    suspend fun publicIp(): JsonObject? = try {
        (client.request("public_ip") as? JsonObject)?.takeIf { !it.text("ip").isNullOrBlank() }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    fun checkSite(site: String = "") {
        if (siteChecking) return
        siteChecking = true
        scope.launch {
            try {
                siteResults = client.request("check_http_sites", arg("site", site)) as? JsonArray
            } catch (error: Exception) {
                notify(fail(error))
            } finally {
                siteChecking = false
            }
        }
    }

    fun downloadUpdate(candidate: JsonObject, onInstallerStarted: () -> Unit = {}) {
        if (busy) return
        if (candidate != update || updateForBuild(candidate, buildEditionIsLite) == null) {
            update = null
            notify("Проверьте наличие обновления ещё раз.")
            return
        }
        val automatic = candidate.flag("automatic_install")
        val args = JsonObject(appUpdateArgs(buildEditionIsLite, candidate.text("version").orEmpty()) +
            if (automatic) mapOf("confirm_install" to JsonPrimitive(true)) else emptyMap())
        command("download_app_update", args) { result ->
            update = null
            if (automatic && (result as? JsonObject)?.flag("installer_started") == true) {
                notify("Подпись проверена. Запускаем установку и перезапускаем Lunaris.")
                onInstallerStarted()
            }
        }
    }

    fun checkUpdates(manual: Boolean, now: Long) {
        if (updateChecking) return
        lastUpdateCheck = now
        updateChecking = true
        scope.launch {
            try {
                val candidate = client.request("check_app_update", appUpdateArgs(buildEditionIsLite)) as? JsonObject
                update = updateForBuild(candidate, buildEditionIsLite)
                if (manual && update == null) notify(
                    if (buildEditionIsLite) "Новой Lite-сборки для вашей платформы нет."
                    else "Новых версий для вашей платформы нет."
                )
            } catch (error: Exception) {
                if (manual) notify(fail(error))
            } finally {
                updateChecking = false
            }
        }
    }

    fun refreshQwdttVkStatus() {
        scope.launch {
            runCatching { client.request("qwdtt_vk_status") as? JsonObject }
                .onSuccess { result -> if (result != null) qwdttVkLoggedIn = result.flag("logged_in") }
        }
    }

    fun loginQwdttVk() {
        if (qwdttVkBusy) return
        qwdttVkBusy = true
        scope.launch {
            try {
                val result = client.request("qwdtt_vk_login") as? JsonObject
                qwdttVkLoggedIn = result?.flag("logged_in") ?: true
                notify("Вход в аккаунт VK выполнен.")
            } catch (error: Exception) {
                refreshQwdttVkStatus()
                notify(fail(error))
            } finally {
                qwdttVkBusy = false
            }
        }
    }

    fun logoutQwdttVk() {
        if (qwdttVkBusy) return
        qwdttVkBusy = true
        scope.launch {
            try {
                client.request("qwdtt_vk_logout")
                qwdttVkLoggedIn = false
                notify("Сессия VK очищена.")
            } catch (error: Exception) {
                notify(fail(error))
            } finally {
                qwdttVkBusy = false
            }
        }
    }
}
