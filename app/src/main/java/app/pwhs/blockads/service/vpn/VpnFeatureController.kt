package app.pwhs.blockads.service.vpn

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.service.AdBlockVpnService
import app.pwhs.blockads.service.GoTunnelAdapter
import app.pwhs.blockads.worker.VpnResumeWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

internal class VpnFeatureController(
    private val context: Context,
    private val prefs: AppPreferences,
    private val adapter: GoTunnelAdapter,
    private val session: VpnSessionController,
    private val updateNotification: () -> Unit,
    private val capturesTailnet: () -> Boolean = { false },
    private val startTailscale: suspend () -> Unit = {},
) {
    private val lock = Mutex()

    suspend fun handle(action: String?, startedFromBoot: Boolean) = lock.withLock {
        when (action) {
            AdBlockVpnService.ACTION_START -> {
                if (!startedFromBoot) {
                    WorkManager.getInstance(context).cancelUniqueWork(VpnResumeWorker.WORK_NAME)
                    prefs.setAdBlockingEnabled(true)
                }
            }
            AdBlockVpnService.ACTION_STOP -> {
                WorkManager.getInstance(context).cancelUniqueWork(VpnResumeWorker.WORK_NAME)
                prefs.setAdBlockingEnabled(false)
            }
            AdBlockVpnService.ACTION_PAUSE_1H -> {
                prefs.setAdBlockingEnabled(false)
                WorkManager.getInstance(context).enqueueUniqueWork(
                    VpnResumeWorker.WORK_NAME, ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<VpnResumeWorker>()
                        .setInitialDelay(1, TimeUnit.HOURS).build()
                )
            }
            AdBlockVpnService.ACTION_TOGGLE_TAILSCALE -> {
                val enabled = !prefs.tailscale.isEnabledSnapshot()
                if (enabled && !TailscaleRoutingPolicy.supports(
                        prefs.getRoutingModeSnapshot(), prefs.getActiveProxyTypeSnapshot()
                    )) return@withLock false
                prefs.tailscale.setEnabled(enabled)
            }
        }
        val adBlocking = prefs.adBlockingEnabled.first()
        val tailscale = prefs.tailscale.isEnabledSnapshot()
        adapter.setFilteringEnabled(adBlocking)
        if (!tailscale) adapter.stopTailscale()
        // Turning one feature off while the other keeps the VPN alive used to reuse the same
        // tunnel, so a stalled tunnel stayed dead until BOTH were off. Rebuild it instead.
        val featureTurnedOff = action == AdBlockVpnService.ACTION_STOP ||
            (action == AdBlockVpnService.ACTION_TOGGLE_TAILSCALE && !tailscale)
        if (!VpnFeaturePolicy.needsVpn(adBlocking, tailscale)) {
            session.stop(showStoppedNotification = action != AdBlockVpnService.ACTION_PAUSE_1H)
        } else if (featureTurnedOff && (session.isRunning || session.isConnecting)) {
            session.restart()
        } else if (action == AdBlockVpnService.ACTION_RESTART ||
            (tailscale && (session.isRunning || session.isConnecting) && !adapter.isTailscaleActive())) {
            if (action != AdBlockVpnService.ACTION_RESTART && session.isRunning &&
                adapter.isEngineRunning() && capturesTailnet()) {
                startTailscale()
                updateNotification()
            } else session.restart()
        } else {
            if (!session.isRestarting) session.start(startedFromBoot)
            updateNotification()
        }
        true
    }
}
