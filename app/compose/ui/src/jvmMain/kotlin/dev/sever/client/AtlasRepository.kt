package dev.sever.client

import androidx.compose.runtime.*
import dev.sever.client.resources.Res
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AtlasRepository(
    dir: Path,
    fetch: (AtlasPack, AtlasGate) -> AtlasBody = ::atlasHttp,
    private val manifest: suspend () -> Map<Boolean, AtlasPack> = {
        parseAtlasManifest(Res.readBytes("files/atlas-packs-v1.json"))
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AtlasSource {
    private val files = AtlasFiles(dir, fetch)
    private val manifestLock = Mutex()
    private var specs: Map<Boolean, AtlasPack>? = null
    private val flows = listOf(false, true).associateWith { MutableStateFlow(AtlasTransfer()) }
    private class Work(val gate: AtlasGate = AtlasGate(), var retry: Boolean = false)
    private val running = mutableMapOf<Boolean, Work>()
    override fun progress(pixel: Boolean): StateFlow<AtlasTransfer> = flows.getValue(pixel)

    private suspend fun spec(pixel: Boolean): AtlasPack = manifestLock.withLock {
        try {
            (specs ?: manifest().also { specs = it }).getValue(pixel)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw AtlasException(AtlasProblem.Manifest) }
    }
    @Synchronized private fun publish(pixel: Boolean, w: Work, state: AtlasTransfer) {
        if (running[pixel] === w && !w.gate.cancelled) flows.getValue(pixel).value = state
    }

    private val inspectLocks = listOf(false, true).associateWith { Mutex() }
    private val inspected = mutableSetOf<Boolean>()
    // Opening the appearance studio is not consent to download. Restore verified offline packs
    // after an app restart; a missing pack remains Idle until a real selection/explicit download.
    override suspend fun inspectCached(pixel: Boolean) = withContext(Dispatchers.IO) {
        inspectLocks.getValue(pixel).withLock {
            val flow = flows.getValue(pixel)
            val needed = synchronized(this@AtlasRepository) { pixel !in inspected && flow.value.phase == AtlasPhase.Idle }
            if (!needed) return@withLock
            val p = try { spec(pixel) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@withLock }
            val ready = try { files.cached(p) } catch (e: CancellationException) { throw e } catch (_: IOException) { false }
            synchronized(this@AtlasRepository) {
                if (running[pixel] == null && flow.value.phase == AtlasPhase.Idle) {
                    inspected.add(pixel)
                    flow.value = if (ready) AtlasTransfer(AtlasPhase.Ready, p.bytes, p.bytes)
                        else AtlasTransfer(AtlasPhase.Idle, total = p.bytes)
                }
            }
        }
        Unit
    }

    /** At most one flight per style; recomposition, selection changes and preview share it. */
    @Synchronized override fun ensure(pixel: Boolean, manual: Boolean) {
        val flow = flows.getValue(pixel)
        running[pixel]?.let { if (manual && it.gate.cancelled) it.retry = true; return }
        if (flow.value.phase == AtlasPhase.Ready || (!manual && flow.value.phase != AtlasPhase.Idle)) return
        val w = Work()
        running[pixel] = w
        flow.value = AtlasTransfer(AtlasPhase.Checking, total = flow.value.total)
        scope.launch {
            var end: AtlasTransfer? = null
            try {
                val p = spec(pixel)
                files.install(p, w.gate) { publish(pixel, w, it) }
                end = AtlasTransfer(AtlasPhase.Ready, p.bytes, p.bytes)
            } catch (_: CancellationException) {
                end = flow.value.copy(phase = AtlasPhase.Cancelled)
            } catch (e: Exception) {
                end = flow.value.copy(phase = AtlasPhase.Failed, problem = (e as? AtlasException)?.problem ?: AtlasProblem.Storage)
            } finally {
                synchronized(this@AtlasRepository) {
                    if (running[pixel] === w) {
                        if (!w.gate.cancelled && end != null) flow.value = end
                        running.remove(pixel)
                        if (w.retry) ensure(pixel, true)
                    }
                }
            }
        }
    }

    @Synchronized override fun cancel(pixel: Boolean) {
        val w = running[pixel] ?: return
        w.retry = false
        val closer = w.gate.signal()
        val f = flows.getValue(pixel)
        f.value = f.value.copy(phase = AtlasPhase.Cancelled, problem = null)
        if (closer != null) scope.launch { runCatching { closer() } }
    }

    override suspend fun read(code: String, pixel: Boolean): ByteArray? = withContext(Dispatchers.IO) {
        val p = spec(pixel)
        if (code !in p.files || flows.getValue(pixel).value.phase != AtlasPhase.Ready) return@withContext null
        try { files.read(p, code) }
        catch (_: IOException) {
            synchronized(this@AtlasRepository) {
                val f = flows.getValue(pixel)
                if (f.value.phase == AtlasPhase.Ready) f.value = f.value.copy(phase = AtlasPhase.Failed, problem = AtlasProblem.Integrity)
            }
            null
        }
    }
}

private object AppAtlasSources {
    // The main activity can be recreated while a transfer is running.
    private val sources = mutableMapOf<Path, AtlasRepository>()
    @Synchronized fun forDirectory(dir: File): AtlasRepository {
        val path = dir.toPath().toAbsolutePath().normalize()
        return sources.getOrPut(path) { AtlasRepository(path) }
    }
}

/** App-local cache only. Installing the UI library or opening an unrelated screen never starts a download. */
@Composable
fun WithAtlasPacks(directory: File, content: @Composable () -> Unit) {
    val source = remember(directory) { AppAtlasSources.forDirectory(directory) }
    CompositionLocalProvider(LocalAtlasSource provides source, content = content)
}
