package dev.sever.client

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel

/** Survives activity recreation, not a finished task or process death. No saved-instance flag. */
class TutorialViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("compose-tutorial", Context.MODE_PRIVATE)
    val session = TutorialSession(preferences.getString("offer", null), { value ->
        // Only written on an explicit permanent refusal or at the very last step.
        preferences.edit().putString("offer", value).commit()
    })
}
