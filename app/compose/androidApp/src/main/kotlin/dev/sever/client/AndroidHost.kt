package dev.sever.client

import android.app.Activity
import android.content.Context
import android.os.Looper
import dev.sever.vpn.NativeBridge
import org.json.JSONObject
import java.io.File

/** Main-process owner shared by launcher, Quick Settings and the foreground transition.
 * Creating a listener never initializes Rust, opens the vault, or starts the tunnel. */
object AndroidHost {
    @Volatile private var bridge: NativeBridge? = null
    private val users = mutableSetOf<Any>()
    internal var existingClient: Client? = null
        private set

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper())

    internal fun acquire(ctx: Context, owner: Any): NativeBridge {
        checkMain()
        users.add(owner)
        return bridge ?: NativeBridge(ctx.applicationContext).also { bridge = it }
    }

    internal fun forActivity(activity: Activity): NativeBridge =
        acquire(activity, activity).also { it.attachActivity(activity) }

    internal fun release(owner: Any) {
        checkMain()
        users.remove(owner)
        if (users.isEmpty()) {
            if (existingClient == null) {
                bridge?.close()
                bridge = null
            } else bridge?.unbindIfIdle()
        }
    }

    internal fun dataDirectory(ctx: Context): File {
        val root = ctx.filesDir
        val paths = listOf(File(root, "sever"), File(root.parentFile, "app_flutter/sever"), File(root, "flet/sever"))
        return paths.firstOrNull { File(it, "state.enc").isFile } ?: paths.first()
    }

    internal fun client(ctx: Context): Client {
        checkMain()
        check(bridge != null) // acquire a process-local owner first
        return existingClient ?: NativeEngine.client(dataDirectory(ctx).absolutePath, bridge = this)
            .also { existingClient = it }
    }

    @Suppress("unused") // stable JNI entry point
    fun call(method: String, arguments: String): String {
        check(Looper.myLooper() != Looper.getMainLooper())
        return bridge?.call(method, arguments)
            ?: JSONObject().put("error", "Откройте интерфейс Lunaris client.").toString()
    }
}
