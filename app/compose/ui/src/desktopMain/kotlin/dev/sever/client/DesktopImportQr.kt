package dev.sever.client

import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Read only the chosen local image; subsample before allocating pixel memory.
internal fun readDesktopImportQr(file: File): String? {
    if (!file.isFile || file.length() !in 1L..40_000_000L) return null
    return ImageIO.createImageInputStream(file)?.use { stream ->
        val readers = ImageIO.getImageReaders(stream)
        if (!readers.hasNext()) return@use null
        val reader = readers.next()
        try {
            reader.setInput(stream, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0 || width > 50_000 || height > 50_000) return@use null
            var sample = 1
            while ((width.toLong() / sample + 1) * (height.toLong() / sample + 1) > 4_000_000L) sample *= 2
            val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
            val image = reader.read(0, params)
            try {
                if (image.width.toLong() * image.height !in 1L..4_000_000L) null
                else decodeImportQrPixels(image.width, image.height,
                    image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
            } finally { image.flush() }
        } finally { reader.dispose() }
    }
}

internal fun chooseImportQrFile(scope: CoroutineScope, result: (String?) -> Unit) {
    EventQueue.invokeLater {
        val file = runCatching {
            val chooser = JFileChooser().apply {
                dialogTitle = "Выберите изображение с QR-кодом"
                fileSelectionMode = JFileChooser.FILES_ONLY
                isAcceptAllFileFilterUsed = false
                fileFilter = FileNameExtensionFilter("Изображения (*.png, *.jpg, *.bmp, *.gif)", "png", "jpg", "jpeg", "bmp", "gif")
            }
            val parent = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            if (chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
        }.getOrNull()
        scope.launch {
            result(if (file == null) null else withContext(Dispatchers.IO) {
                runCatching { readDesktopImportQr(file) }.getOrNull()
            })
        }
    }
}
