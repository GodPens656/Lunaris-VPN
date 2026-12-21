package dev.sever.client

import androidx.compose.runtime.getValue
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
    val desktop: Boolean
    fun readAppearance(): String?
    fun saveAppearance(value: String)
    fun copySubscriptionLink(link: String)
    fun dateTime(epochSeconds: Double): String
    fun minimize() {}
    fun reveal() {}
    fun windowPreferences(minimize: Boolean, close: Boolean) {}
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

internal class LunarisModel(private val client: Client, private val scope: CoroutineScope) {
    var snapshot by mutableStateOf<JsonObject?>(null)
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
    private val commandGate = Mutex()
    private val pollWakeup = Channel<Unit>(Channel.CONFLATED)
    private var revision = 0
    private var lastUpdateCheck = 0L
    private val settingJobs = mutableMapOf<String, Job>()

    val settings: JsonObject
        get() = JsonObject(snapshot?.obj("settings").orEmpty() + connectionValues)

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
            snapshot = client.start()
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
                if (revision == captured && !commandGate.isLocked) snapshot = current
                if (importLink == null) {
                    importLink = (client.request("take_import_link") as? JsonPrimitive)?.contentOrNull
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
            if (lastUpdateCheck == 0L || now() - lastUpdateCheck >= 3_600_000) {
                checkUpdates(false, now())
            }
            // Wake even if the click landed just after a regular poll.
            val connecting = snapshot?.text("status") == "connecting"
            if (!connecting) fastPolls = 0
            val interval = if (connecting && fastPolls++ < 25) 80L else 900L
            if (withTimeoutOrNull(interval) { pollWakeup.receive() } != null) fastPolls = 0
        }
    }

    fun command(method: String, args: JsonObject = json(), after: (JsonElement) -> Unit = {}) {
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

    fun toggleConnection() {
        if (togglePending || busy) return
        togglePending = true
        scope.launch {
            try {
                settingJobs.values.toList().forEach { it.join() }
                commandGate.withLock {
                    busy = true
                    try { callAndApply("toggle", json()) } finally { busy = false }
                }
            } catch (error: Exception) {
                notify(fail(error))
            } finally {
                togglePending = false
            }
        }
    }

    private suspend fun callAndApply(method: String, args: JsonObject): JsonElement {
        revision++
        val result = client.request(method, args)
        if (result is JsonObject) {
            val next = result["snapshot"] as? JsonObject ?: result
            if ("settings" in next) {
                snapshot = next
                if (next.text("status") == "connecting") {
                    pollWakeup.trySend(Unit)
                }
            }
        }
        revision++
        return result
    }

    fun save(values: JsonObject, debounce: Boolean = false) {
        val keys = values.keys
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

    fun checkUpdates(manual: Boolean, now: Long) {
        if (updateChecking) return
        lastUpdateCheck = now
        updateChecking = true
        scope.launch {
            try {
                update = client.request("check_app_update") as? JsonObject
                if (manual && update == null) notify("Новых версий для вашей платформы нет.")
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
