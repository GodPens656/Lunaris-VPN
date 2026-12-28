package dev.sever.vpn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle

/** Only the UI process reads/writes SharedPreferences. The VPN process receives a per-connect snapshot. */
internal object MobileOptionStore {
    private const val PREFS = "lunaris_mobile_vpn_options_v1"
    const val EXTRA = "dev.sever.vpn.MOBILE_OPTIONS"
    const val RELEASE_BLOCKER = "dev.sever.vpn.RELEASE_FAILURE_GUARD"
    fun releaseBlocker(context: Context) {
        context.sendBroadcast(Intent(RELEASE_BLOCKER).setPackage(context.packageName),
            "${context.packageName}.permission.INTERNAL_TUN")
    }
    fun read(context: Context): MobileSessionOptions = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).run {
        MobileSessionOptions(getBoolean("speed", true), getBoolean("wake", true), getBoolean("bypass", false),
            MobileSessionOptions.normalizePackages(getStringSet("packages", emptySet()).orEmpty()),
            getBoolean("guard", false))
    }
    private fun editor(context: Context, value: MobileSessionOptions) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("speed", value.showSpeed).putBoolean("wake", value.holdWakeLock)
            .putBoolean("bypass", value.bypassEnabled).putBoolean("guard", value.guardOnFailure)
            .putStringSet("packages", MobileSessionOptions.normalizePackages(value.packages))
    fun write(context: Context, value: MobileSessionOptions) = editor(context, value).apply()
    // Called off the main thread, after explicit confirmation and native idle checks.
    fun restoreDefaults(context: Context) { check(editor(context, MobileSessionOptions()).commit()) }

    fun snapshot(context: Context): Bundle = read(context).let { value -> Bundle().apply {
        putBoolean("speed", value.showSpeed); putBoolean("wake", value.holdWakeLock)
        putBoolean("bypass", value.bypassEnabled); putBoolean("guard", value.guardOnFailure)
        putStringArrayList("packages", ArrayList(value.packages))
    } }
    fun from(intent: Intent): MobileSessionOptions = intent.getBundleExtra(EXTRA)?.run {
        MobileSessionOptions(getBoolean("speed", true), getBoolean("wake", true), getBoolean("bypass", false),
            MobileSessionOptions.normalizePackages(getStringArrayList("packages").orEmpty()), getBoolean("guard", false))
    } ?: MobileSessionOptions()

    /** Types come from the already active ordinary backend. No credentials or host fields are read. */
    fun isOrdinaryTransport(config: org.json.JSONObject, mihomo: org.json.JSONObject?): Boolean {
        fun ordinary(type: String?) = type in setOf("vless", "trojan", "hysteria2", "hy2")
        fun hasType(items: org.json.JSONArray?, key: String) = items != null &&
            (0 until items.length()).any { ordinary(items.optJSONObject(it)?.optString(key)?.lowercase()) }
        return if (mihomo != null) hasType(mihomo.optJSONArray("proxies"), "type") else
            hasType(config.optJSONArray("outbounds"), "type") ||
                hasType(config.optJSONObject("sever_xray")?.optJSONArray("outbounds"), "protocol")
    }

    /** One deny list for both TUN backends. Absent/invisible packages cannot be registered. */
    fun applyPackages(builder: VpnService.Builder, options: MobileSessionOptions, own: String, excludeOwn: Boolean) {
        options.bypassed(own, excludeOwn).forEach { pkg ->
            try { builder.addDisallowedApplication(pkg) }
            catch (e: PackageManager.NameNotFoundException) {
                if (pkg == own) throw e
                // An absent package cannot open sockets. Re-evaluated at the next connection.
            }
        }
    }
}
