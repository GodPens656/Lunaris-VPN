package dev.sever.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import java.io.File

/** Owns one proxy-only core lease per engine. Runs on the UI looper. */
internal class ProxyProbeBinding(private val context: Context, private val handler: Handler) {
    private val active = mutableMapOf<String, Session>()
    private val cancelled = LinkedHashSet<String>()

    fun start(id: String, config: String, url: String, mihomo: Boolean, qwdtt: Boolean, ready: (String?) -> Unit) {
        if (cancelled.remove(id)) { ready("Проверка отменена"); return }
        val core = runCatching { coreProcessId(org.json.JSONObject(config)) }.getOrNull()
        if (core == null || (core == "mihomo") != mihomo) { ready("Неверная конфигурация ядра проверки"); return }
        active[core]?.let { close(it, "Проверка заменена новым запуском") }
        val type = when (core) {
            "concord" -> ConcordProxyProbeService::class.java
            "mihomo" -> MihomoProxyProbeService::class.java
            else -> SingBoxProxyProbeService::class.java
        }
        val session = Session(id, core, config, url, ready)
        active[core] = session
        session.bound = runCatching {
            context.bindService(Intent(context, type), session, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (session.bound) handler.postDelayed(session.timeout, if (qwdtt) 136_000 else 30_000)
        else close(session)
    }

    fun stop(id: String) {
        val session = active.values.firstOrNull { it.id == id }
        if (session != null) close(session)
        else {
            // A cancellation can arrive before a queued start reaches the UI looper.
            cancelled.add(id)
            if (cancelled.size > 16) cancelled.remove(cancelled.first())
        }
    }

    fun close() = active.values.toList().forEach { close(it) }

    private fun close(session: Session, reason: String = "Не удалось запустить прокси-сервис Android") {
        if (active[session.core] !== session) return
        active.remove(session.core)
        session.close(reason)
    }

    private inner class Session(
        val id: String, val core: String, private var config: String?, private val url: String,
        private var ready: ((String?) -> Unit)?,
    ) : ServiceConnection {
        var bound = false
        private var service: Messenger? = null
        val timeout = Runnable {
            close(this, "Истекло время запуска прокси-сервиса Android")
        }
        private val reply = Messenger(Handler(handler.looper) { message ->
            if (active[core] === this && message.what == READY) {
                handler.removeCallbacks(timeout)
                if (message.arg1 == 1) report(null)
                else close(this, message.data.getString("error") ?: "Прокси-сервис Android остановился")
            }
            true
        })

        private fun report(error: String?) {
            val callback = ready
            ready = null
            callback?.invoke(error)
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (active[core] !== this) return
            val document = config ?: return
            config = null
            try {
                val file = File.createTempFile("probe-", ".json", context.cacheDir)
                try {
                    file.writeText(document)
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                        file.delete()
                        service = Messenger(binder).also { core ->
                            core.send(Message.obtain(null, START).apply {
                                data = Bundle().apply {
                                    putString("id", id)
                                    putString("probe_url", url)
                                    putParcelable("config", descriptor)
                                }
                                replyTo = reply
                            })
                        }
                    }
                } finally {
                    file.delete()
                }
            } catch (_: Exception) { close(this) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            close(this)
        }
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

        fun close(reason: String) {
            handler.removeCallbacks(timeout)
            runCatching { service?.send(Message.obtain(null, STOP).apply { data.putString("id", id) }) }
            if (bound) runCatching { context.unbindService(this) }
            report(reason)
        }
    }

    companion object {
        const val START = 1
        const val STOP = 2
        const val READY = 3
    }
}
