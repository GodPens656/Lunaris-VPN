package dev.sever.vpn

import com.follow.clash.core.FrameReceiver
import com.follow.clash.core.mobile.Mobile
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal fun obj(vararg pairs: Pair<String, Any>): JSONObject =
    JSONObject().apply { pairs.forEach { (key, value) -> put(key, value) } }

/** Version 1 of the pinned Concord core's JSON-RPC API. Pure request/response; no REST listener.
 * Frames/futures are bounded and tied to this particular native session. No raw profile, URL or
 * server error is logged or surfaced in UI; stale replies cannot fulfill a newer request. */
internal class ConcordRpc(
    private val open: (FrameReceiver) -> Long = Mobile::openSession,
    private val send: (Long, ByteArray) -> Boolean = Mobile::sendFrame,
    private val release: (Long) -> Unit = Mobile::closeSession,
) : AutoCloseable, FrameReceiver {
    private val ids = AtomicLong()
    private val closed = AtomicBoolean()
    private val released = AtomicBoolean()
    private val waiting = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
    private val handle = open(this).also { check(it != 0L) { "Concord недоступен." } }
    private var frameLimit = 1024 * 1024

    fun hello() {
        val result = call("core.hello", obj("protocol" to obj("min" to 1, "max" to 1),
            "client" to obj("name" to "Lunaris", "version" to "1")))
        check(result.getInt("protocol") == 1 && result.getJSONObject("server").getString("implementation") == "concord")
        frameLimit = result.getJSONObject("limits").getLong("maxMessage")
            .coerceIn(1024, 1024L * 1024).toInt()
        val platform = result.getJSONObject("platform")
        val features = platform.getJSONArray("capabilities")
        val capabilities = (0 until features.length()).map { features.getString(it) }.toSet()
        check(platform.getString("os") == "android" && capabilities.containsAll(setOf("tun.inherited", "host.protect")))
    }

    override fun onFrame(frame: ByteArray): Boolean {
        if (closed.get() || frame.size > 2 * 1024 * 1024) return false
        return runCatching {
            val reply = JSONObject(frame.decodeToString())
            if (reply.has("id")) {
                val waiter = waiting[reply.optLong("id", -1)] ?: return true
                if (reply.has("error") || reply.optJSONObject("result") == null)
                    waiter.completeExceptionally(IllegalStateException("Concord отклонил запрос."))
                else waiter.complete(reply.getJSONObject("result"))
            }
            true
        }.getOrDefault(false)
    }

    override fun onClosed() {
        closed.set(true)
        waiting.values.forEach { it.completeExceptionally(IllegalStateException("Сессия Concord закрыта.")) }
    }

    private fun cancel(id: Long) {
        if (!closed.get()) runCatching {
            send(handle, obj("jsonrpc" to "2.0", "method" to "\$/cancel", "params" to obj("id" to id))
                .toString().encodeToByteArray())
        }
    }

    fun call(method: String, params: JSONObject = JSONObject(), timeout: Long = 12_000, snapshot: Boolean = false): JSONObject {
        check(waiting.size < 48 && !closed.get())
        val id = ids.incrementAndGet()
        val future = CompletableFuture<JSONObject>()
        val req = obj("jsonrpc" to "2.0", "method" to method, "id" to id, "params" to params)
            .toString().encodeToByteArray()
        check(req.size <= frameLimit)
        waiting[id] = future
        var done = false
        try {
            check(!closed.get() && send(handle, req))
            val res = future.get(timeout, TimeUnit.MILLISECONDS)
            done = true
            return if (snapshot) res.getJSONObject("snapshot") else res
        } finally {
            waiting.remove(id)
            if (snapshot || !done) cancel(id)
        }
    }

    fun snapshot(method: String): JSONObject = call(method, obj("credit" to 0), 4000, snapshot = true)
    override fun close() {
        onClosed()
        if (released.compareAndSet(false, true)) release(handle)
    }
}
