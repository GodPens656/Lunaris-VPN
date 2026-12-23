package dev.sever.client

import dev.sever.client.resources.Res
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.math.*

/** All water contours are defined in the original 640 × 360 painting. */
internal const val LANDMARK_W = 640
internal const val LANDMARK_H = 360
internal data class AtlasPoint(val x: Int, val y: Int)
internal enum class WaterKind { Surface, Fall }
internal data class WaterArea(val kind: WaterKind, val polygons: List<List<AtlasPoint>>,
    val holes: List<List<AtlasPoint>>)
internal data class SceneMarks(val water: List<WaterArea>)

private fun JsonElement.coord(): AtlasPoint {
    val a = jsonArray
    require(a.size == 2)
    return AtlasPoint(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int).also {
        require(it.x in 0..LANDMARK_W && it.y in 0..LANDMARK_H)
    }
}
private fun JsonArray.rings(): List<List<AtlasPoint>> = map { ring ->
    ring.jsonArray.map { it.coord() }.also { require(it.size >= 3) }
}
internal fun parseSceneMarks(text: String): Map<String, SceneMarks> =
    Json.parseToJsonElement(text).jsonObject.entries.associate { (code, raw) ->
        val scene = raw.jsonObject
        val areas = scene.getValue("water").jsonArray.map { r ->
            val w = r.jsonObject
            val kind = when (w.getValue("kind").jsonPrimitive.content) {
                "water" -> WaterKind.Surface
                "fall" -> WaterKind.Fall
                else -> error("Unknown water kind in ${code}")
            }
            WaterArea(kind, w.getValue("polygons").jsonArray.rings().also { require(it.isNotEmpty()) },
                w["holes"]?.jsonArray?.rings().orEmpty())
        }
        code.lowercase() to SceneMarks(areas)
    }

internal object LandmarkMotionMetadata {
    private val lock = Mutex()
    private var loaded: Map<String, SceneMarks>? = null
    suspend fun all(): Map<String, SceneMarks> = lock.withLock {
        loaded ?: parseSceneMarks(Res.readBytes("files/landmark-motion.json").decodeToString())
            .also { loaded = it }
    }
}

/** Rasterize polygons (union, then subtract holes) by testing actual pixel centres. */
internal fun waterPixels(area: WaterArea): BooleanArray {
    val mask = BooleanArray(LANDMARK_W * LANDMARK_H)
    fun paint(ring: List<AtlasPoint>, value: Boolean) {
        val intersections = DoubleArray(ring.size)
        val top = ring.minOf { it.y }.coerceAtLeast(0)
        val bottom = ring.maxOf { it.y }.coerceAtMost(LANDMARK_H)
        for (y in top until bottom) {
            val cy = y + 0.5
            var count = 0
            var a = ring.last()
            for (b in ring) {
                if ((a.y > cy) != (b.y > cy))
                    intersections[count++] = a.x + (cy - a.y) * (b.x - a.x) / (b.y - a.y)
                a = b
            }
            intersections.sort(0, count)
            var k = 0
            while (k + 1 < count) {
                val x0 = ceil(intersections[k] - 0.5).toInt().coerceIn(0, LANDMARK_W)
                val x1 = ceil(intersections[k + 1] - 0.5).toInt().coerceIn(0, LANDMARK_W)
                if (x1 > x0) mask.fill(value, y * LANDMARK_W + x0, y * LANDMARK_W + x1)
                k += 2
            }
        }
    }
    area.polygons.forEach { paint(it, true) }
    area.holes.forEach { paint(it, false) }
    return mask
}

/** Source and destination of EVERY possible shift are inside the same water mask. Each
 * prepared band has a safety margin; even around islands we never drag land into water. */
internal data class WaterBand(val x: Int, val y: Int, val w: Int, val h: Int, val pad: Int,
    val fall: Boolean, val depth: Float, val phase: Float) {
    fun shift(angle: Float): Int = if (fall) {
        // A downward travelling pulse, sampled upstream so the foam moves down, not sideways.
        -(pad * (0.50f + 0.34f * sin(phase - 2f * angle) +
            0.16f * sin(phase * 0.68f - 3f * angle))).roundToInt().coerceIn(0, pad)
    } else {
        val wave = 0.73f * sin(phase - angle) + 0.27f * sin(phase * 0.69f - 2f * angle)
        (wave * minOf(pad.toFloat(), 1.00f + 2.1f * depth)).roundToInt().coerceIn(-pad, pad)
    }
}

/** Build only when a new country is loaded (off the UI thread), never on an animation frame. */
internal fun compileWater(area: WaterArea): List<WaterBand> {
    val mask = waterPixels(area)
    val fall = area.kind == WaterKind.Fall
    val outer = if (fall) LANDMARK_W else LANDMARK_H
    val inner = if (fall) LANDMARK_H else LANDMARK_W
    val loY = area.polygons.minOf { ring -> ring.minOf { it.y } }
    val hiY = area.polygons.maxOf { ring -> ring.maxOf { it.y } }
    fun allowed(o: Int, i: Int) = if (fall) mask[i * LANDMARK_W + o] else mask[o * LANDMARK_W + i]
    val bands = ArrayList<WaterBand>()
    fun scan(row: Int, thickness: Int) {
        var i = 0
        while (i < inner) {
            while (i < inner && (!allowed(row, i) || thickness == 2 && !allowed(row + 1, i))) i++
            val start = i
            while (i < inner && allowed(row, i) && (thickness != 2 || allowed(row + 1, i))) i++
            val len = i - start
            val pad = minOf(if (fall) 4 else 3, (len - 1).coerceAtLeast(0) / 3)
            if (pad == 0) continue
            val a = start + pad
            val stop = if (fall) i else i - pad
            if (stop <= a) continue
            // Stagger the short vertical intervals of a waterfall; leave long, coherent
            // horizontal wave fronts in lakes and rivers. The original reflected colours survive.
            var head = a
            val step = if (fall) 26 else 164
            while (head < stop) {
                val next = minOf(head + step, stop)
                val x = if (fall) row else head
                val y = if (fall) head else row
                val w = if (fall) thickness else next - head
                val h = if (fall) next - head else thickness
                val depth = ((y.toFloat() - loY) / (hiY - loY).coerceAtLeast(1)).coerceIn(0f, 1f)
                val phase = if (fall) y * 0.135f + x * 0.031f
                    else y * (0.19f - 0.066f * depth) + (x + w * 0.5f) * 0.0035f
                bands += WaterBand(x, y, w, h, pad, fall, depth, phase)
                head = next
            }
        }
    }
    var row = 0
    while (row < outer) {
        val thickness = minOf(2, outer - row)
        val old = bands.size
        scan(row, thickness)
        // Retain narrow streams and tiny distant pools without touching their shores.
        if (bands.size == old && thickness == 2) { scan(row, 1); scan(row + 1, 1) }
        row += thickness
    }
    return bands
}
