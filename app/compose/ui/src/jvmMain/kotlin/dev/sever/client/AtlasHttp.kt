package dev.sever.client

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.CookieHandler
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException

internal class AtlasException(val problem: AtlasProblem) : IOException(problem.name)
internal class AtlasBody(val stream: InputStream, val length: Long = -1, private val release: () -> Unit = {}) : Closeable {
    override fun close() { try { stream.close() } finally { release() } }
}

/** Cancellation never touches a socket on the UI thread; bind/check close races safely. */
internal class AtlasGate {
    @Volatile var cancelled = false
        private set
    private var closer: (() -> Unit)? = null
    @Synchronized fun signal(): (() -> Unit)? { cancelled = true; return closer.also { closer = null } }
    @Synchronized fun bind(action: (() -> Unit)?) {
        if (cancelled && action != null) { action(); throw CancellationException() }
        closer = action
    }
    fun check() { if (cancelled) throw CancellationException() }
}

internal fun atlasReleaseLocation(u: URI, start: String): Boolean {
    if (!u.scheme.equals("https", true) || u.rawUserInfo != null || u.rawFragment != null || u.port !in setOf(-1, 443)) return false
    return when (u.host?.lowercase()) {
        "github.com" -> u.rawPath == URI(start).rawPath && u.rawQuery == null
        "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com" -> !u.rawPath.isNullOrBlank()
        else -> false
    }
}

private val noServerCredentials = object : Authenticator() {}
// JDK desktop has a per-connection authenticator (and a credential cache associated with it).
// Android's URLConnection lacks that API; neither Android app entry point registers a process authenticator.
private val authSetter = try {
    HttpURLConnection::class.java.getMethod("setAuthenticator", Authenticator::class.java)
} catch (_: NoSuchMethodException) { null }

/** Only an anonymous, public style archive is requested. No profile, country, referrer, token or cookie jar. */
internal fun atlasHttp(pack: AtlasPack, gate: AtlasGate): AtlasBody {
    if (pack.url != atlasUrl(pack.pixel)) throw AtlasException(AtlasProblem.Manifest)
    var uri = URI(pack.url)
    repeat(5) {
        gate.check()
        if (!atlasReleaseLocation(uri, pack.url)) throw AtlasException(AtlasProblem.Network)
        // Do not enlist another component's session cookies. Default in both app hosts is no handler.
        if (CookieHandler.getDefault() != null) throw AtlasException(AtlasProblem.Network)
        val c = uri.toURL().openConnection() as HttpsURLConnection // respect the system network/proxy route
        var handedOff = false
        try {
            if (authSetter != null) try { authSetter.invoke(c, noServerCredentials) }
            catch (_: ReflectiveOperationException) { throw AtlasException(AtlasProblem.Network) }
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.allowUserInteraction = false
            c.connectTimeout = 12_000
            c.readTimeout = 15_000
            c.requestMethod = "GET"
            c.setRequestProperty("Accept", "application/octet-stream")
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("User-Agent", "Lunaris-Atlas/1")
            gate.bind(c::disconnect)
            when (c.responseCode) {
                301, 302, 303, 307, 308 -> uri = try {
                    uri.resolve(c.getHeaderField("Location") ?: throw IOException())
                } catch (_: IllegalArgumentException) { throw AtlasException(AtlasProblem.Network) }
                404, 410 -> throw AtlasException(AtlasProblem.Unpublished)
                200 -> {
                    val encoding = c.contentEncoding
                    if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) throw AtlasException(AtlasProblem.Integrity)
                    val input = c.inputStream
                    val length = c.getHeaderField("Content-Length")?.let {
                        it.toLongOrNull() ?: throw AtlasException(AtlasProblem.Integrity)
                    } ?: -1L
                    handedOff = true
                    return AtlasBody(input, length, c::disconnect)
                }
                else -> throw IOException()
            }
        } finally { if (!handedOff) { gate.bind(null); c.disconnect() } }
    }
    throw AtlasException(AtlasProblem.Network)
}
