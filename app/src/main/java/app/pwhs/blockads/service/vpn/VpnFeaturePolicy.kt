package app.pwhs.blockads.service.vpn

internal object VpnFeaturePolicy {
    fun needsVpn(adBlocking: Boolean, tailscale: Boolean) = adBlocking || tailscale
}
