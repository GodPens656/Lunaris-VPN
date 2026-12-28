package dev.sever.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

object NativeEngine {
    init {
        val library = System.getProperty("lunaris.native.library")
        if (library == null) System.loadLibrary("lunaris_backend") else System.load(library)
    }

    private external fun initializeEdition(data: String, assets: String, bridge: Any?, lite: Boolean): String
    private external fun dispatch(method: String, args: String): String
    external fun runBackgroundCommand(): Boolean
    external fun desktopDataDirectory(): String

    fun client(data: String, assets: String = "", bridge: Any? = null) = object : Client {
        override suspend fun start(): JsonObject = withContext(Dispatchers.IO) {
            unpack(initializeEdition(data, assets, bridge, buildEditionIsLite)).jsonObject
        }

        override suspend fun request(method: String, args: JsonObject): JsonElement =
            withContext(Dispatchers.IO) { unpack(dispatch(method, args.toString())) }
    }

    private fun unpack(response: String): JsonElement {
        val result = Json.parseToJsonElement(response).jsonObject
        result.text("error")?.let { error(it) }
        return result["ok"] ?: JsonNull
    }
}
