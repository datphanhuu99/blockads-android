package app.pwhs.blockads.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet6Address

/** Whether the physical (non-VPN) default network can carry public IPv6 traffic. */
internal object UnderlayIpv6 {
    fun isAvailable(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // BlockAds excludes itself from its VPN, so activeNetwork is the physical network.
        val network = cm.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
        } ?: cm.allNetworks.firstOrNull {
            val caps = cm.getNetworkCapabilities(it)
            caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        val lp = network?.let { cm.getLinkProperties(it) }
        val hasGlobalAddr = lp?.linkAddresses?.any { la ->
            val a = la.address
            a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress &&
                (a.address[0].toInt() and 0xfe) != 0xfc // not ULA fc00::/7
        } == true
        val hasDefaultRoute = lp?.routes?.any { r ->
            r.destination.address is Inet6Address && r.destination.prefixLength == 0
        } == true
        hasGlobalAddr && hasDefaultRoute
    } catch (_: Exception) {
        true // unknown: keep previous dual-stack behaviour
    }
}
