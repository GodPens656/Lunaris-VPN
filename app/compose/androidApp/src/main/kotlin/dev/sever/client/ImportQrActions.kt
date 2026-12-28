package dev.sever.client

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.*

private fun readQrImage(context: Context, uri: Uri): String? {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 50_000 || bounds.outHeight > 50_000) return null
    var sample = 1
    while ((bounds.outWidth.toLong() / sample + 1) * (bounds.outHeight.toLong() / sample + 1) > 4_000_000L) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    return try {
        val count = bitmap.width.toLong() * bitmap.height
        if (count !in 1L..4_000_000L) null else {
            val pixels = IntArray(count.toInt())
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            decodeImportQrPixels(bitmap.width, bitmap.height, pixels)
        }
    } finally { bitmap.recycle() }
}

internal class ImportQrActions(private val activity: ComponentActivity) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val directory = File(activity.cacheDir, "import-qr")
    private var capture: File? = null
    private var callback: ((String?) -> Unit)? = null
    private val gallery = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) complete(null) else decode(uri, null)
    }
    private val camera = activity.registerForActivityResult(object : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("Lunaris QR", input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }) { ok ->
        val file = capture
        if (!ok || file == null) {
            file?.delete()
            capture = null
            complete(null)
        } else decode(FileProvider.getUriForFile(activity, "${activity.packageName}.import.qr.files", file), file)
    }
    init {
        // Old interrupted captures only. Nothing goes to shared storage or survives a successful scan.
        val cutoff = System.currentTimeMillis() - 3_600_000L
        directory.listFiles()?.filter { it.isFile && it.name.startsWith("qr-") && it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    fun request(fromCamera: Boolean, result: (String?) -> Unit) {
        if (callback != null) { result(null); return }
        callback = result
        try {
            if (fromCamera) {
                check(directory.isDirectory || directory.mkdirs())
                val file = File.createTempFile("qr-", ".jpg", directory)
                capture = file
                camera.launch(FileProvider.getUriForFile(activity, "${activity.packageName}.import.qr.files", file))
            } else gallery.launch(arrayOf("image/*"))
        } catch (_: Exception) {
            capture?.delete()
            capture = null
            complete(null)
        }
    }

    private fun decode(uri: Uri, temporary: File?) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try { runCatching { readQrImage(activity, uri) }.getOrNull() }
                finally { temporary?.delete() }
            }
            capture = null
            complete(result)
        }
    }

    private fun complete(value: String?) {
        val notify = callback
        callback = null
        notify?.invoke(value)
    }

    fun close() {
        scope.cancel()
        capture?.delete()
        capture = null
        callback = null
    }
}
