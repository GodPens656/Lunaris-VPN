package dev.sever.client

import java.nio.file.Files
import kotlin.test.*

class DesktopTutorialStoreTest {
    @Test fun separateProcessesSeeOnlyExplicitChoices() {
        val dir = Files.createTempDirectory("lunaris-tour-test")
        val marker = dir.resolve("compose-tutorial")
        try {
            val first = desktopTutorial(dir.toFile())
            first.decline()
            assertFalse(Files.exists(marker))
            val second = desktopTutorial(dir.toFile())
            assertEquals(TutorialPage.Invite, second.page)
            second.start()
            for (p in TutorialPage.entries.drop(1)) second.next(p)
            assertEquals(TUTORIAL_REVISION.toString(), Files.readString(marker))
            assertNull(desktopTutorial(dir.toFile()).page)
            // Simulate the upgrade of a client with no tutorial-completion marker.
            Files.delete(marker)
            desktopTutorial(dir.toFile()).apply { checkDontRemind(true); decline() }
            assertEquals(NEVER_PROMPT, Files.readString(marker))
            assertNull(desktopTutorial(dir.toFile()).page)
            assertEquals(listOf(marker.toFile()), dir.toFile().listFiles()!!.toList())
        } finally {
            Files.deleteIfExists(marker)
            Files.deleteIfExists(dir)
        }
    }
}
