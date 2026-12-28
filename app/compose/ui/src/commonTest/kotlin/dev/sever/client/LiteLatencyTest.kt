package dev.sever.client

import kotlinx.serialization.json.*
import kotlin.test.*

class LiteLatencyTest {
    @Test fun thresholdsDependOnMethod() {
        for (ms in listOf(null, 0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(LiteLatencyTint.Empty, liteLatencyTint("proxy", ms))
        }
        for (ms in listOf(1.0, 600.0, 601.0, 799.0, 799.9)) assertEquals(LiteLatencyTint.Green, liteLatencyTint("proxy",ms))
        for (ms in listOf(800.0, 1000.0)) assertEquals(LiteLatencyTint.Yellow, liteLatencyTint("proxy",ms))
        assertEquals(LiteLatencyTint.Red, liteLatencyTint("proxy",1000.1))
        for (m in listOf("tcp","icmp")) {
            for(ms in listOf(1.0,40.0)) assertEquals(LiteLatencyTint.Green,liteLatencyTint(m,ms))
            for(ms in listOf(41.0,80.0)) assertEquals(LiteLatencyTint.Yellow,liteLatencyTint(m,ms))
            assertEquals(LiteLatencyTint.Red,liteLatencyTint(m,81.0))
        }
        assertEquals(LiteLatencyTint.Neutral, liteLatencyTint("unknown", 69.0))
    }

    @Test fun incyUsesItsOwnBoundaries() {
        for (ms in listOf(null, 0.0, -1.0, 0.999, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertEquals(LiteLatencyTint.Empty, liteLatencyTint("incy", ms))
        }
        for (ms in listOf(1.0, 50.0, 79.0, 79.999)) assertEquals(LiteLatencyTint.Green, liteLatencyTint("incy", ms))
        for (ms in listOf(80.0, 100.0, 119.0, 119.999)) assertEquals(LiteLatencyTint.Yellow, liteLatencyTint("incy", ms))
        for (ms in listOf(120.0, 120.001, 1250.0)) assertEquals(LiteLatencyTint.Red, liteLatencyTint("incy", ms))
    }

    @Test fun selectedKeyAndMethodMustBothMatchTheActualResult() {
        val state = Json.parseToJsonElement("""{"selected":"a","latency_method_used":"proxy","latency":{"a":{"label":"800 мс","milliseconds":800,"error":null},"b":{"milliseconds":2}}}""").jsonObject
        assertEquals(800.0, liteLatencyResult(state,"a","proxy")?.number("milliseconds"))
        assertNull(liteLatencyResult(state,"b","proxy"))
        // Unlike the main control, the picker may show another row's matching sample.
        assertEquals(2.0, liteProfileLatencyResult(state,"b","proxy")?.number("milliseconds"))
        assertNull(liteProfileLatencyResult(state,"b","icmp"))
        assertNull(liteProfileLatencyResult(state,"missing","proxy"))
        assertNull(liteLatencyResult(state,"a","tcp"))
        assertNull(liteLatencyResult(state,null,"proxy"))
        val switched=JsonObject(state + ("selected" to JsonPrimitive("c")))
        assertNull(liteLatencyResult(switched,"c","proxy"))
        val failed=Json.parseToJsonElement("""{"selected":"a","latency_method_used":"proxy","latency":{"a":{"error":"тайм-аут","milliseconds":800}}}""").jsonObject
        assertEquals(LiteLatencyTint.Failed, liteResultTint("proxy", liteLatencyResult(failed,"a","proxy")))
        assertEquals(LiteLatencyTint.Failed, liteResultTint("proxy", liteProfileLatencyResult(failed,"a","proxy")))
        assertEquals(LiteLatencyTint.Empty, liteResultTint("tcp", liteProfileLatencyResult(failed,"a","tcp")))
        assertEquals(LiteLatencyTint.Empty, liteResultTint("proxy", liteProfileLatencyResult(failed,"b","proxy")))
    }
}
