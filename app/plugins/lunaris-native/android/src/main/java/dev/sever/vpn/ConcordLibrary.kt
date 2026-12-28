package dev.sever.vpn

import com.follow.clash.core.mobile.Mobile
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.security.MessageDigest

/** Only this independently pinned ELF can run, only in a dedicated VPN/probe process.
 * No download, APK installation, Dex loading, PATH search, chmod or JNI load happens at startup.
 * Sources: FlClash v0.9.7 (Concord 75f4014f32e149732979cf167485820199263400).
 */
internal object ConcordLibrary {
    private data class Pin(val name: String, val size: Long, val sha: String)
    private data class Arch(val directory: String, val files: List<Pin>)
    private val arm = Arch("android-arm64-flclash-0.9.7", listOf(
        Pin("libconcord.so", 35673192, "3fe271dcb0bec13a0e6006a6b19ca7ebf1a8da2eb5222a01170e5cdee573e5bc")))
    private val x64 = Arch("android-x64-flclash-0.9.7", listOf(
        Pin("libconcord.so", 40437232, "b3d02208d033a35d4efe759fde803fa8690db40aca63252106be704902db4ca9")))

    private fun arch(): Arch? {
        if (Build.VERSION.SDK_INT < 26 || !Process.is64Bit()) return null
        return when (System.getProperty("os.arch")?.lowercase()) {
            "aarch64", "arm64", "arm64-v8a" -> arm
            "x86_64", "amd64" -> x64
            else -> null
        }
    }

    fun root(context: Context): String = if (arch() != null) context.noBackupFilesDir.absolutePath else ""

    private var loaded = false

    @Synchronized fun load(context: Context) {
        if (loaded) return
        val arch = checkNotNull(arch()) { "Concord не поддерживает эту платформу Android." }
        val root = context.noBackupFilesDir.canonicalFile
        val dir = File(root, "optional-cores/concord/" + arch.directory)
        check(dir.canonicalFile == dir && dir.isDirectory) { "Concord не установлен." }
        // Never allow an unpinned additional native dependency from the installation directory.
        check(dir.listFiles()?.filter { it.name.endsWith(".so") }?.map { it.name }?.toSet() ==
            arch.files.map { it.name }.toSet()) { "Требуется заново установить Concord." }
        val open = mutableListOf<ParcelFileDescriptor>()
        try {
            for (p in arch.files) {
                val path = File(dir, p.name)
                val fd = Os.open(path.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                val pfd = try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
                open += pfd
                val stat = Os.fstat(pfd.fileDescriptor)
                check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() &&
                    (stat.st_mode and 0x92) == 0 && stat.st_size == p.size && stat.st_nlink == 1L) {
                    "Проверка установленного модуля Concord не пройдена."
                }
                val md = MessageDigest.getInstance("SHA-256")
                ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(pfd.fileDescriptor)).use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        md.update(buffer, 0, n)
                    }
                }
                check(MessageDigest.isEqual(md.digest(), p.sha.chunked(2).map { it.toInt(16).toByte() }.toByteArray())) {
                    "Контрольная сумма Concord не совпадает. Переустановите модуль."
                }
                Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_SET)
            }
            // Neither upstream DSO has a SONAME. Our tiny APK-built adapter has no DT_NEEDED
            // on Concord: it uses android_dlopen_ext on the verified FD and resolves the six C
            // entrypoints directly on that handle. Keep the descriptor open through native start.
            System.loadLibrary("lunaris_optional_bridge")
            check(Mobile.loadVerifiedFd(open.single().fd)) { "Android не смог загрузить модуль Concord." }
            loaded = true
        } finally { open.forEach { runCatching { it.close() } } }
    }
}
