package dev.sever.vpn

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** A dedicated activity keeps VPN consent independent of the WebView lifecycle. */
class VpnPermissionActivity : Activity() {
    companion object {
        private val replies = VpnConsentReplies()
        private const val REQUEST = "lunaris_vpn_permission_request"
        fun cancel() { replies.forget() }
        fun launch(activity: Activity, intent: Intent, callback: (Boolean) -> Unit) {
            activity.startActivity(forUserGesture(activity, intent, callback))
        }
        // Only the system-bound tile or an in-app tap may present the existing, non-exported
        // consent screen. No config, account, profile or connect command travels in this intent.
        fun forUserGesture(context: android.content.Context, consent: Intent, callback: (Boolean) -> Unit): Intent {
            val id = replies.open(callback)
            return Intent(context, VpnPermissionActivity::class.java)
                // Intent identity also distinguishes immutable PendingIntents from rapid successive taps.
                .setAction("dev.sever.vpn.CONSENT.$id")
                .putExtra(REQUEST, id).putExtra("consent", consent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The owning operation may have been cancelled or the app process restarted.
        if (!replies.pending(intent.getStringExtra(REQUEST))) { finish(); return }
        if (savedInstanceState == null) {
            @Suppress("DEPRECATION")
            val consent = intent.getParcelableExtra<Intent>("consent")
            if (consent == null) { finishResult(false); return }
            @Suppress("DEPRECATION")
            startActivityForResult(consent, 1)
        }
    }

    @Deprecated("Android activity result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1) finishResult(resultCode == RESULT_OK)
    }

    override fun onDestroy() {
        if (isFinishing) replies.finish(intent.getStringExtra(REQUEST), false)
        super.onDestroy()
    }

    private fun finishResult(granted: Boolean) {
        replies.finish(intent.getStringExtra(REQUEST), granted)
        finish()
    }
}
