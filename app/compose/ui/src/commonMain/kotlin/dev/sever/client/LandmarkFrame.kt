package dev.sever.client

internal data class LandmarkFrame(val w: Int, val h: Int, val sourceW: Int, val sourceH: Int) {
    val scaleX: Float get() = w.toFloat() / sourceW
    val scaleY: Float get() = h.toFloat() / sourceH
}

/** Map the complete source rectangle onto the complete card; no camera/offset,
 * center crop, letterbox, edge feather, or preservation of source aspect ratio. */
internal fun fullLandmarkFrame(w: Int, h: Int, sourceW: Int, sourceH: Int): LandmarkFrame? =
    if (minOf(w, h, sourceW, sourceH) <= 0) null else LandmarkFrame(w, h, sourceW, sourceH)
