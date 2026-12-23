package dev.sever.client

import kotlinx.serialization.json.*

internal const val ATLAS_MAX_FILE = 4L * 1024 * 1024
internal const val ATLAS_MAX_PACK = 96L * 1024 * 1024
internal const val ATLAS_BASE = "https://github.com/GodPens656/Lunaris-VPN/releases/download/atlas-v1/"
internal fun atlasKind(pixel: Boolean) = if (pixel) "pixel" else "realistic"
internal fun atlasUrl(pixel: Boolean) = ATLAS_BASE + "lunaris-atlas-" + atlasKind(pixel) + "-v1.zip"

internal data class AtlasEntry(val bytes: Long, val sha: String)
internal data class AtlasPack(val pixel: Boolean, val url: String, val bytes: Long, val sha: String, val files: Map<String, AtlasEntry>)

internal fun parseAtlasManifest(data: ByteArray): Map<Boolean, AtlasPack> {
    require(data.size in 1..64 * 1024)
    val root = Json.parseToJsonElement(data.decodeToString()).jsonObject
    require(root.getValue("schema").jsonPrimitive.int == 1 && root.getValue("version").jsonPrimitive.content == "v1")
    val built = root.getValue("builtins").jsonArray.map { it.jsonPrimitive.content }
    require(built.size == atlasBuiltins.size && built.toSet() == atlasBuiltins)
    val packs = root.getValue("packs").jsonObject
    require(packs.keys == setOf("pixel", "realistic"))
    val hex = Regex("[0-9a-f]{64}")
    fun hash(j: JsonObject) = j.getValue("sha256").jsonPrimitive.content.also { require(it.matches(hex)) }
    return listOf(false, true).associateWith { pixel ->
        val p = packs.getValue(atlasKind(pixel)).jsonObject
        val files = p.getValue("files").jsonObject.mapValues { (_, v) ->
            val e = v.jsonObject
            AtlasEntry(e.getValue("bytes").jsonPrimitive.long.also { require(it in 1..ATLAS_MAX_FILE) }, hash(e))
        }
        require(files.keys == if (pixel) atlasLandmarks.keys else atlasLandmarks.keys - atlasBuiltins)
        val bytes = p.getValue("bytes").jsonPrimitive.long
        require(bytes in files.values.sumOf { it.bytes }..ATLAS_MAX_PACK)
        require(p.getValue("url").jsonPrimitive.content == atlasUrl(pixel))
        AtlasPack(pixel, atlasUrl(pixel), bytes, hash(p), files)
    }
}
