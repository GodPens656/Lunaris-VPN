package dev.sever.client

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopImportQrTest {
    @Test fun decodeLocalPng() {
        val file = Files.createTempFile("lunaris-qr-test", ".png").toFile()
        try {
            val value = "https://example.invalid/sub"
            val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 250, 250)
            val image = BufferedImage(matrix.width, matrix.height, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
                image.setRGB(x, y, if (matrix.get(x, y)) 0 else 0xffffff)
            }
            ImageIO.write(image, "png", file)
            assertEquals(value, readDesktopImportQr(file))
        } finally { file.delete() }
    }

    @Test fun rejectUnrelatedDataAndNonImage() {
        assertNull(supportedImportShare("file:///private.txt"))
        val file = Files.createTempFile("lunaris-qr-text-test", ".png").toFile()
        try {
            file.writeText("not an image")
            assertNull(readDesktopImportQr(file))
        } finally { file.delete() }
    }
}
