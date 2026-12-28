package dev.sever.vpn

import org.junit.Assert.*
import org.junit.Test

class MobileConnectionAttemptTest {
    private val idle = mapOf("status" to "disconnected", "can_start" to true)
    private val live = mapOf("status" to "connected", MobileConnectionAttempt.EXTRA to "live",
        "site_proxy_port" to 10808, "site_proxy_session" to 123L)

    @Test fun lostBindingDoesNotEndLiveSessionOrAllowDuplicateStart() {
        val gate = MobileConnectionAttempt()
        val guard = MobileGuardStatus()
        gate.begin("live", idle)
        assertTrue(gate.accept("live", "connected"))
        val unknown = guard.timeout(live)
        assertFalse(canStartVpn(unknown))
        assertFalse(canStartVpn(null))
        assertTrue(gate.accept("live", "connected"))
        assertEquals(live, guard.reconcile(unknown, live, false))
        assertFalse(canStartVpn(live))
        assertFalse(canStartVpn(mapOf("status" to "connecting", "can_start" to true)))
        assertFalse(canStartVpn(mapOf("status" to "error", "can_start" to false)))
    }

    @Test fun confirmedRestartAllowsRetryAndIgnoresQueuedOldSession() {
        val gate = MobileConnectionAttempt()
        val guard = MobileGuardStatus()
        assertTrue(gate.accept("live", "connected"))
        assertTrue(gate.accept(null, "disconnected"))
        val lost = guard.reconcile(live, idle, false)
        assertEquals("error", lost["status"])
        assertEquals(0, lost["site_proxy_port"])
        assertFalse(lost.containsKey("site_proxy_session"))
        assertTrue(canStartVpn(lost))
        assertFalse(gate.accept("live", "connected"))
        gate.begin("next", lost)
        assertTrue(gate.accept("next", "connected"))
        assertFalse(gate.accept("live", "connected"))
    }

    @Test fun idleRestartAndRequestedStopAreNotCrashes() {
        val guard = MobileGuardStatus()
        assertEquals(idle, guard.reconcile(idle, idle, false))
        assertEquals(idle, guard.reconcile(live, idle, true))
        val stopped = idle + (MobileConnectionAttempt.EXTRA to "live")
        assertEquals(stopped, guard.reconcile(live, stopped, false))
    }

    @Test fun deathBeforeAdmissionCannotLeaveStartPermanentlyPending() {
        var clock = 0L
        val gate = MobileConnectionAttempt { clock }
        gate.begin("new", idle)
        assertFalse(gate.accept(null, "disconnected"))
        clock = 5_000_000_000L
        assertTrue(gate.accept(null, "disconnected"))
        assertFalse(gate.accept("old", "connected"))
        assertTrue(gate.accept("new", "connected"))
    }

    @Test fun trafficBlockerIsNotReportedAsAnActiveConnectionAfterLoss() {
        val guard = MobileGuardStatus()
        val blocked = guard.observed(mapOf("status" to "error", "failure_guard_active" to true))
        assertFalse(canStartVpn(guard.timeout(blocked)))
        val retry = MobileConnectionAttempt().begin("retry", blocked)
        val lost = guard.reconcile(retry, idle, false)
        assertEquals(false, lost["failure_guard_active"])
        assertTrue(lost["error"].toString().contains("больше не действует"))
    }

    @Test fun startupAfterAUXReopenCanObserveCurrentService() {
        val gate = MobileConnectionAttempt()
        assertTrue(gate.accept("already-running-service", "connected"))
        assertTrue(gate.accept(null, "disconnected"))
    }

    @Test fun newSameCoreConnectErasesOldProxyFieldsAndRejectsLateOldSuccess() {
        val gate = MobileConnectionAttempt()
        gate.begin("old", emptyMap())
        assertTrue(gate.accept("old", "connected"))
        val reset = gate.begin("new", mapOf("status" to "connected", "site_proxy_port" to 10808,
            "site_proxy_session" to 123L, "error" to "old information"))
        assertEquals("connecting", reset["status"])
        assertEquals(0, reset["site_proxy_port"])
        assertEquals(0L, reset["site_proxy_session"])
        assertFalse(reset.containsKey("error"))
        assertFalse(gate.accept("old", "connected"))
        assertFalse(gate.accept(null, "connected"))
        assertFalse(gate.accept("old", "disconnected"))
        assertTrue(gate.accept("new", "connecting"))
        assertTrue(gate.accept("new", "connected"))
        assertFalse(gate.accept("old", "connected"))
    }

    @Test fun currentDisconnectedOrProcessDeathCannotBeRevivedByQueuedSuccess() {
        val gate = MobileConnectionAttempt()
        gate.begin("first", emptyMap())
        assertTrue(gate.accept("first", "connected"))
        assertTrue(gate.accept("first", "disconnected"))
        assertFalse(gate.accept("first", "connected"))
        assertTrue(gate.accept(null, "disconnected"))
        gate.begin("second", emptyMap())
        gate.retire()
        assertFalse(gate.accept("second", "connected"))
        assertFalse(gate.accept("first", "connected"))
        assertTrue(gate.accept(null, "disconnected"))
    }

    @Test fun preservesFailureGuardUntilMatchingNewStateAndAcceptsCurrentError() {
        val gate = MobileConnectionAttempt()
        val reset = gate.begin("new", mapOf("status" to "error", "failure_guard_active" to true))
        assertEquals("connecting",reset["status"])
        assertEquals(true,reset["failure_guard_active"])
        assertFalse(gate.accept("old","error"))
        assertTrue(gate.accept("new","error"))
        assertTrue(gate.accept("new","disconnected"))
        assertFalse(gate.accept("new","connected"))
    }
}
