package app.pwhs.blockads.service

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import app.pwhs.blockads.MainActivity
import app.pwhs.blockads.R
import app.pwhs.blockads.data.datastore.AppPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

class TailscaleTileService : TileService() {
    private val prefs: AppPreferences by inject()

    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main).launch {
            prefs.tailscale.enabled.collect { updateTile() }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (AdBlockVpnService.isStopping) return
        val compatible = runBlocking {
            app.pwhs.blockads.service.vpn.TailscaleRoutingPolicy.supports(
                prefs.getRoutingModeSnapshot(), prefs.getActiveProxyTypeSnapshot()
            )
        }
        if (VpnService.prepare(this) != null || !compatible) {
            val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, AdBlockVpnService::class.java).apply {
            action = AdBlockVpnService.ACTION_TOGGLE_TAILSCALE
        })
    }

    private fun updateTile() {
        val enabled = runBlocking { prefs.tailscale.isEnabledSnapshot() }
        qsTile?.apply {
            label = getString(R.string.feature_tailscale)
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }
}
