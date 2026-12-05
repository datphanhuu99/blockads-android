package app.pwhs.blockads.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.SocketChannel

/** Whether the physical (non-VPN) default network can carry public IPv6 traffic. */
internal object UnderlayIpv6 {
    /**
     * Result of the last real IPv6 connect test on the physical network; null = not tested.
     * Some networks hand out a global IPv6 address and default route but drop IPv6 traffic —
     * then every app connection over IPv6 hangs until timeout while IPv4 probes look healthy.
     */
    @Volatile var reachable: Boolean? = null

    private val CANARIES = listOf("2606:4700:4700::1111", "2001:4860:4860::8888")
    private const val CONNECT_TIMEOUT_MS = 3000

    /** Address/route present AND (if tested) IPv6 actually reaches the internet. */
    fun isAvailable(context: Context): Boolean = hasIpv6Config(context) && reachable != false

    /**
     * Tests IPv6 with a socket protected from the VPN. Blocking — call off the main thread.
     * Returns the new verdict (false when the network has no IPv6 configured at all).
     */
    fun probe(context: Context, protect: (Socket) -> Boolean): Boolean {
        if (!hasIpv6Config(context)) {
            reachable = null
            return false
        }
        val ok = CANARIES.any { ip ->
            runCatching {
                SocketChannel.open().use { ch ->
                    protect(ch.socket())
                    ch.socket().connect(InetSocketAddress(ip, 443), CONNECT_TIMEOUT_MS)
                    true
                }
            }.getOrDefault(false)
        }
        reachable = ok
        return ok
    }

    private fun hasIpv6Config(context: Context): Boolean = try {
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
