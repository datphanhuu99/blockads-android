package app.pwhs.blockads.service.vpn

import app.pwhs.blockads.data.datastore.AppPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleRoutingPolicyTest {
    @Test fun rejectsLegacyWireGuardAndRootPaths() {
        assertFalse(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_WIREGUARD, ""))
        assertFalse(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_ROOT, ""))
        assertFalse(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_PROXY_VPN, AppPreferences.PROXY_TYPE_WIREGUARD))
    }

    @Test fun supportsFullTunnelDirectAndProxyPaths() {
        assertTrue(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_DIRECT, ""))
        assertTrue(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_PROXY_VPN, AppPreferences.PROXY_TYPE_SHADOWSOCKS))
        assertTrue(TailscaleRoutingPolicy.supports(AppPreferences.ROUTING_MODE_SHADOWSOCKS, ""))
    }
}
