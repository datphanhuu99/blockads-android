package app.pwhs.blockads.worker

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.service.AdBlockVpnService
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * ColorOS/OEM battery managers and the low-memory killer SIGKILL the VPN process; Android does
 * not restart it, so the phone sits without a working VPN until the user toggles the app.
 * `vpnEnabled` stays true in that case (only user stop / revoke clear it), so periodically
 * bring the service back when it should be running but is not.
 */
class VpnWatchdogWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        const val WORK_NAME = "vpn_watchdog_work"

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<VpnWatchdogWorker>(15, TimeUnit.MINUTES).build(),
            )
        }
    }

    override suspend fun doWork(): Result {
        val prefs = AppPreferences(applicationContext)
        if (!prefs.autoReconnect.first() || !prefs.vpnEnabled.first()) return Result.success()
        if (prefs.routingMode.first() == AppPreferences.ROUTING_MODE_ROOT) return Result.success()
        if (AdBlockVpnService.isRunning || AdBlockVpnService.isConnecting ||
            AdBlockVpnService.isRestarting || AdBlockVpnService.isStopping
        ) return Result.success()
        // Permission gone (another VPN took over / user revoked) — needs the UI, don't fight it.
        if (VpnService.prepare(applicationContext) != null) return Result.success()

        Timber.w("Watchdog: VPN should be running but the service is dead — restarting")
        return try {
            val intent = Intent(applicationContext, AdBlockVpnService::class.java).apply {
                action = AdBlockVpnService.ACTION_START
                putExtra(AdBlockVpnService.EXTRA_STARTED_FROM_BOOT, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(intent)
            } else {
                applicationContext.startService(intent)
            }
            Result.success()
        } catch (e: Exception) {
            // Android 12+ may refuse a background FGS start unless battery optimisation is off.
            Timber.e(e, "Watchdog failed to restart VPN")
            Result.success()
        }
    }
}
