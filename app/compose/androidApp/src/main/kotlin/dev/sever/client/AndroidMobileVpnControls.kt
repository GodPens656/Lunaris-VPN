package dev.sever.client

import android.content.Context
import android.content.Intent
import dev.sever.vpn.MobileOptionStore
import dev.sever.vpn.MobileSessionOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AndroidMobileVpnControls(context: Context) : MobileVpnControls {
    private val app = context.applicationContext

    override fun read(): MobileVpnSettings = MobileOptionStore.read(app).let {
        MobileVpnSettings(it.showSpeed, it.holdWakeLock, it.bypassEnabled, it.packages, it.guardOnFailure)
    }
    override fun save(value: MobileVpnSettings) = MobileOptionStore.write(app, MobileSessionOptions(
        value.showSpeed, value.holdWakeLock, value.bypassEnabled, value.excludedPackages, value.guardOnFailure))
    override suspend fun restoreDefaults() = withContext(Dispatchers.IO) { MobileOptionStore.restoreDefaults(app) }
    override fun releaseBlocker() = MobileOptionStore.releaseBlocker(app)
    override suspend fun apps(): List<LaunchableVpnApp> = withContext(Dispatchers.IO) {
        val pm = app.packageManager
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapNotNull { item ->
                val id = item.activityInfo?.packageName ?: return@mapNotNull null
                if (id == app.packageName || !MobileSessionOptions.validPackage(id)) return@mapNotNull null
                LaunchableVpnApp(id, item.loadLabel(pm)?.toString()?.take(160)?.ifBlank { id } ?: id)
            }.distinctBy { it.id }.sortedWith(compareBy<LaunchableVpnApp> { it.label.lowercase() }.thenBy { it.id })
    }
}
