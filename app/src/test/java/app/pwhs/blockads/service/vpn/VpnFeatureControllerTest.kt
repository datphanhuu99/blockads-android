package app.pwhs.blockads.service.vpn

import android.content.Context
import app.pwhs.blockads.data.datastore.AppPreferences
import app.pwhs.blockads.data.datastore.prefs.TailscalePreferences
import app.pwhs.blockads.service.AdBlockVpnService
import app.pwhs.blockads.service.GoTunnelAdapter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Test

class VpnFeatureControllerTest {
    private val context = mockk<Context>(relaxed = true)
    private val prefs = mockk<AppPreferences>(relaxed = true)
    private val tailscale = mockk<TailscalePreferences>(relaxed = true)
    private val adapter = mockk<GoTunnelAdapter>(relaxed = true)
    private val session = mockk<VpnSessionController>(relaxed = true)
    private val controller = VpnFeatureController(context, prefs, adapter, session, {})

    private fun configure(adBlocking: Boolean, tailnet: Boolean, active: Boolean = tailnet) {
        every { prefs.adBlockingEnabled } returns flowOf(adBlocking)
        every { prefs.tailscale } returns tailscale
        coEvery { tailscale.isEnabledSnapshot() } returns tailnet
        every { session.isRunning } returns true
        every { adapter.isTailscaleActive() } returns active
    }

    @Test fun disablingFilteringKeepsConnectedTailnetWithoutRestart() = runBlocking {
        configure(false, true)
        controller.handle(AdBlockVpnService.ACTION_SYNC_FEATURES, false)
        verify { adapter.setFilteringEnabled(false) }
        verify(exactly = 0) { adapter.stopTailscale() }
        verify(exactly = 0) { session.stop(any(), any()) }
        verify(exactly = 0) { session.restart() }
    }

    @Test fun disablingTailnetKeepsFilteringVpnWithoutRestart() = runBlocking {
        configure(true, false)
        controller.handle(AdBlockVpnService.ACTION_SYNC_FEATURES, false)
        verify { adapter.stopTailscale() }
        verify(exactly = 0) { session.stop(any(), any()) }
        verify(exactly = 0) { session.restart() }
    }

    @Test fun disablingBothStopsTheVpn() = runBlocking {
        configure(false, false)
        controller.handle(AdBlockVpnService.ACTION_SYNC_FEATURES, false)
        verify { session.stop(true, null) }
    }

    @Test fun enablingTailnetRebuildsCaptureOnce() = runBlocking {
        configure(true, true, active = false)
        controller.handle(AdBlockVpnService.ACTION_SYNC_FEATURES, false)
        verify(exactly = 1) { session.restart() }
        verify(exactly = 0) { session.stop(any(), any()) }
    }

    @Test fun reenablingTailnetWithRetainedRoutesStartsManagerLive() = runBlocking {
        configure(true, true, active = false)
        every { adapter.isEngineRunning() } returns true
        var starts = 0
        val live = VpnFeatureController(context, prefs, adapter, session, {}, { true }, { starts++ })
        live.handle(AdBlockVpnService.ACTION_SYNC_FEATURES, false)
        org.junit.Assert.assertEquals(1, starts)
        verify(exactly = 0) { session.restart() }
        verify(exactly = 0) { session.stop(any(), any()) }
    }

    @Test fun bootPreservesTailnetOnlyPreference() = runBlocking {
        configure(false, true)
        controller.handle(AdBlockVpnService.ACTION_START, true)
        coVerify(exactly = 0) { prefs.setAdBlockingEnabled(any()) }
        verify { adapter.setFilteringEnabled(false) }
        verify(exactly = 0) { session.restart() }
    }
}
