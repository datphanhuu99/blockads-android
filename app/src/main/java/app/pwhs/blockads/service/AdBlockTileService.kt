package app.pwhs.blockads.service

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.app.PendingIntent
import app.pwhs.blockads.MainActivity
import app.pwhs.blockads.R
import app.pwhs.blockads.utils.VpnUtils

import org.koin.android.ext.android.inject
import app.pwhs.blockads.data.datastore.AppPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class AdBlockTileService : TileService() {

    private val appPrefs: AppPreferences by inject()

    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main).launch {
            combine(appPrefs.adBlockingEnabled, AdBlockVpnService.state, RootProxyService.state) { _, _, _ -> Unit }
                .collect { updateTileState() }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()

        // Don't allow toggling while VPN is still tearing down
        if (AdBlockVpnService.isStopping) return

        val isRootProxyRunning = RootProxyService.isRunning
        val isVpnRunning = AdBlockVpnService.isRunning && runBlocking { appPrefs.adBlockingEnabled.first() }

        if (isRootProxyRunning) {
            RootProxyService.stop(this)
        } else if (isVpnRunning) {
            AdBlockVpnService.stop(this)
        } else {
            val routingMode = runBlocking { appPrefs.getRoutingModeSnapshot() }
            if (routingMode == AppPreferences.ROUTING_MODE_ROOT) {
                RootProxyService.start(this)
            } else {
                AdBlockVpnService.start(this)
            }
        }

        // Update tile after a short delay to reflect new state
        qsTile?.let { tile ->
            val isRunning = (AdBlockVpnService.isRunning && runBlocking { appPrefs.adBlockingEnabled.first() }) || RootProxyService.isRunning
            tile.state = if (isRunning) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.updateTile()
        }
    }

    private fun updateTileState() {
        qsTile?.let { tile ->
            val isRunning = (AdBlockVpnService.isRunning && runBlocking { appPrefs.adBlockingEnabled.first() }) || RootProxyService.isRunning
            if (isRunning) {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.feature_ad_blocking)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val isRoot = RootProxyService.isRunning
                    tile.subtitle = getString(R.string.feature_on)
                }
            } else {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.feature_ad_blocking)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.feature_off)
                }
            }
            tile.updateTile()
        }
    }
}
