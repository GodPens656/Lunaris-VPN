package dev.sever.client

import kotlin.test.*

class TutorialSessionTest {
    private class Install(var marker: String? = null, var writable: Boolean = true) {
        var saves = 0
        fun launch(revision: Int = 1) = TutorialSession(marker, { value ->
            saves++
            if (writable) marker = value
            writable
        }, revision)
    }

    private fun finish(session: TutorialSession) {
        session.start()
        for (page in TutorialPage.entries.drop(1)) {
            assertEquals(page, session.page)
            session.next(page)
        }
    }

    @Test fun firstLaunchAndLegacyUpdatesOfferUntickedInvite() {
        for (marker in listOf(null, "", "invalid", "0")) {
            val session = Install(marker).launch()
            assertEquals(TutorialPage.Invite, session.page)
            assertFalse(session.dontRemind)
        }
    }

    @Test fun ordinaryNoDeclinesOnlyThisLaunch() {
        val install = Install()
        val open = install.launch()
        open.decline()
        assertNull(open.page)
        assertEquals(0, install.saves)
        val next = install.launch()
        assertEquals(TutorialPage.Invite, next.page)
        assertFalse(next.dontRemind)
    }

    @Test fun checkedNoSurvivesAllUpdatesAndManualReplay() {
        val install = Install()
        val open = install.launch()
        open.checkDontRemind(true)
        open.decline()
        assertNull(open.page)
        assertEquals(NEVER_PROMPT, install.marker)
        val upgraded = install.launch(2)
        assertNull(upgraded.page)
        finish(upgraded)
        assertNull(upgraded.page)
        assertNull(install.launch(3).page)
        assertEquals(1, install.saves)
    }

    @Test fun outsideDismissAndInterruptedTourNeverPersistAnOptOut() {
        val install = Install()
        install.launch().apply { checkDontRemind(true); closeForNow() }
        val again = install.launch()
        assertEquals(TutorialPage.Invite, again.page)
        again.checkDontRemind(true)
        again.start()
        assertFalse(again.dontRemind)
        again.next(TutorialPage.Import)
        assertEquals(TutorialPage.Server, again.page)
        assertEquals(TutorialPage.Invite, install.launch().page) // process lost mid-step
        again.closeForNow()
        assertNull(again.page)
        assertEquals(0, install.saves)
    }

    @Test fun finishedRevisionSuppressesItselfButOffersNewTutorial() {
        val install = Install()
        val session = install.launch()
        finish(session)
        assertNull(session.page)
        assertNull(install.launch().page)
        assertEquals(TutorialPage.Invite, install.launch(2).page)
        finish(install.launch(2))
        assertEquals("2", install.marker)
        assertNull(install.launch(2).page)
        finish(install.launch(1))
        assertEquals("2", install.marker)
    }

    @Test fun backAndStaleCallbacksDoNotSkipSteps() {
        val session = Install().launch()
        session.start()
        session.next(TutorialPage.Server)
        session.back(TutorialPage.Import)
        assertEquals(TutorialPage.Import, session.page)
        session.next(TutorialPage.Import)
        session.next(TutorialPage.Import)
        assertEquals(TutorialPage.Server, session.page)
        session.back(TutorialPage.Server)
        assertEquals(TutorialPage.Import, session.page)
    }

    @Test fun permanentChoiceMustActuallyBeSaved() {
        val install = Install(writable = false)
        val session = install.launch()
        session.checkDontRemind(true)
        session.decline()
        assertTrue(session.saveFailed)
        assertEquals(TutorialPage.Invite, session.page)
        assertNull(install.marker)
        install.writable = true
        session.decline()
        assertFalse(session.saveFailed)
        assertNull(install.launch().page)
    }

    @Test fun completionCanBeRetriedOrDismissedOnWriteFailure() {
        val install = Install(writable = false)
        val session = install.launch()
        finish(session)
        assertEquals(TutorialPage.Appearance, session.page)
        assertTrue(session.saveFailed)
        assertEquals(TutorialPage.Invite, install.launch().page)
        install.writable = true
        session.next(TutorialPage.Appearance)
        assertNull(session.page)
        assertNull(install.launch().page)
    }
}
