package app.pwhs.blockads.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import timber.log.Timber

/**
 * Monitors network connectivity changes and notifies when network is available or lost.
 *
 * Note: This monitor requires NET_CAPABILITY_VALIDATED, which means it waits for the network
 * to be fully validated before triggering onNetworkAvailable(). This ensures the network is
 * actually usable but may delay reconnection by a few seconds on networks with slow validation.
 */
class NetworkMonitor(
    context: Context,
    private val onNetworkAvailable: () -> Unit,
    private val onNetworkLost: () -> Unit,
    private val onLinkPropertiesChanged: ((android.net.LinkProperties) -> Unit)? = null,
    private val onNetworkActiveChanged: ((android.net.Network?) -> Unit)? = null
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var isRegistered = false
    private val appContext = context.applicationContext

    /**
     * Waking from screen-off/Doze fires no ConnectivityManager callback when the network is
     * unchanged, but NAT mappings and Tailscale/DNS sockets may already be dead. Treat wake-up
     * as a network change so the engine rebinds (netmon InjectEvent) and reloads DNS.
     */
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val woke = when (intent.action) {
                Intent.ACTION_SCREEN_ON -> true
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                    (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.isDeviceIdleMode == false
                else -> false
            }
            if (!woke) return
            Timber.tag("BA16").i("device woke (%s) rebind", intent.action)
            onNetworkActiveChanged?.invoke(connectivityManager.activeNetwork)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Timber.tag("BA16").i("network available: %s", network)
            onNetworkActiveChanged?.invoke(network)
            onNetworkAvailable()
        }

        override fun onLost(network: Network) {
            Timber.tag("BA16").i("network lost: %s active=%s", network, connectivityManager.activeNetwork)
            onNetworkActiveChanged?.invoke(connectivityManager.activeNetwork)
            onNetworkLost()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val hasInternet =
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val hasValidated =
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            Timber.d("Network capabilities changed: hasInternet=$hasInternet, validated=$hasValidated")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
            super.onLinkPropertiesChanged(network, linkProperties)
            onLinkPropertiesChanged?.invoke(linkProperties)
        }
    }

    /**
     * Start monitoring network connectivity changes.
     */
    fun startMonitoring() {
        if (isRegistered) {
            Timber.w("Network monitoring already started")
            return
        }

        try {
            val networkRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()

            connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
            isRegistered = true
            registerWakeReceiver()
            Timber.d("Network monitoring started")
        } catch (e: Exception) {
            Timber.e("Failed to register network callback: $e")
        }
    }

    private fun registerWakeReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            // Protected system broadcasts; RECEIVER_EXPORTED flag not required for them.
            appContext.registerReceiver(wakeReceiver, filter)
        } catch (e: Exception) {
            Timber.w("Failed to register wake receiver: $e")
        }
    }

    /**
     * Stop monitoring network connectivity changes.
     */
    fun stopMonitoring() {
        if (!isRegistered) return

        // Luôn gỡ receiver và đặt lại cờ, kể cả khi unregisterNetworkCallback ném lỗi (tránh rò receiver).
        isRegistered = false
        runCatching { appContext.unregisterReceiver(wakeReceiver) }
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            Timber.d("Network monitoring stopped")
        } catch (e: Exception) {
            Timber.d("Failed to unregister network callback: $e")
        }
    }

    /**
     * Check if network is currently available.
     */
    fun isNetworkAvailable(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
