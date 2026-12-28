package dev.sever.vpn

import org.junit.Assert.*
import org.junit.Test

class VpnConsentRepliesTest {
    @Test fun previousPermissionActivityCannotApproveOrDenyNewerGesture() {
        var serial = 0
        val pair = VpnConsentReplies { (++serial).toString() }
        val events = mutableListOf<String>()
        val first = pair.open { events += "ui=$it" }
        val latest = pair.open { events += "tile=$it" }
        pair.finish(first, true); pair.finish(first, false)
        assertFalse(pair.pending(first)); assertTrue(pair.pending(latest))
        assertEquals(listOf("ui=false"), events)
        pair.finish(latest, true)
        pair.finish(latest, false) // onDestroy following the real result
        assertEquals(listOf("ui=false", "tile=true"), events)
        assertFalse(pair.pending(latest))
    }
    @Test fun cancellationOrProcessDeathCannotReplayConsent() {
        val old = VpnConsentReplies()
        var called = false
        val previous = old.open { called = true }
        old.forget()
        old.finish(previous, true)
        VpnConsentReplies().finish(previous, true)
        assertFalse(called)
    }
}
