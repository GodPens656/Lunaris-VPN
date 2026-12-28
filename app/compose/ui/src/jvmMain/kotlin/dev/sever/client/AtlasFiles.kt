package dev.sever.client

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private val digits = "0123456789abcdef".toCharArray()
internal fun atlasHex(bytes: ByteArray) = buildString(bytes.size * 2) {
    for (b in bytes) { val n = b.toInt() and 255; append(digits[n ushr 4]); append(digits[n and 15]) }
}
private fun integrity(valid: Boolean) { if (!valid) throw AtlasException(AtlasProblem.Integrity) }

/** Stream exactly the committed bytes. Untrusted length hints are never a limit. */
private fun copyExact(
    input: InputStream, output: OutputStream?, count: Long, hash: String, gate: AtlasGate,
    fromNetwork: Boolean = false, progress: (Long) -> Unit = {},
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32 * 1024)
    val started = System.nanoTime()
    var total = 0L
    while (true) {
        gate.check()
        if (fromNetwork && (System.nanoTime() - started) / 1_000_000L > 15 * 60_000L) throw AtlasException(AtlasProblem.Network)
        val n = try { input.read(buf) } catch (e: IOException) {
            if (fromNetwork) throw AtlasException(AtlasProblem.Network) else throw e
        }
        if (n == -1) break
        integrity(n > 0 && n <= count - total)
        total += n
        digest.update(buf, 0, n)
        output?.write(buf, 0, n)
        progress(total)
    }
    gate.check()
    integrity(total == count && atlasHex(digest.digest()) == hash)
}

internal class AtlasFiles(
    private val root: Path,
    private val fetch: (AtlasPack, AtlasGate) -> AtlasBody = ::atlasHttp,
) {
    private fun finalDir(p: AtlasPack) = root.resolve("v1-" + atlasKind(p.pixel) + "-" + p.sha)
    // Only private children created by this component. Never follow links, including during cleanup.
    private fun erase(path: Path) {
        check(path.parent == root)
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, a: BasicFileAttributes): FileVisitResult {
                Files.delete(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, e: IOException?): FileVisitResult {
                if (e != null) throw e
                Files.delete(dir); return FileVisitResult.CONTINUE
            }
        })
    }

    private fun readFile(dir: Path, code: String, e: AtlasEntry, out: OutputStream?, gate: AtlasGate) {
        val file = dir.resolve(code + ".webp")
        integrity(Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == e.bytes)
        Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { copyExact(it, out, e.bytes, e.sha, gate) }
    }
    fun read(p: AtlasPack, code: String): ByteArray? {
        val e = p.files[code] ?: return null
        val out = ByteArrayOutputStream(e.bytes.toInt())
        readFile(finalDir(p), code, e, out, AtlasGate())
        return out.toByteArray()
    }
    private fun valid(p: AtlasPack, gate: AtlasGate): Boolean {
        val dir = finalDir(p)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return false
        return try {
            Files.newDirectoryStream(dir).use { entries ->
                val expected = p.files.keys.map { it + ".webp" }.toSet()
                if (entries.any { it.fileName.toString() !in expected }) return false
            }
            p.files.forEach { (c, e) -> readFile(dir, c, e, null, gate) }
            true
        } catch (_: IOException) { false }
    }

    /** Read-only, fully verified local cache. Never opens a connection or changes files. */
    fun cached(p: AtlasPack): Boolean = Files.isDirectory(root, NOFOLLOW_LINKS) && valid(p, AtlasGate())

    fun install(p: AtlasPack, gate: AtlasGate, event: (AtlasTransfer) -> Unit) {
        Files.createDirectories(root)
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw AtlasException(AtlasProblem.Storage)
        val kind = atlasKind(p.pixel)
        val tmp = root.resolve(".$kind.partial")
        val stage = root.resolve(".$kind.staging")
        val lockFile = root.resolve(".$kind.lock")
        FileChannel.open(lockFile, WRITE, CREATE, NOFOLLOW_LINKS).use { lockChannel ->
            val lock = try { lockChannel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (lock == null) throw AtlasException(AtlasProblem.Busy)
            try {
                erase(tmp); erase(stage)
                event(AtlasTransfer(AtlasPhase.Checking, total = p.bytes))
                if (valid(p, gate)) return
                gate.check()
                event(AtlasTransfer(AtlasPhase.Downloading, total = p.bytes))
                val body = try { fetch(p, gate) } catch (e: AtlasException) { throw e }
                    catch (_: IOException) { throw AtlasException(AtlasProblem.Network) }
                body.use { response ->
                    gate.bind(response::close)
                    try {
                        integrity(response.length == -1L || response.length == p.bytes)
                        var last = 0L
                        Files.newOutputStream(tmp, CREATE_NEW, WRITE).buffered().use { out ->
                            copyExact(response.stream, out, p.bytes, p.sha, gate, fromNetwork = true) { received ->
                                if (received == p.bytes || received - last >= 64 * 1024) {
                                    event(AtlasTransfer(AtlasPhase.Downloading, received, p.bytes)); last = received
                                }
                            }
                        }
                    } finally { gate.bind(null) }
                }
                gate.check()
                event(AtlasTransfer(AtlasPhase.Verifying, p.bytes, p.bytes))
                Files.createDirectory(stage)
                extract(p, tmp, stage, gate)
                gate.check()
                // An invalid previous installation is removed only after its replacement is complete.
                val dest = finalDir(p)
                erase(dest)
                Files.move(stage, dest, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                try { erase(tmp); erase(stage) } finally { lock.release() }
            }
        }
    }

    private fun extract(p: AtlasPack, archive: Path, stage: Path, gate: AtlasGate) {
        try {
            ZipFile(archive.toFile()).use { z ->
                integrity(z.size() == p.files.size)
                val seen = mutableSetOf<String>()
                val entries = z.entries()
                while (entries.hasMoreElements()) {
                    gate.check()
                    val item = entries.nextElement()
                    val code = item.name.removeSuffix(".webp")
                    val e = p.files[code] ?: throw AtlasException(AtlasProblem.Integrity)
                    integrity(item.name == code + ".webp" && seen.add(code) && !item.isDirectory &&
                        item.method == ZipEntry.STORED && item.size == e.bytes && item.compressedSize == e.bytes)
                    // The path comes from the embedded allowlist, never an archive path.
                    Files.newOutputStream(stage.resolve(code + ".webp"), CREATE_NEW, WRITE).buffered().use { out ->
                        z.getInputStream(item).use { copyExact(it, out, e.bytes, e.sha, gate) }
                    }
                }
                integrity(seen == p.files.keys)
            }
        } catch (_: java.util.zip.ZipException) { throw AtlasException(AtlasProblem.Integrity) }
    }
}
