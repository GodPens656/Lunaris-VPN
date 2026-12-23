package dev.sever.client

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// Increment only when a release ships a new tour, not on ordinary version bumps.
internal const val TUTORIAL_REVISION = 1
internal const val NEVER_PROMPT = "never"

internal enum class TutorialPage { Invite, Import, Server, Connection, Appearance }

/**
 * One instance per foreground app launch (retained for Android rotation / Windows tray).
 * The only disk values are "never" or the last completed revision. A fresh process
 * never restores an unfinished tour, an unticked refusal or the invitation checkbox.
 */
class TutorialSession(
    initialMarker: String?,
    private val saveMarker: (String) -> Boolean,
    private val revision: Int = TUTORIAL_REVISION,
) {
    private var marker = initialMarker
    init { require(revision > 0) }

    internal var page by mutableStateOf(
        if (marker == NEVER_PROMPT || (marker?.toIntOrNull() ?: 0) >= revision) null else TutorialPage.Invite
    )
        private set
    internal var dontRemind by mutableStateOf(false)
        private set
    internal var saveFailed by mutableStateOf(false)
        private set

    internal fun checkDontRemind(checked: Boolean) {
        if (page == TutorialPage.Invite) {
            dontRemind = checked
            saveFailed = false
        }
    }

    /** Back, outside tap, or an unfinished tour: never persist an implicit decision. */
    internal fun closeForNow() {
        page = null
        dontRemind = false
        saveFailed = false
    }

    internal fun decline() {
        if (page != TutorialPage.Invite) return
        if (!dontRemind || write(NEVER_PROMPT)) closeForNow()
    }

    /** Also available from Settings, even after a permanent opt-out. */
    internal fun start() {
        dontRemind = false
        saveFailed = false
        page = TutorialPage.Import
    }

    internal fun back(from: TutorialPage) {
        if (page == from && from.ordinal > TutorialPage.Import.ordinal) {
            saveFailed = false
            page = TutorialPage.entries[from.ordinal - 1]
        }
    }

    internal fun next(from: TutorialPage) {
        if (page != from || from == TutorialPage.Invite) return
        if (from != TutorialPage.Appearance) {
            page = TutorialPage.entries[from.ordinal + 1]
            return
        }
        // Replaying an older client must never erase an opt-out or a newer completion.
        if (marker == NEVER_PROMPT || (marker?.toIntOrNull() ?: 0) >= revision ||
            write(revision.toString())) closeForNow()
    }

    private fun write(value: String): Boolean {
        val ok = saveMarker(value)
        if (ok) marker = value
        saveFailed = !ok
        return ok
    }
}
