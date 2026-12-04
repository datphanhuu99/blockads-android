package app.pwhs.blockads.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.NetworkInterface
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import tunnel.Engine

internal object TailscaleInterfaces {
    fun refresh(context: Context, engine: Engine, required: Boolean = false) {
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val vpnInterfaces = cm.allNetworks.mapNotNull { network ->
                if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    cm.getLinkProperties(network)?.interfaceName
                } else null
            }.toSet()
            val rows = JSONArray()
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { iface ->
                // Never advertise our full-tunnel VPN as a Tailscale underlay.
                if (iface.name in vpnInterfaces || iface.name.startsWith("tun") ||
                    iface.inetAddresses.toList().any { it.hostAddress == "198.18.0.2" }) return@forEach
                var flags = 0
                if (iface.isUp) flags = flags or 1
                if (!iface.isPointToPoint && !iface.isLoopback) flags = flags or 2
                if (iface.isLoopback) flags = flags or 4
                if (iface.isPointToPoint) flags = flags or 8
                if (iface.supportsMulticast()) flags = flags or 16
                val addresses = JSONArray()
                iface.interfaceAddresses.forEach { address ->
                    address.address.hostAddress?.let { addresses.put("$it/${address.networkPrefixLength}") }
                }
                rows.put(JSONObject().put("name", iface.name).put("index", iface.index)
                    .put("mtu", iface.mtu).put("flags", flags).put("addresses", addresses))
            }
            fun usable(network: android.net.Network?): Boolean {
                val caps = network?.let { cm.getNetworkCapabilities(it) } ?: return false
                return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            // Prefer the system default network: during a Wi-Fi<->cellular switch allNetworks
            // can still list the dying network first, pinning Tailscale to a dead underlay.
            val underlay = cm.activeNetwork?.takeIf { usable(it) }
                ?: cm.allNetworks.firstOrNull { usable(it) }
            engine.updateTailscaleInterfaces(rows.toString(), underlay?.let {
                cm.getLinkProperties(it)?.interfaceName
            }.orEmpty())
        } catch (e: Exception) {
            if (required) throw IllegalStateException("Unable to prepare Tailscale network interfaces", e)
            Timber.w("Unable to refresh Tailscale interfaces: %s", e.javaClass.simpleName)
        }
    }
}
