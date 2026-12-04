package app.pwhs.blockads.service.vpn

import app.pwhs.blockads.data.datastore.AppPreferences

internal object TailscaleRoutingPolicy {
    const val INCOMPATIBLE_MESSAGE = "Tailscale requires VPN mode without WireGuard. Select Direct mode or a compatible proxy first."

    fun supports(routingMode: String, proxyType: String): Boolean =
        routingMode != AppPreferences.ROUTING_MODE_ROOT &&
            routingMode != AppPreferences.ROUTING_MODE_WIREGUARD &&
            !(routingMode == AppPreferences.ROUTING_MODE_PROXY_VPN &&
                proxyType == AppPreferences.PROXY_TYPE_WIREGUARD)
}
