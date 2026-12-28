package dev.sever.client

import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.BinaryBitmap
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

// Shared bounded, local QR decoding for both JVM targets.
fun supportedImportShare(raw: String): String? {
    if (raw.length > 25000) return null
    val value = raw.trim()
    val first = value.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
    val prefixes = listOf("https://", "http://", "qwdtt://", "vless://", "trojan://", "hysteria2://", "hy2://",
        "lunaris://import://", "lunaris://import//")
    return value.takeIf { prefixes.any { first.startsWith(it, true) } || first.startsWith("{") }
}

fun decodeImportQrPixels(width: Int, height: Int, pixels: IntArray): String? {
    if (width <= 0 || height <= 0 || width.toLong() * height != pixels.size.toLong() || pixels.size > 4_000_000) return null
    val source = RGBLuminanceSource(width, height, pixels)
    val hints = mapOf(DecodeHintType.TRY_HARDER to true)
    for (candidate in listOf(source, source.invert())) {
        val text = runCatching { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(candidate)), hints).text }.getOrNull()
        if (text != null) return supportedImportShare(text)
    }
    return null
}

