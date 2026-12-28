package dev.sever.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QuickTilePolicyTest {
    private val idle = TileNativeState("disconnected", true, false)
    private val live = TileNativeState("connected", false, false)
    private val known = QuickTileEngineState("disconnected", true)

    @Test fun activeRequiresActualServiceEvenWhenRepositoryOrEngineThinksConnected() {
        val stale = known.copy(status = "connected")
        assertFalse(tileDisplay(null, stale, true).active)
        assertEquals(TileAction.None, tileDisplay(null, stale, true).action)
        assertFalse(tileDisplay(idle, stale, true).active)
        val reported = tileDisplay(live, null, false) // foreground service outlived launcher
        assertTrue(reported.active)
        assertEquals(TileAction.Disconnect, reported.action)
    }

    @Test fun setupDoesNotInventAServerAndLongPressIsNotNeededToRecover() {
        assertEquals(TileAction.Setup, tileDisplay(idle, null, false).action)
        assertEquals(TileAction.Setup, tileDisplay(idle, known.copy(hasTarget = false), true).action)
        assertEquals(TileAction.Connect, tileDisplay(idle, known, true).action)
    }

    @Test fun transitIsNotActiveButRealSelectionCanBeCancelled() {
        val selecting = tileDisplay(idle, known.copy(status = "connecting"), true)
        assertFalse(selecting.active)
        assertEquals(TileAction.Cancel, selecting.action)
        assertEquals(TileAction.Cancel, tileDisplay(idle.copy(status = "connecting"), null, false).action)
        assertEquals(TileAction.None, tileDisplay(live.copy(status = "disconnecting"), known, true).action)
    }

    @Test fun failClosedAndUnknownStatesNeverMutateVpn() {
        assertEquals(TileAction.OpenApp, tileDisplay(idle.copy(guard = true), known, true).action)
        assertEquals(TileAction.None, tileDisplay(idle.copy(canStart = false), known, true).action)
        assertEquals(TileAction.None, tileDisplay(idle.copy(status = "unknown"), known, true).action)
        assertEquals(TileAction.Connect, tileDisplay(idle.copy(status = "error"), known, true).action)
    }

    @Test fun doubleTapWhileLockedOrBusyCannotRunASecondCommand() {
        var tick = 0L
        val gate = TileTapGate { tick }
        assertTrue(gate.enter()); assertFalse(gate.enter())
        gate.leave(); tick = 649
        assertFalse(gate.enter())
        tick = 650; assertTrue(gate.enter())
        tick = 5000; assertFalse(gate.enter())
        gate.leave(); assertTrue(gate.enter())
    }

    @Test fun stalePresentedDirectionNeverBecomesItsOpposite() = runBlocking {
        var commands = 0
        for (pair in listOf(TileAction.Connect to TileAction.Disconnect, TileAction.Disconnect to TileAction.Connect,
                TileAction.Cancel to TileAction.Disconnect, TileAction.Connect to TileAction.Setup,
                TileAction.Disconnect to TileAction.OpenApp, TileAction.Cancel to TileAction.None)) {
            assertFalse(applyTileCommand(pair.first, {true}, {pair.second}, {error("not asked")}) { commands++ })
        }
        assertEquals(0, commands)
    }

    @Test fun aPreviousTapCannotStopADifferentConnectedSession() {
        val old = tileDisplay(live.copy(session = "first"), known, true)
        val new = tileDisplay(live.copy(session = "next"), known, true)
        assertFalse(tileCommandStillMatches(old.action, new.action, old.session, new.session))
        assertTrue(tileCommandStillMatches(old.action, old.action, old.session, old.session))
        assertFalse(tileCommandStillMatches(TileAction.Cancel, TileAction.Cancel, null, "new"))
    }

    @Test fun consentMayBeRevokedAfterTapOrIntentSupersededWhileReading() = runBlocking {
        var current = true
        assertFalse(applyTileCommand(TileAction.Connect, { current }, { TileAction.Connect }, { false }) {
            fail("revoked consent")
        })
        assertFalse(applyTileCommand(TileAction.Connect, { current }, { current = false; TileAction.Connect },
            { error("the newer command won") }) { fail("stale dispatch") })
    }

    @Test fun disconnectAndCancelNeverAskForOrTakeVpnOwnership() = runBlocking {
        val commands = mutableListOf<Boolean>()
        for (a in listOf(TileAction.Connect, TileAction.Cancel, TileAction.Disconnect))
            assertTrue(applyTileCommand(a, {true}, {a}, { check(a == TileAction.Connect); true }) { commands.add(it) })
        assertEquals(listOf(true, false, false), commands)
    }
}
