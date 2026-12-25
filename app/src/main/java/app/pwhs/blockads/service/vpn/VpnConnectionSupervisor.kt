package app.pwhs.blockads.service.vpn

import android.content.Context
import android.net.LinkProperties
import android.net.Network
import android.os.PowerManager
import app.pwhs.blockads.R
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.service.ConnectionQualityProbe
import app.pwhs.blockads.service.ConnectionStatus
import app.pwhs.blockads.service.NetworkMonitor
import app.pwhs.blockads.utils.BatteryMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.launch
import timber.log.Timber

class VpnConnectionSupervisor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val appPrefs: AppPreferences,
    private val batteryMonitor: BatteryMonitor,
    private val isRunningProvider: () -> Boolean,
    private val isIdleProvider: () -> Boolean,
    private val socketProtector: (java.net.Socket) -> Boolean,
    private val isEngineRunning: () -> Boolean,
    private val onTearDownForRestart: suspend () -> Unit,
    private val onStartVpn: () -> Unit,
    private val onPhaseChanged: (String) -> Unit,
    private val onRefreshStats: suspend () -> Unit,
    private val onUpdateNotification: () -> Unit,
    private val onLinkPropertiesChanged: (LinkProperties?) -> Unit,
    private val onPhysicalNetworkLostChanged: (Boolean) -> Unit,
    private val onNetworkActiveChanged: (Network?) -> Unit,
    private val onRequestRestart: () -> Unit,
    private val tunStatsProvider: () -> String? = { null },
    private val recheckIpv6: () -> Unit = {},
) : VpnNetworkWatch {
    private var ipv6RecheckJob: kotlinx.coroutines.Job? = null

    /** Network changed: test IPv6 right away instead of waiting for the next probe tick. */
    private fun scheduleIpv6Recheck() {
        ipv6RecheckJob?.cancel()
        ipv6RecheckJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            delay(IPV6_RECHECK_SETTLE_MS)
            runCatching { recheckIpv6() }.onFailure { Timber.w(it, "IPv6 recheck failed") }
        }
    }


    companion object {
        private const val NETWORK_STABILIZATION_DELAY_MS = 2000L
        private const val BATTERY_CHECK_INTERVAL_MS = 5 * 60 * 1000L
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 30_000L
        private const val CONNECTION_PROBE_INTERVAL_MS = 60_000L
        private const val IPV6_RECHECK_SETTLE_MS = 2_000L
    }

    override val networkAvailableFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var networkMonitor: NetworkMonitor? = null
    private var networkSwitchJob: Job? = null
    private var batteryMonitoringJob: Job? = null
    private var notificationUpdateJob: Job? = null
    private var connectionQualityProbe: ConnectionQualityProbe? = null
    private var connectionProbeJob: Job? = null

    // Trạng thái màn hình: màn tắt thì dừng cập nhật thông báo/thống kê và giãn probe (BA-14).
    private val screenOn = MutableStateFlow(true)
    private val screenOnEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var screenReceiver: BroadcastReceiver? = null

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenOn.value = pm?.isInteractive != false
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> { screenOn.value = true; screenOnEvents.tryEmit(Unit) }
                    Intent.ACTION_SCREEN_OFF -> screenOn.value = false
                }
            }
        }
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
        runCatching { context.applicationContext.registerReceiver(r, f) }.onSuccess { screenReceiver = r }
    }

    private fun unregisterScreenReceiver() {
        screenReceiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        screenReceiver = null
    }

    fun initializeNetworkMonitor() {
        networkMonitor = NetworkMonitor(
            context = context,
            onNetworkAvailable = {
                onPhysicalNetworkLostChanged(false)
                onNetworkAvailable()
            },
            onNetworkLost = {
                Timber.d("Network lost")
                onPhysicalNetworkLostChanged(true)
            },
            onLinkPropertiesChanged = { lp ->
                onLinkPropertiesChanged(lp)
                scheduleIpv6Recheck()
            },
            onNetworkActiveChanged = onNetworkActiveChanged
        )
    }

    override fun startNetworkMonitoring() {
        networkMonitor?.startMonitoring()
    }

    override fun stopNetworkMonitoring() {
        networkMonitor?.stopMonitoring()
    }

    override fun isNetworkAvailable(): Boolean {
        return networkMonitor?.isNetworkAvailable() ?: true
    }

    fun onNetworkAvailable() {
        Timber.d("Network available - checking VPN status")
        networkAvailableFlow.tryEmit(Unit)

        networkSwitchJob?.cancel()
        networkSwitchJob = scope.launch {
            val autoReconnect = appPrefs.autoReconnect.first()
            val vpnWasEnabled = appPrefs.vpnEnabled.first()

            if (autoReconnect && vpnWasEnabled && isIdleProvider()) {
                Timber.d("Auto-reconnecting VPN after network became available")
                delay(NETWORK_STABILIZATION_DELAY_MS)
                if (isIdleProvider()) {
                    onStartVpn()
                }
            }
        }
    }

    override fun cancelNetworkSwitch() {
        networkSwitchJob?.cancel()
        networkSwitchJob = null
    }

    override fun startPeriodicMonitoring() {
        registerScreenReceiver()
        startBatteryMonitoring()
        startNotificationUpdates()
        startConnectionProbing()
    }

    override fun stopPeriodicMonitoring() {
        stopBatteryMonitoring()
        stopNotificationUpdates()
        stopConnectionProbing()
        unregisterScreenReceiver()
        ipv6RecheckJob?.cancel()
        ipv6RecheckJob = null
    }

    private fun startConnectionProbing() {
        connectionProbeJob?.cancel()
        connectionQualityProbe = ConnectionQualityProbe(socketProtector, isEngineRunning)

        connectionProbeJob = scope.launch {
            var consecutiveVpnStalls = 0
            var healthyStreak = 0
            val dataPath = TunDataPathMonitor()
            while (isRunningProvider()) {
                // Màn tắt: giãn 60s -> 5 -> 15 phút; màn bật lại thì probe sớm và dày lại.
                val wait = ProbeSchedule.nextDelayMs(screenOn.value, healthyStreak)
                if (withTimeoutOrNull(wait) { screenOnEvents.first() } != null) healthyStreak = 0
                if (!isRunningProvider()) break

                val probe = connectionQualityProbe ?: break
                val result = probe.runDiagnosis()
                Timber.d("ConnectionQualityProbe result: ${result.status} (physical=${result.physicalOk}, engine=${result.engineOk}, latency=${result.latencyMs}ms)")

                when (result.status) {
                    ConnectionStatus.NO_PHYSICAL_INTERNET -> {
                        consecutiveVpnStalls = 0
                        healthyStreak = 0
                        onPhysicalNetworkLostChanged(true)
                    }
                    ConnectionStatus.HEALTHY -> {
                        consecutiveVpnStalls = 0
                        healthyStreak++
                        onPhysicalNetworkLostChanged(false)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { recheckIpv6() }.onFailure { Timber.w(it, "IPv6 recheck failed") }
                        }
                        val stats = tunStatsProvider()
                        if (dataPath.isStalled(TunDataPathMonitor.parse(stats))) {
                            Timber.w("TUN data path stalled (apps send, no replies): $stats - restarting VPN session")
                            dataPath.reset()
                            onRequestRestart()
                        }
                    }
                    ConnectionStatus.VPN_TUNNEL_STALLED -> {
                        onPhysicalNetworkLostChanged(false)
                        consecutiveVpnStalls++
                        healthyStreak = 0
                        Timber.w("Tunnel engine not running (consecutive failures=$consecutiveVpnStalls)")
                        if (consecutiveVpnStalls >= 2) {
                            Timber.w("Tunnel engine stopped while physical internet is healthy - restarting VPN session")
                            consecutiveVpnStalls = 0
                            onRequestRestart()
                        }
                    }
                }
            }
        }
    }

    private fun stopConnectionProbing() {
        connectionProbeJob?.cancel()
        connectionProbeJob = null
        connectionQualityProbe = null
    }

    private fun startBatteryMonitoring() {
        batteryMonitoringJob?.cancel()
        batteryMonitoringJob = scope.launch {
            while (isRunningProvider()) {
                try {
                    delay(BATTERY_CHECK_INTERVAL_MS)
                    if (isRunningProvider()) {
                        batteryMonitor.logBatteryStatus()
                    }
                } catch (e: Exception) {
                    Timber.e("Error monitoring battery: $e")
                    break
                }
            }
        }
    }

    private fun stopBatteryMonitoring() {
        batteryMonitoringJob?.cancel()
        batteryMonitoringJob = null
    }

    private fun startNotificationUpdates() {
        notificationUpdateJob?.cancel()
        notificationUpdateJob = scope.launch {
            while (isRunningProvider()) {
                try {
                    // Màn tắt: không truy vấn DB/cập nhật thông báo, chờ SCREEN_ON.
                    if (!screenOn.value) screenOn.first { it }
                    onRefreshStats()
                    if (isRunningProvider() && screenOn.value) onUpdateNotification()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Error updating notification")
                }
                delay(NOTIFICATION_UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun stopNotificationUpdates() {
        notificationUpdateJob?.cancel()
        notificationUpdateJob = null
    }
}
