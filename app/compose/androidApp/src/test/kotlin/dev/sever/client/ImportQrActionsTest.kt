package dev.sever.client

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Test
import org.junit.Assert.*

class ImportQrActionsTest {
    private fun qr(text: String, inverse: Boolean = false): Pair<Int, IntArray> {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 300, 300)
        val pixels = IntArray(matrix.width * matrix.height) { offset ->
            if (matrix.get(offset % matrix.width, offset / matrix.width) != inverse) 0xff000000.toInt()
            else 0xffffffff.toInt()
        }
        return matrix.width to pixels
    }

    @Test fun readQrImageLocallyWithoutNetwork() {
        val value = "https://example.invalid/sub"
        val (size, pixels) = qr(value)
        assertEquals(value, decodeImportQrPixels(size, size, pixels))
    }

    @Test fun decodeInvertedQr() {
        val value = "vless://dummy"
        val (size, pixels) = qr(value, true)
        assertEquals(value, decodeImportQrPixels(size, size, pixels))
    }

    @Test fun rejectUnrelatedQrAndShare() {
        assertNull(supportedImportShare("mailto:user@example.invalid"))
        assertNull(supportedImportShare("file:///private.txt"))
        assertNull(supportedImportShare("lunaris://other"))
        assertNull(supportedImportShare("x".repeat(25001)))
        val (size, pixels) = qr("mailto:user@example.invalid")
        assertNull(decodeImportQrPixels(size, size, pixels))
        assertNull(decodeImportQrPixels(10, 10, IntArray(9)))
    }

    @Test fun shareAcceptedAsDraftOnly() {
        val data = "https://example.invalid/sub"
        assertEquals(data, supportedImportShare("  $data  "))
        assertEquals("qwdtt://config?name=Demo", supportedImportShare("qwdtt://config?name=Demo"))
    }
}
