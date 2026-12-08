package dev.sever.vpn

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class VkTurnCreds(
    val username: String,
    val password: String,
    val urls: List<String>,
)

enum class VkAuthScreenMode {
    LOGIN,
    JOIN_CALL,
}

private object VkAuthJoinScripts {
    fun joinUrlCandidates(hash: String): List<String> = listOf(
        "https://m.vk.ru/call/join/$hash",
        "https://vk.ru/call/join/$hash",
        "https://m.vk.com/call/join/$hash",
        "https://vk.com/call/join/$hash",
    )

    const val INTERCEPTOR = """
        (function() {
            if (window.__wdtt_vk_auth_installed) return;
            window.__wdtt_vk_auth_installed = true;

            function emitNormalized(username, credential, urls) {
                if (!username || !credential || !urls || !urls.length) return;
                try {
                    window.WdttVkAuth.onTurnServer(JSON.stringify({
                        username: String(username),
                        credential: String(credential),
                        urls: urls
                    }));
                } catch(e) {}
            }

            function extractUrls(raw) {
                var list = Array.isArray(raw) ? raw : (typeof raw === 'string' ? [raw] : []);
                var out = [];
                for (var i = 0; i < list.length; i++) {
                    var s = String(list[i] || '').trim();
                    if (!s) continue;
                    var lower = s.toLowerCase();
                    if (lower.indexOf('stun:') === 0 || lower.indexOf('stuns:') === 0) continue;
                    if (lower.indexOf('turns:') === 0) {
                        s = 'turns:' + s.slice(6).replace(/^\/\//, '');
                    } else if (lower.indexOf('turn:') === 0) {
                        s = 'turn:' + s.slice(5).replace(/^\/\//, '');
                    }
                    out.push(s);
                }
                return out;
            }

            function findTurn(node, underTurnKey) {
                if (!node || typeof node !== 'object') return false;
                if (Array.isArray(node)) {
                    for (var i = 0; i < node.length; i++) {
                        if (findTurn(node[i], underTurnKey)) return true;
                    }
                    return false;
                }
                var user = typeof node.username === 'string' ? node.username.trim() : '';
                var pass = typeof node.credential === 'string' ? node.credential.trim()
                    : (typeof node.password === 'string' ? node.password.trim() : '');
                if (user && pass) {
                    var urls = extractUrls(node.urls || node.url);
                    var hasTurn = urls.some(function(u) { return /^turns?:/i.test(u); });
                    if (urls.length > 0 && (underTurnKey || hasTurn)) {
                        emitNormalized(user, pass, urls);
                        return true;
                    }
                }
                var priority = ['turn_server', 'turnServer', 'turn_servers', 'turnServers', 'ice_servers', 'iceServers'];
                for (var p = 0; p < priority.length; p++) {
                    if (node[priority[p]] && findTurn(node[priority[p]], true)) return true;
                }
                var keys = Object.keys(node);
                for (var k = 0; k < keys.length; k++) {
                    var key = keys[k];
                    if (priority.indexOf(key) !== -1) continue;
                    if (findTurn(node[key], false)) return true;
                }
                return false;
            }

            function captureText(text) {
                if (typeof text !== 'string' || text.length < 16) return;
                var lower = text.toLowerCase();
                if (lower.indexOf('turn_server') === -1 && lower.indexOf('turnserver') === -1 &&
                    lower.indexOf('iceserver') === -1 && lower.indexOf('ice_server') === -1 &&
                    lower.indexOf('turn:') === -1 && lower.indexOf('turns:') === -1) return;
                var raw = text.trim().replace(/^<!--\s*/, '').replace(/^for\s*\(;;\);\s*/, '').replace(/^\)\]\}'\s*/, '');
                try {
                    findTurn(JSON.parse(raw), false);
                    return;
                } catch(e) {}
                var a = raw.indexOf('{'), b = raw.lastIndexOf('}');
                if (a >= 0 && b > a) {
                    try { findTurn(JSON.parse(raw.slice(a, b + 1)), false); } catch(e2) {}
                }
            }

            function captureIceServers(servers) {
                if (Array.isArray(servers)) findTurn(servers, true);
            }

            document.addEventListener('click', function(ev) {
                try {
                    var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                    if (!a) return;
                    var href = String(a.getAttribute('href') || '').trim().toLowerCase();
                    if (href.indexOf('vkcalls://') === 0 || href.indexOf('vk://') === 0 || href.indexOf('intent://') === 0) {
                        ev.preventDefault();
                        ev.stopPropagation();
                    }
                } catch (e) {}
            }, true);

            const origFetch = window.fetch;
            window.fetch = async function() {
                const response = await origFetch.apply(this, arguments);
                try {
                    const clone = response.clone();
                    const text = await clone.text();
                    captureText(text);
                } catch(e) {}
                return response;
            };

            const origXHROpen = XMLHttpRequest.prototype.open;
            const origXHRSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
                this._wdtt_url = url;
                return origXHROpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
                const xhr = this;
                xhr.addEventListener('load', function() {
                    try {
                        if (xhr.responseType === 'json' && xhr.response) {
                            captureText(JSON.stringify(xhr.response));
                        } else if ((!xhr.responseType || xhr.responseType === 'text') && typeof xhr.responseText === 'string') {
                            captureText(xhr.responseText);
                        }
                    } catch(e) {}
                });
                return origXHRSend.apply(this, arguments);
            };

            if (typeof window.WebSocket === 'function') {
                const OrigWS = window.WebSocket;
                const WrappedWS = function(url, protocols) {
                    const ws = protocols !== undefined ? new OrigWS(url, protocols) : new OrigWS(url);
                    try {
                        ws.addEventListener('message', function(ev) {
                            if (ev && typeof ev.data === 'string') captureText(ev.data);
                        });
                    } catch(e) {}
                    return ws;
                };
                WrappedWS.prototype = OrigWS.prototype;
                WrappedWS.CONNECTING = OrigWS.CONNECTING;
                WrappedWS.OPEN = OrigWS.OPEN;
                WrappedWS.CLOSING = OrigWS.CLOSING;
                WrappedWS.CLOSED = OrigWS.CLOSED;
                window.WebSocket = WrappedWS;
            }

            function hookRTC(name) {
                const OrigPC = window[name];
                if (typeof OrigPC !== 'function') return;
                const WrappedPC = function(config, constraints) {
                    try { if (config && config.iceServers) captureIceServers(config.iceServers); } catch(e) {}
                    return constraints !== undefined ? new OrigPC(config, constraints) : new OrigPC(config);
                };
                WrappedPC.prototype = OrigPC.prototype;
                if (OrigPC.prototype && typeof OrigPC.prototype.setConfiguration === 'function') {
                    const origSetConfig = OrigPC.prototype.setConfiguration;
                    OrigPC.prototype.setConfiguration = function(config) {
                        try { if (config && config.iceServers) captureIceServers(config.iceServers); } catch(e) {}
                        return origSetConfig.apply(this, arguments);
                    };
                }
                window[name] = WrappedPC;
            }
            hookRTC('RTCPeerConnection');
            hookRTC('webkitRTCPeerConnection');
        })();
    """

    const val AUTO_JOIN_SETUP = """
        (function() {
            window.__wdtt_auto_join_ready = true;
            window.__wdtt_auto_join_clicks = window.__wdtt_auto_join_clicks || 0;
            window.__wdtt_auto_join_done = false;

            var rejectPhrases = [
                'открыть в приложении',
                'open in app',
                'open in the',
                'vk звонки',
                'скачать приложение'
            ];

            function norm(s) {
                return (s || '').replace(/\s+/g, ' ').trim().toLowerCase();
            }

            function elementText(el) {
                return norm(el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '');
            }

            function scoreElement(el) {
                var text = elementText(el);
                if (!text || text.length > 120) return -1;
                for (var r = 0; r < rejectPhrases.length; r++) {
                    if (text.indexOf(rejectPhrases[r]) !== -1) return -1;
                }
                if (text.indexOf('продолжить в браузере') !== -1 && text.indexOf('открыть') !== -1 && text.length > 30) {
                    return -1;
                }
                if (text === 'продолжить в браузере' || text === 'continue in browser') return 100;
                if (text.indexOf('продолжить в браузере') !== -1) return 90 - Math.min(text.length, 80);
                if (text.indexOf('continue in browser') !== -1) return 85 - Math.min(text.length, 80);
                if (text === 'присоединиться' || text === 'join') return 95;
                if (text.indexOf('присоединиться к звонку через браузер') !== -1) return 70;
                if (text.indexOf('присоединиться через браузер') !== -1) return 65;
                if (text.indexOf('присоединиться к звонку') !== -1) return 60;
                if (text.indexOf('подключиться к звонку') !== -1) return 59;
                if (text.indexOf('войти без камеры') !== -1 || text.indexOf('войти без микрофона') !== -1) return 58;
                if (text.indexOf('продолжить без камеры') !== -1 || text.indexOf('продолжить без микрофона') !== -1) return 57;
                if (text.indexOf('присоединиться') !== -1 && text.length <= 40) return 55;
                if (text.indexOf('подключиться') !== -1 && text.length <= 40) return 54;
                if (text.indexOf('войти в звонок') !== -1) return 50;
                if (text === 'продолжить' || text === 'continue') return 40;
                if (text.indexOf('продолжить') !== -1 && text.length <= 25) return 35;
                return -1;
            }

            function hasBetterChild(el, parentScore) {
                var kids = el.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]');
                for (var i = 0; i < kids.length; i++) {
                    if (kids[i] === el) continue;
                    if (scoreElement(kids[i]) >= parentScore) return true;
                }
                return false;
            }

            function pickBest(minScore) {
                var selectors = 'button, a, [role="button"], input[type="button"], input[type="submit"], .vkuiButton, [class*="Button"]';
                var nodes = document.querySelectorAll(selectors);
                var best = null;
                var bestScore = -1;
                var bestLen = 9999;
                for (var i = 0; i < nodes.length; i++) {
                    var el = nodes[i];
                    var sc = scoreElement(el);
                    if (sc < minScore) continue;
                    if (hasBetterChild(el, sc)) continue;
                    var tlen = elementText(el).length;
                    if (sc > bestScore || (sc === bestScore && tlen < bestLen)) {
                        best = el;
                        bestScore = sc;
                        bestLen = tlen;
                    }
                }
                return best ? { el: best, score: bestScore, text: elementText(best) } : null;
            }

            function fireClick(el) {
                try { el.scrollIntoView({block:'center', inline:'nearest'}); } catch (e0) {}
                try {
                    if (typeof el.click === 'function') {
                        el.click();
                    } else {
                        el.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                    }
                } catch (e1) {}
            }

            window.__wdtt_autoJoinTry = function() {
                if (window.__wdtt_auto_join_done) return '';
                var pick = pickBest(50) || pickBest(35);
                if (!pick) return '';
                fireClick(pick.el);
                window.__wdtt_auto_join_clicks = (window.__wdtt_auto_join_clicks || 0) + 1;
                window.__wdtt_auto_join_done = true;
                setTimeout(function() { window.__wdtt_auto_join_done = false; }, 2200);
                return 'clicked:' + pick.text.substring(0, 60);
            };

            try {
                if (window.__wdtt_auto_join_observer) window.__wdtt_auto_join_observer.disconnect();
            } catch (e) {}
            window.__wdtt_auto_join_observer = new MutationObserver(function() {
                try { window.__wdtt_autoJoinTry(); } catch (e) {}
            });
            var root = document.documentElement || document.body;
            if (root) {
                window.__wdtt_auto_join_observer.observe(root, { childList: true, subtree: true });
            }
            setTimeout(function() {
                try { window.__wdtt_auto_join_observer && window.__wdtt_auto_join_observer.disconnect(); } catch(e) {}
            }, 45000);
            return 'ready';
        })();
    """

    const val AUTO_JOIN_TRY =
        "(function(){ return (window.__wdtt_autoJoinTry && window.__wdtt_autoJoinTry()) || ''; })();"

    const val AUTO_JOIN_RESET = """
        (function(){
            try { if (window.__wdtt_auto_join_observer) window.__wdtt_auto_join_observer.disconnect(); } catch(e) {}
            window.__wdtt_auto_join_observer = null;
            window.__wdtt_auto_join_clicks = 0;
            window.__wdtt_auto_join_ready = false;
            window.__wdtt_auto_join_done = false;
            window.__wdtt_autoJoinTry = null;
        })();
    """

    const val PAGE_404_CHECK =
        "(function(){var t=document.body?document.body.innerText:'';return t.indexOf('Такой страницы нет')!==-1||t.indexOf('Страница не найдена')!==-1?'404':'';})();"

    const val LOGIN_ERROR_WATCHER_JS = """
        (function() {
            if (window.__wdtt_login_err_watch) return;
            window.__wdtt_login_err_watch = true;
            function check() {
                try {
                    var t = (document.body && document.body.innerText) || '';
                    if (t.toLowerCase().indexOf('unknown method') !== -1) {
                        window.WdttVkAuth.onLoginPageError('Unknown method passed');
                    }
                } catch(e) {}
            }
            setInterval(check, 900);
            if (document.documentElement) {
                new MutationObserver(check).observe(document.documentElement,
                    {childList:true, subtree:true, characterData:true});
            }
            check();
        })();
    """
}

object VkAuthWebViewManager {
    private const val TAG = "LunarisVkAuth"
    private const val AUTH_TIMEOUT_MS = 5 * 60_000L
    private const val SILENT_AUTH_TIMEOUT_MS = 22_000L
    private const val NOTIFICATION_ID = 9002
    private const val CHANNEL_ID = "lunaris_vk_auth_channel"

    const val EXTRA_MODE = "authMode"
    const val EXTRA_JOIN_HASH = "joinHash"

    private val authMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLoginResult = AtomicReference<CompletableDeferred<Result<Unit>>?>(null)
    private val pendingTurnResult = AtomicReference<CompletableDeferred<Result<VkTurnCreds>>?>(null)
    private var hostActivityRef: WeakReference<Activity>? = null
    @Volatile var activeActivity: VkAuthActivity? = null

    fun setHostActivity(activity: Activity?) {
        hostActivityRef = activity?.let { WeakReference(it) }
    }

    private fun hostActivity(): Activity? {
        val activity = hostActivityRef?.get() ?: return null
        return if (activity.isFinishing || activity.isDestroyed) null else activity
    }

    fun hasVkSessionCookie(): Boolean = vkRemixSid().length >= 8

    fun clearVkAuthCookies() {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        cm.flush()
    }

    suspend fun loginOnly(context: Context): Result<Unit> = authMutex.withLock {
        val deferred = CompletableDeferred<Result<Unit>>()
        pendingLoginResult.getAndSet(deferred)?.cancel()
        val intent = Intent(context, VkAuthActivity::class.java).apply {
            putExtra(EXTRA_MODE, VkAuthScreenMode.LOGIN.name)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        try {
            (hostActivity() ?: context).startActivity(intent)
        } catch (e: Exception) {
            pendingLoginResult.set(null)
            return@withLock Result.failure(e)
        }
        try {
            withTimeout(AUTH_TIMEOUT_MS) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            Result.failure(Exception("Истекло время ожидания входа в VK."))
        } finally {
            pendingLoginResult.set(null)
            clearAuthNotification(context)
            runCatching { activeActivity?.finish() }
            activeActivity = null
        }
    }

    suspend fun authenticate(
        context: Context,
        hash: String,
        allowVisible: Boolean = true,
    ): Result<VkTurnCreds> {
        val cleanHash = stripVkUrl(hash.trim())
        if (cleanHash.length < 8) {
            return Result.failure(IllegalArgumentException("Некорректный VK-хеш."))
        }
        if (hasVkSessionCookie()) {
            val silent = authMutex.withLock {
                silentJoinWithHeadlessWebView(context.applicationContext, cleanHash)
            }
            if (silent.isSuccess) return silent
            val err = silent.exceptionOrNull()
            if (err is CancellationException) throw err
            if (err?.message?.contains("недействительна") == true) return silent
        }
        if (!allowVisible) {
            return Result.failure(IllegalStateException("Сначала войдите в аккаунт VK."))
        }
        return runJoinCall(context, cleanHash)
    }

    suspend fun authenticateAll(
        context: Context,
        hashes: List<String>,
        allowVisible: Boolean = true,
    ): Map<String, VkTurnCreds> {
        val out = linkedMapOf<String, VkTurnCreds>()
        for (hash in hashes.distinct()) {
            val clean = stripVkUrl(hash.trim())
            if (clean.length < 8) continue
            val result = authenticate(context, clean, allowVisible)
            if (result.isFailure) {
                throw result.exceptionOrNull() ?: Exception("Не удалось получить данные TURN через VK.")
            }
            out[clean] = result.getOrThrow()
        }
        return out
    }

    fun writeCredsFile(context: Context, credsByHash: Map<String, VkTurnCreds>, prefix: String = "vk-creds-"): File {
        val root = JSONObject()
        val hashes = JSONObject()
        credsByHash.forEach { (hash, creds) ->
            val entry = JSONObject()
            entry.put("u", creds.username)
            entry.put("p", creds.password)
            entry.put("urls", JSONArray(creds.urls))
            hashes.put(hash, entry)
        }
        root.put("hashes", hashes)
        val dir = File(context.noBackupFilesDir, "qwdtt-vk").apply { mkdirs() }
        val file = File.createTempFile(prefix, ".json", dir)
        file.writeText(root.toString())
        return file
    }

    fun encodeTurnCredsPayload(hash: String, creds: VkTurnCreds): String {
        val json = JSONObject()
        json.put("u", creds.username)
        json.put("p", creds.password)
        json.put("urls", JSONArray(creds.urls))
        val b64 = Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "TURN_CREDS|$hash|$b64\n"
    }

    private suspend fun runJoinCall(context: Context, cleanHash: String): Result<VkTurnCreds> = authMutex.withLock {
        val deferred = CompletableDeferred<Result<VkTurnCreds>>()
        pendingTurnResult.getAndSet(deferred)?.cancel()
        val intent = Intent(context, VkAuthActivity::class.java).apply {
            putExtra(EXTRA_MODE, VkAuthScreenMode.JOIN_CALL.name)
            putExtra(EXTRA_JOIN_HASH, cleanHash)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        val foreground = hostActivity()
        if (foreground != null) {
            try {
                foreground.startActivity(intent)
            } catch (e: Exception) {
                pendingTurnResult.set(null)
                return@withLock Result.failure(e)
            }
        } else {
            showAuthNotification(context, VkAuthScreenMode.JOIN_CALL, cleanHash)
            runCatching { context.startActivity(intent) }
        }
        try {
            withTimeout(AUTH_TIMEOUT_MS) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            Result.failure(Exception("Истекло время ожидания входа в звонок VK."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            pendingTurnResult.set(null)
            clearAuthNotification(context)
            runCatching { activeActivity?.finish() }
            activeActivity = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun silentJoinWithHeadlessWebView(context: Context, hash: String): Result<VkTurnCreds> {
        if (!hasVkSessionCookie()) {
            return Result.failure(IllegalStateException("Нет сессии VK."))
        }
        val deferred = CompletableDeferred<Result<VkTurnCreds>>()
        var webViewRef: WebView? = null
        var joinUrlIndex = 0
        var join404Retries = 0
        var autoJoinJob: Job? = null
        var autoJoinRunId = 0
        val autoJoinScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        fun currentJoinUrl(): String = VkAuthJoinScripts.joinUrlCandidates(hash)
            .getOrElse(joinUrlIndex) { VkAuthJoinScripts.joinUrlCandidates(hash).last() }

        fun destroyWebView() {
            autoJoinJob?.cancel()
            autoJoinJob = null
            val wv = webViewRef
            webViewRef = null
            if (wv == null) return
            val destroy = Runnable {
                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    runCatching { wv.removeJavascriptInterface("WdttVkAuth") }
                    wv.webViewClient = WebViewClient()
                    wv.webChromeClient = null
                    wv.onPause()
                    wv.destroy()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) destroy.run()
            else mainHandler.post(destroy)
        }

        fun finishWith(result: Result<VkTurnCreds>) {
            if (!deferred.isCompleted) deferred.complete(result)
            destroyWebView()
        }

        fun resetAutoJoinForNewPage(view: WebView?) {
            autoJoinJob?.cancel()
            autoJoinRunId++
            view?.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_RESET, null)
        }

        fun scheduleAutoJoinClicks(view: WebView?) {
            val wv = view ?: return
            val runId = ++autoJoinRunId
            autoJoinJob?.cancel()
            val delaysMs = longArrayOf(0, 500, 1000, 2000, 3000, 4500, 6000, 8000, 10000, 13000, 16000, 19000)
            autoJoinJob = autoJoinScope.launch {
                suspendCancellableCoroutine { cont ->
                    wv.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_SETUP) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                var prev = 0L
                for (target in delaysMs) {
                    delay(target - prev)
                    prev = target
                    if (runId != autoJoinRunId || deferred.isCompleted) return@launch
                    suspendCancellableCoroutine { cont ->
                        wv.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_TRY) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
        }

        fun checkJoinPageOrRetry(view: WebView?) {
            view?.evaluateJavascript(VkAuthJoinScripts.PAGE_404_CHECK) { result ->
                if (result?.contains("404") != true) return@evaluateJavascript
                val candidates = VkAuthJoinScripts.joinUrlCandidates(hash)
                if (joinUrlIndex < candidates.lastIndex) {
                    joinUrlIndex++
                    join404Retries++
                    mainHandler.post { view.loadUrl(currentJoinUrl(), authLoadHeaders()) }
                    return@evaluateJavascript
                }
                if (join404Retries > 0) {
                    finishWith(Result.failure(Exception("Ссылка на звонок VK недействительна или устарела.")))
                }
            }
        }

        val latch = CountDownLatch(1)
        val createAction = Runnable {
            try {
                val wv = WebView(context)
                webViewRef = wv
                wv.apply {
                    applyAuthWebSettings(this, context, 0)
                    addJavascriptInterface(object {
                        @JavascriptInterface
                        fun onTurnServer(json: String) {
                            parseTurnJson(json)?.let { finishWith(Result.success(it)) }
                        }

                        @JavascriptInterface
                        fun onLoginPageError(message: String) {
                            finishWith(Result.failure(Exception(message)))
                        }

                        @JavascriptInterface
                        fun onError(message: String) {
                            finishWith(Result.failure(Exception(message)))
                        }
                    }, "WdttVkAuth")
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            resetAutoJoinForNewPage(view)
                            view?.evaluateJavascript(VkAuthJoinScripts.INTERCEPTOR, null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            view?.evaluateJavascript(VkAuthJoinScripts.INTERCEPTOR, null)
                            checkJoinPageOrRetry(view)
                            scheduleAutoJoinClicks(view)
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            return isBlockedExternalScheme(request?.url?.toString().orEmpty())
                        }

                        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                            val host = error?.url?.let { Uri.parse(it).host }.orEmpty()
                            if (host.endsWith("vk.com") || host.endsWith("vk.ru") || host.endsWith("okcdn.ru")) {
                                handler?.proceed()
                            } else {
                                handler?.cancel()
                            }
                        }
                    }
                    webChromeClient = WebChromeClient()
                    val host = hostActivity()?.findViewById<ViewGroup>(android.R.id.content)
                    if (host != null) {
                        alpha = 0.01f
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        host.addView(this, FrameLayout.LayoutParams(360, 640))
                    } else {
                        measure(
                            View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                        )
                        layout(0, 0, 360, 640)
                    }
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    clearCache(true)
                    onResume()
                    loadUrl(currentJoinUrl(), authLoadHeaders())
                }
            } catch (e: Exception) {
                if (!deferred.isCompleted) deferred.complete(Result.failure(e))
            } finally {
                latch.countDown()
            }
        }

        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().flush()
            if (Looper.myLooper() == Looper.getMainLooper()) createAction.run()
            else mainHandler.post(createAction)
            if (!latch.await(5, TimeUnit.SECONDS)) {
                return Result.failure(IllegalStateException("Не удалось создать WebView."))
            }
            return withTimeout(SILENT_AUTH_TIMEOUT_MS) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            return Result.failure(Exception("Тихий вход: timeout"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            destroyWebView()
            autoJoinScope.cancel()
        }
    }

    internal fun isBlockedExternalScheme(rawUrl: String): Boolean {
        val url = rawUrl.trim().lowercase()
        return url.startsWith("intent://") || url.startsWith("vk://") || url.startsWith("vkcalls://")
    }

    internal fun isOnVkLoginFlow(pageUrl: String?): Boolean {
        val url = pageUrl.orEmpty().trim().lowercase()
        if (url.isEmpty() || url == "about:blank") return true
        runCatching {
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path?.lowercase().orEmpty()
            if ((host == "id.vk.com" || host == "id.vk.ru") &&
                (url.contains("authorize") || url.contains("login") || url.contains("auth"))
            ) {
                return true
            }
            if (host == "vk.com" || host == "vk.ru" || host.endsWith(".vk.com") || host.endsWith(".vk.ru")) {
                if (path == "/login" || path == "/login.php" || path == "/auth" || path == "/authorize" ||
                    uri.getQueryParameter("act")?.lowercase() == "login"
                ) {
                    return true
                }
            }
        }
        return (url.contains("id.vk.com") || url.contains("id.vk.ru")) &&
            (url.contains("authorize") || url.contains("login") || url.contains("auth"))
    }

    internal fun parseTurnJson(json: String): VkTurnCreds? = try {
        val obj = JSONObject(json)
        val user = obj.optString("username").trim()
        val pass = obj.optString("credential").trim()
        val urlsRaw = obj.optJSONArray("urls") ?: JSONArray()
        val urls = buildList {
            for (i in 0 until urlsRaw.length()) {
                var url = urlsRaw.optString(i).trim()
                if (url.isEmpty()) continue
                val lower = url.lowercase()
                if (lower.startsWith("stun:") || lower.startsWith("stuns:")) continue
                if (lower.startsWith("turns:")) {
                    url = "turns:" + url.substring(6).removePrefix("//")
                } else if (lower.startsWith("turn:")) {
                    url = "turn:" + url.substring(5).removePrefix("//")
                }
                add(url)
            }
        }
        if (user.isBlank() || pass.isBlank() || urls.isEmpty()) null else VkTurnCreds(user, pass, urls)
    } catch (_: Exception) {
        null
    }

    internal fun stripVkUrl(raw: String): String {
        val trimmed = raw.trim()
        val marker = "/call/join/"
        val idx = trimmed.indexOf(marker)
        return if (idx >= 0) trimmed.substring(idx + marker.length).substringBefore('?').trimEnd('/') else trimmed
    }

    internal fun vkRemixSid(): String {
        val cm = CookieManager.getInstance()
        val raw = listOf(
            cm.getCookie("https://vk.com"),
            cm.getCookie("https://vk.ru"),
            cm.getCookie("https://m.vk.com"),
            cm.getCookie("https://m.vk.ru"),
            cm.getCookie("https://id.vk.com"),
            cm.getCookie("https://id.vk.ru"),
        ).filterNotNull().joinToString(";")
        return raw.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("remixsid=") }
            ?.removePrefix("remixsid=")
            ?.trim()
            .orEmpty()
    }

    internal fun authLoadHeaders(): Map<String, String> = mapOf(
        "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7",
    )

    internal fun loginStartUrl(attempt: Int): String = when (attempt) {
        0 -> "https://m.vk.ru/login"
        1 -> "https://m.vk.ru/"
        else -> "https://vk.ru/login"
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun applyAuthWebSettings(webView: WebView, context: Context, loginAttempt: Int) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            blockNetworkLoads = false
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = if (loginAttempt >= 2) {
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            } else {
                WebSettings.getDefaultUserAgent(context)
            }
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
    }

    internal fun notifyLoginSuccess() {
        pendingLoginResult.getAndSet(null)?.complete(Result.success(Unit))
    }

    internal fun notifyLoginFailure(error: Exception) {
        pendingLoginResult.getAndSet(null)?.complete(Result.failure(error))
    }

    internal fun notifyTurnResult(result: Result<VkTurnCreds>) {
        pendingTurnResult.getAndSet(null)?.complete(result)
    }

    internal fun notifyCancelled() {
        val cancelled = Exception("Вход в VK отменён.")
        pendingLoginResult.getAndSet(null)?.complete(Result.failure(cancelled))
        pendingTurnResult.getAndSet(null)?.complete(Result.failure(cancelled))
    }

    private fun showAuthNotification(context: Context, mode: VkAuthScreenMode, hash: String?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "Авторизация VK", NotificationManager.IMPORTANCE_HIGH)
        manager.createNotificationChannel(channel)
        val openIntent = Intent(context, VkAuthActivity::class.java).apply {
            putExtra(EXTRA_MODE, mode.name)
            if (hash != null) putExtra(EXTRA_JOIN_HASH, hash)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            context, 2, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelPending = PendingIntent.getBroadcast(
            context, 3, Intent(context, VkAuthCancelReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (mode == VkAuthScreenMode.LOGIN) "Войдите в аккаунт VK" else "Подтвердите вход в звонок VK"
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Требуется вход в VK")
            .setContentText(body)
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Отменить", cancelPending).build())
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun clearAuthNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(NOTIFICATION_ID) }
    }

    internal fun log(message: String) {
        Log.d(TAG, message)
    }
}

class VkAuthActivity : Activity() {
    private lateinit var screenMode: VkAuthScreenMode
    private var loginHandled = false
    private var joinHash = ""
    private var joinUrlIndex = 0
    private var awaitingLoginBeforeJoin = false
    private var join404Retries = 0
    private var loginFlowAttempt = 0
    private var loginRetryInProgress = false
    private var loginErrorHandledForAttempt = -1
    private var webViewRef: WebView? = null
    private val autoJoinScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var autoJoinJob: Job? = null
    private var autoJoinRunId = 0

    private fun joinUrlCandidates(): List<String> = VkAuthJoinScripts.joinUrlCandidates(joinHash)
    private fun currentJoinUrl(): String = joinUrlCandidates().getOrElse(joinUrlIndex) { joinUrlCandidates().last() }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VkAuthWebViewManager.activeActivity = this

        screenMode = when (intent.getStringExtra(VkAuthWebViewManager.EXTRA_MODE)) {
            VkAuthScreenMode.LOGIN.name -> VkAuthScreenMode.LOGIN
            else -> VkAuthScreenMode.JOIN_CALL
        }
        joinHash = intent.getStringExtra(VkAuthWebViewManager.EXTRA_JOIN_HASH).orEmpty()
        if (screenMode == VkAuthScreenMode.JOIN_CALL && joinHash.length < 8) {
            VkAuthWebViewManager.notifyTurnResult(Result.failure(IllegalArgumentException("Некорректный VK-хеш.")))
            finish()
            return
        }

        awaitingLoginBeforeJoin =
            screenMode == VkAuthScreenMode.JOIN_CALL && !VkAuthWebViewManager.hasVkSessionCookie()

        val startUrl = when (screenMode) {
            VkAuthScreenMode.LOGIN -> VkAuthWebViewManager.loginStartUrl(0)
            VkAuthScreenMode.JOIN_CALL -> if (awaitingLoginBeforeJoin) {
                VkAuthWebViewManager.loginStartUrl(0)
            } else {
                currentJoinUrl()
            }
        }
        val statusText = when {
            screenMode == VkAuthScreenMode.LOGIN -> "Войдите в аккаунт VK"
            awaitingLoginBeforeJoin -> "Сначала войдите в аккаунт VK"
            else -> "Подтверждаем вход в звонок VK…"
        }

        CookieManager.getInstance().setAcceptCookie(true)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.WHITE)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1C1F26"))
            setPadding(dp(16), dp(10), dp(8), dp(10))
        }
        val title = TextView(this).apply {
            text = statusText
            setTextColor(Color.WHITE)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = Button(this).apply {
            text = "Закрыть"
            setTextColor(Color.parseColor("#FF8A80"))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                VkAuthWebViewManager.notifyCancelled()
                finish()
            }
        }
        header.addView(title)
        header.addView(close)

        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
        }
        val webView = WebView(this).apply {
            webViewRef = this
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            VkAuthWebViewManager.applyAuthWebSettings(this, this@VkAuthActivity, loginFlowAttempt)
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onTurnServer(json: String) {
                    if (screenMode != VkAuthScreenMode.JOIN_CALL) return
                    runOnUiThread {
                        val creds = VkAuthWebViewManager.parseTurnJson(json) ?: return@runOnUiThread
                        VkAuthWebViewManager.notifyTurnResult(Result.success(creds))
                        finish()
                    }
                }

                @JavascriptInterface
                fun onLoginPageError(message: String) {
                    runOnUiThread { maybeRetryLogin(message) }
                }

                @JavascriptInterface
                fun onError(message: String) {
                    runOnUiThread {
                        if (screenMode == VkAuthScreenMode.LOGIN) {
                            VkAuthWebViewManager.notifyLoginFailure(Exception(message))
                        } else {
                            VkAuthWebViewManager.notifyTurnResult(Result.failure(Exception(message)))
                        }
                        finish()
                    }
                }
            }, "WdttVkAuth")

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    loginRetryInProgress = false
                    if (screenMode == VkAuthScreenMode.JOIN_CALL) {
                        resetAutoJoinForNewPage(view)
                        view?.evaluateJavascript(VkAuthJoinScripts.INTERCEPTOR, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (screenMode == VkAuthScreenMode.JOIN_CALL) {
                        view?.evaluateJavascript(VkAuthJoinScripts.INTERCEPTOR, null)
                        checkJoinPageOrRetry(view)
                        scheduleAutoJoinClicks(view)
                    }
                    if (screenMode == VkAuthScreenMode.LOGIN) {
                        checkLoginAndClose(url)
                        view?.evaluateJavascript(VkAuthJoinScripts.LOGIN_ERROR_WATCHER_JS, null)
                    }
                    if (awaitingLoginBeforeJoin) {
                        checkLoginThenOpenJoin(view, url)
                        view?.evaluateJavascript(VkAuthJoinScripts.LOGIN_ERROR_WATCHER_JS, null)
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return VkAuthWebViewManager.isBlockedExternalScheme(request?.url?.toString().orEmpty())
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    val host = error?.url?.let { Uri.parse(it).host }.orEmpty()
                    if (host.endsWith("vk.com") || host.endsWith("vk.ru") || host.endsWith("okcdn.ru")) {
                        handler?.proceed()
                    } else {
                        handler?.cancel()
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    val transport = resultMsg.obj as WebView.WebViewTransport
                    transport.webView = view
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    val msg = message.orEmpty()
                    if (msg.contains("Unknown method", ignoreCase = true)) {
                        maybeRetryLogin(msg)
                        result?.cancel()
                        return true
                    }
                    return false
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress >= 90) progress.visibility = View.GONE
                }
            }
            loadUrl(startUrl, VkAuthWebViewManager.authLoadHeaders())
        }
        content.addView(webView)
        content.addView(progress)
        root.addView(header)
        root.addView(content)
        setContentView(root)
    }

    private fun resetAutoJoinForNewPage(view: WebView?) {
        autoJoinJob?.cancel()
        autoJoinRunId++
        view?.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_RESET, null)
    }

    private fun scheduleAutoJoinClicks(view: WebView?) {
        if (screenMode != VkAuthScreenMode.JOIN_CALL || awaitingLoginBeforeJoin) return
        val wv = view ?: return
        val runId = ++autoJoinRunId
        autoJoinJob?.cancel()
        val delaysMs = longArrayOf(0, 500, 1000, 2000, 3000, 4000, 5000, 6500, 8000, 10000, 12000, 15000, 18000)
        autoJoinJob = autoJoinScope.launch {
            suspendCancellableCoroutine { cont ->
                wv.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_SETUP) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            var prev = 0L
            for (target in delaysMs) {
                delay(target - prev)
                prev = target
                if (runId != autoJoinRunId) return@launch
                suspendCancellableCoroutine { cont ->
                    wv.evaluateJavascript(VkAuthJoinScripts.AUTO_JOIN_TRY) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }
    }

    private fun isOnVkLoginFlow(pageUrl: String?): Boolean = VkAuthWebViewManager.isOnVkLoginFlow(pageUrl)

    private fun maybeRetryLogin(reason: String) {
        if (loginHandled || loginRetryInProgress) return
        if (loginErrorHandledForAttempt == loginFlowAttempt) return
        if (screenMode != VkAuthScreenMode.LOGIN && !awaitingLoginBeforeJoin) return
        loginErrorHandledForAttempt = loginFlowAttempt
        if (loginFlowAttempt >= 2) {
            if (screenMode == VkAuthScreenMode.LOGIN) {
                VkAuthWebViewManager.notifyLoginFailure(Exception(reason))
            } else {
                VkAuthWebViewManager.notifyTurnResult(Result.failure(Exception(reason)))
            }
            finish()
            return
        }
        loginRetryInProgress = true
        loginFlowAttempt++
        val nextUrl = VkAuthWebViewManager.loginStartUrl(loginFlowAttempt)
        VkAuthWebViewManager.clearVkAuthCookies()
        webViewRef?.let { wv ->
            VkAuthWebViewManager.applyAuthWebSettings(wv, applicationContext, loginFlowAttempt)
            wv.evaluateJavascript("window.__wdtt_login_err_watch=false;", null)
            wv.loadUrl(nextUrl, VkAuthWebViewManager.authLoadHeaders())
        }
        loginRetryInProgress = false
    }

    private fun checkLoginThenOpenJoin(view: WebView?, pageUrl: String?) {
        if (!awaitingLoginBeforeJoin || screenMode != VkAuthScreenMode.JOIN_CALL) return
        if (!VkAuthWebViewManager.hasVkSessionCookie() || isOnVkLoginFlow(pageUrl)) return
        awaitingLoginBeforeJoin = false
        joinUrlIndex = 0
        join404Retries = 0
        view?.loadUrl(currentJoinUrl(), VkAuthWebViewManager.authLoadHeaders())
    }

    private fun checkJoinPageOrRetry(view: WebView?) {
        if (screenMode != VkAuthScreenMode.JOIN_CALL || awaitingLoginBeforeJoin) return
        view?.evaluateJavascript(VkAuthJoinScripts.PAGE_404_CHECK) { result ->
            if (result?.contains("404") != true) return@evaluateJavascript
            val candidates = joinUrlCandidates()
            if (joinUrlIndex < candidates.lastIndex) {
                joinUrlIndex++
                join404Retries++
                runOnUiThread { view.loadUrl(currentJoinUrl(), VkAuthWebViewManager.authLoadHeaders()) }
                return@evaluateJavascript
            }
            if (join404Retries > 0) {
                VkAuthWebViewManager.notifyTurnResult(
                    Result.failure(Exception("Ссылка на звонок VK недействительна или устарела."))
                )
                finish()
            }
        }
    }

    private fun checkLoginAndClose(pageUrl: String?) {
        if (loginHandled || screenMode != VkAuthScreenMode.LOGIN) return
        if (!VkAuthWebViewManager.hasVkSessionCookie() || isOnVkLoginFlow(pageUrl)) return
        loginHandled = true
        VkAuthWebViewManager.notifyLoginSuccess()
        finish()
    }

    @Deprecated("Android back button compatibility")
    override fun onBackPressed() {
        VkAuthWebViewManager.notifyCancelled()
        super.onBackPressed()
    }

    override fun onDestroy() {
        autoJoinJob?.cancel()
        autoJoinScope.cancel()
        webViewRef?.let { wv ->
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
        webViewRef = null
        if (VkAuthWebViewManager.activeActivity === this) {
            VkAuthWebViewManager.activeActivity = null
        }
        super.onDestroy()
    }
}

class VkAuthCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        VkAuthWebViewManager.notifyCancelled()
        VkAuthWebViewManager.activeActivity?.finish()
        context.getSystemService(NotificationManager::class.java)?.cancel(9002)
    }
}

/** Runs in the main UI process so it shares CookieManager with MainActivity and VkAuthActivity. */
class VkAuthRefreshService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what != MSG_REFRESH_TURN) return
            val hash = msg.data.getString("hash").orEmpty().trim()
            val replyTo = msg.replyTo ?: return
            scope.launch {
                val line = if (hash.isEmpty()) {
                    "TURN_CREDS|error:cancelled\n"
                } else {
                    val result = VkAuthWebViewManager.authenticate(this@VkAuthRefreshService, hash, allowVisible = true)
                    result.fold(
                        onSuccess = { creds -> VkAuthWebViewManager.encodeTurnCredsPayload(hash, creds) },
                        onFailure = { "TURN_CREDS|error:cancelled\n" },
                    )
                }
                val reply = Message.obtain(null, MSG_REFRESH_TURN_REPLY).apply {
                    data = Bundle().apply { putString("line", line) }
                }
                runCatching { replyTo.send(reply) }
            }
        }
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val MSG_REFRESH_TURN = 1
        const val MSG_REFRESH_TURN_REPLY = 2
    }
}
