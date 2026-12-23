package dev.sever.client

import dev.sever.client.resources.Res
import java.io.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** No sockets in these tests: the fetch seam supplies a stream of synthetic bytes, not a URL. */
class AtlasRepositoryTest {
    private val a = ByteArray(150_000) { (it % 139).toByte() }
    private val b = "scenery fixture two".encodeToByteArray()
    private fun sha(v: ByteArray) = atlasHex(MessageDigest.getInstance("SHA-256").digest(v))
    private fun zip(items: List<Pair<String, ByteArray>> = listOf("fr.webp" to a, "be.webp" to b), stored: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, value) in items) {
                val e = ZipEntry(name)
                if (stored) {
                    e.method = ZipEntry.STORED; e.size = value.size.toLong(); e.compressedSize = e.size
                    e.crc = CRC32().apply { update(value) }.value
                }
                z.putNextEntry(e); z.write(value); z.closeEntry()
            }
        }
        return out.toByteArray()
    }
    private fun pack(data: ByteArray, pixel: Boolean = true) = AtlasPack(pixel, atlasUrl(pixel), data.size.toLong(), sha(data),
        mapOf("fr" to AtlasEntry(a.size.toLong(), sha(a)), "be" to AtlasEntry(b.size.toLong(), sha(b))))
    private inline fun <T> temp(block: (Path) -> T): T {
        val f = Files.createTempDirectory("lunaris-atlas-test-")
        return try { block(f) } finally { f.toFile().deleteRecursively() }
    }
    private fun files(root: Path, data: ByteArray) = AtlasFiles(root) { _, _ -> AtlasBody(data.inputStream()) }
    private fun assertClean(p: Path, ready: Boolean = false) {
        Files.newDirectoryStream(p).use { entries ->
            assertFalse(entries.any { it.fileName.toString().let { n -> n.endsWith(".partial") || n.endsWith(".staging") || (!ready && n.startsWith("v1-")) } })
        }
    }

    @Test fun exactManifestMatchesRepositoryAndSelection() = runBlocking {
        val specs = parseAtlasManifest(Res.readBytes("files/atlas-packs-v1.json"))
        assertEquals(54, specs.getValue(true).files.size)
        assertEquals(42, specs.getValue(false).files.size)
        assertEquals(atlasLandmarks.keys, specs.getValue(false).files.keys + atlasBuiltins)
        assertTrue(listOf(false,true).all { specs.getValue(it).url == atlasUrl(it) })
        assertTrue(atlasBundled("gb", false)); assertFalse(atlasBundled("gb", true)); assertFalse(atlasBundled("lv", false))
    }

    @Test fun cacheIsAtomicOfflineAndCheckedOnRestart() = temp { root ->
        val raw = zip(); val spec = pack(raw); val steps = mutableListOf<AtlasTransfer>()
        files(root, raw).install(spec, AtlasGate(), steps::add)
        assertTrue(steps.any { it.phase == AtlasPhase.Downloading && it.bytes in 1 until it.total })
        assertTrue(steps.any { it.phase == AtlasPhase.Verifying })
        val offline = AtlasFiles(root) { _, _ -> error("cache unexpectedly used the network") }
        offline.install(spec, AtlasGate()) {}
        assertContentEquals(a, offline.read(spec, "fr")); assertNull(offline.read(spec, "../escape"))
        assertClean(root, true)
        val fr = root.resolve("v1-pixel-" + spec.sha).resolve("fr.webp")
        Files.write(fr, a.copyOf().apply { this[0] = 17 })
        assertFailsWith<AtlasException> { offline.read(spec, "fr") }
        files(root, raw).install(spec, AtlasGate()) {} // repair same-size corruption, replace atomically
        assertContentEquals(a, offline.read(spec, "fr")); assertClean(root, true)
    }

    @Test fun rejectsTraversalDuplicateCompressedExtraMissingAndWrongDigest() {
        val valid = zip()
        val duplicate = valid.copyOf()
        // Rewrite the second equal-length name in the local and central headers.
        val old = "be.webp".encodeToByteArray(); val same = "fr.webp".encodeToByteArray()
        for (i in 0..duplicate.size-old.size) if (old.indices.all { k -> duplicate[i+k] == old[k] }) same.copyInto(duplicate, i)
        val cases = listOf(
            zip(listOf("../escape" to b, "fr.webp" to a)), duplicate, zip(stored = false),
            zip(listOf("be.webp" to b, "fr.webp" to a, "aa.webp" to b)),
            zip(listOf("fr.webp" to a)), zip(listOf("be.webp" to b, "fr.webp" to byteArrayOf(2))),
            zip(listOf("be.webp" to b, "fr.webp" to a.reversedArray())), "not zip".encodeToByteArray()
        )
        for (bad in cases) temp { root ->
            val owner = root.resolve("private-cache")
            val ex = assertFailsWith<AtlasException> { files(owner, bad).install(pack(bad), AtlasGate()) {} }
            assertEquals(AtlasProblem.Integrity, ex.problem)
            assertFalse(Files.exists(root.resolve("escape"))); assertClean(owner)
        }
    }

    @Test fun rejectsWrongTransportSizeArchiveHashAndShortRead() {
        val raw = zip(); val p = pack(raw)
        val cases = listOf(
            p to AtlasBody(raw.inputStream(), raw.size + 10L), p to AtlasBody(raw.copyOf(raw.size-1).inputStream()),
            p to AtlasBody((raw + 1.toByte()).inputStream()), p.copy(sha="0".repeat(64)) to AtlasBody(raw.inputStream())
        )
        for ((spec, body) in cases) temp { root ->
            assertFailsWith<AtlasException> { AtlasFiles(root) { _,_ -> body }.install(spec, AtlasGate()) {} }; assertClean(root)
        }
    }

    @Test fun cancelCleanupRetryAndStaleScratch() = temp { root ->
        val raw = zip(); val spec = pack(raw); val g = AtlasGate()
        val f = files(root, raw)
        assertFailsWith<CancellationException> { f.install(spec, g) { if (it.bytes in 1 until spec.bytes) g.signal() } }
        assertClean(root)
        Files.createDirectory(root.resolve(".pixel.staging")); Files.write(root.resolve(".pixel.partial"), byteArrayOf(1))
        f.install(spec, AtlasGate()) {}; assertClean(root,true)
        assertContentEquals(b, f.read(spec, "be"))
    }

    @Test fun retriesOnlyAfterExplicitActionAndCoalescesConsumers() = runBlocking {
        temp { root -> runBlocking {
            val raw = zip(); val p = pack(raw); val hits = AtomicInteger()
            val entered = CountDownLatch(1); val deliver = CountDownLatch(1)
            val repo = AtlasRepository(root, { _, _ ->
                if (hits.incrementAndGet() == 1) throw IOException("offline fixture")
                entered.countDown()
                check(deliver.await(5, TimeUnit.SECONDS))
                AtlasBody(raw.inputStream())
            }, { mapOf(true to p) })
            repo.ensure(true)
            withTimeout(5000) { repo.progress(true).first { it.phase == AtlasPhase.Failed } }
            repeat(8) { repo.ensure(true) }
            assertEquals(1, hits.get())
            repo.ensure(true, true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(8) { repo.ensure(true, true) }
            deliver.countDown()
            withTimeout(5000) { repo.progress(true).first { it.phase == AtlasPhase.Ready } }
            assertEquals(2, hits.get()); assertContentEquals(a, repo.read("fr", true))
            Files.write(root.resolve("v1-pixel-"+p.sha).resolve("fr.webp"), byteArrayOf(1))
            assertNull(repo.read("fr", true)); assertEquals(AtlasPhase.Failed, repo.progress(true).value.phase)
        } }
    }

    @Test fun realReleaseArchivesInstallAndReopenWithoutAnyNetworkWhenProvided() = runBlocking {
        // Release verification recipe: point this at the output of scripts/build_atlas_packs.py.
        val folder = System.getenv("LUNARIS_ATLAS_ARCHIVES")?.let(::File) ?: return@runBlocking
        val specs = parseAtlasManifest(Res.readBytes("files/atlas-packs-v1.json"))
        for ((_, p) in specs) temp { root ->
            val archive = File(folder, p.url.substringAfterLast('/'))
            assertTrue(archive.isFile)
            val store = AtlasFiles(root) { spec, _ ->
                assertEquals(p, spec)
                AtlasBody(archive.inputStream(), archive.length())
            }
            store.install(p, AtlasGate()) {}
            val offline = AtlasFiles(root) { _,_ -> error("unexpected network on restart") }
            offline.install(p, AtlasGate()) {}
            for ((code,e) in p.files) {
                val data = assertNotNull(offline.read(p,code)); assertEquals(e.bytes,data.size.toLong()); assertEquals(e.sha,sha(data))
            }
        }
    }

    @Test fun repositoryCancellationClosesStreamAndQueuesImmediateManualRetry() = runBlocking {
        temp { root -> runBlocking {
            val raw=zip(); val p=pack(raw); val hits=AtomicInteger()
            val entered=CountDownLatch(1); val closed=CountDownLatch(1)
            val blocked = object: InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    check(closed.await(5,TimeUnit.SECONDS)); throw IOException("cancelled fixture")
                }
                override fun close() { closed.countDown() }
            }
            val repo = AtlasRepository(root, { _,_ ->
                AtlasBody(if(hits.incrementAndGet()==1) blocked else raw.inputStream())
            }, { mapOf(true to p) })
            repo.ensure(true); assertTrue(entered.await(5,TimeUnit.SECONDS))
            repo.cancel(true); assertEquals(AtlasPhase.Cancelled,repo.progress(true).value.phase)
            repo.ensure(true); repo.ensure(true,true)
            withTimeout(7000) { repo.progress(true).first { it.phase==AtlasPhase.Ready } }
            assertEquals(2,hits.get()); assertClean(root,true)
        } }
    }

    @Test fun redirectsStayOnAnonymousHttpsReleaseHosts() {
        val start = atlasUrl(false)
        assertTrue(atlasReleaseLocation(URI(start), start))
        assertTrue(atlasReleaseLocation(URI("https://release-assets.githubusercontent.com/assets/item?token=fixture"),start))
        for (u in listOf("http://release-assets.githubusercontent.com/a", "https://evil.example/a",
            "https://github.com.evil.example/a", "https://name@objects.githubusercontent.com/a",
            "https://github.com/other", "https://objects.githubusercontent.com:8443/a")) assertFalse(atlasReleaseLocation(URI(u),start))
    }
}
