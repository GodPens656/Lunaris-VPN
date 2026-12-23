package dev.sever.client

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Only this small marker, never profiles or credentials, lives in the UI preferences. */
internal fun desktopTutorial(dataDirectory: File): TutorialSession {
    val directory = dataDirectory.toPath()
    val marker = directory.resolve("compose-tutorial")
    val initial = runCatching { Files.readString(marker).trim() }.getOrNull()
    return TutorialSession(initial, { value ->
        runCatching {
            Files.createDirectories(directory)
            val temp = Files.createTempFile(directory, "compose-tutorial-", ".tmp")
            try {
                Files.writeString(temp, value)
                try {
                    Files.move(temp, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, marker, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        }.isSuccess
    })
}
