package dev.sever.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class AndroidConnectionControlTest {
    private class Service(var status: String) : Client {
        val commands = mutableListOf<String>()
        val firstPoll = CompletableDeferred<Unit>()
        private fun state(phase: String) = buildJsonObject {
            put("platform", "android")
            put("status", phase)
            putJsonObject("settings") {}
        }
        override suspend fun start() = state("disconnected")
        override suspend fun request(method: String, args: JsonObject): JsonElement {
            when (method) {
                "snapshot" -> firstPoll.await()
                "connect", "disconnect", "toggle" -> commands += method
                else -> return JsonNull
            }
            return state(status)
        }
    }

    private fun exercise(phase: String, beforeTap: String, expected: List<String>) = runBlocking {
        val service = Service(phase)
        val model = LunarisModel(service, this)
        val polling = launch(start = CoroutineStart.UNDISPATCHED) { model.poll { 10_000L } }
        try {
            assertNull(model.snapshot, "Do not show the engine's stale disconnected state")
            service.firstPoll.complete(Unit)
            withTimeout(3_000) {
                while (model.snapshot == null) yield()
                assertEquals(phase, model.snapshot?.text("status"))
                service.status = beforeTap
                model.toggleConnection()
                while (model.togglePending) yield()
            }
            assertEquals(expected, service.commands)
            assertEquals(beforeTap, model.snapshot?.text("status"))
        } finally {
            polling.cancelAndJoin()
        }
    }

    @Test fun recoveredVpnIsNeitherRestartedNorDisconnected() {
        exercise("error", "connected", emptyList())
        exercise("disconnected", "connecting", emptyList())
    }

    @Test fun explicitCommandsPreserveTapIntent() {
        exercise("connected", "disconnected", listOf("disconnect"))
        exercise("disconnected", "disconnected", listOf("connect"))
    }
}
