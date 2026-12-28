package dev.sever.vpn

/** Activity results belong to a particular gesture, never to the latest process-wide callback.
 * All access is on Android's main looper. Nothing is persisted: a lost process may not connect. */
internal class VpnConsentReplies(private val nextId: () -> String = { java.util.UUID.randomUUID().toString() }) {
    private var request: Pair<String, (Boolean) -> Unit>? = null
    fun open(callback: (Boolean) -> Unit): String {
        val old = request
        val id = nextId()
        request = id to callback
        old?.second?.invoke(false)
        return id
    }
    fun pending(id: String?) = id != null && id == request?.first
    fun finish(id: String?, granted: Boolean) {
        if (!pending(id)) return
        val callback = request?.second
        request = null
        callback?.invoke(granted)
    }
    fun forget() { request = null }
}
