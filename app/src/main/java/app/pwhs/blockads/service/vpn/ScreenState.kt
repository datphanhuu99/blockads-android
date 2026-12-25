package app.pwhs.blockads.service.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Nguồn trạng thái màn hình cho supervisor (tách để test bằng fake). */
interface ScreenState {
    val isOn: StateFlow<Boolean>
    /** Phát mỗi lần SCREEN_ON. */
    val wakeEvents: SharedFlow<Unit>
    fun start()
    fun stop()
}

class AndroidScreenState(context: Context) : ScreenState {
    private val appContext = context.applicationContext ?: context
    override val isOn = MutableStateFlow(true)
    override val wakeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var receiver: BroadcastReceiver? = null

    override fun start() {
        if (receiver != null) return
        isOn.value = (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive != false
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> { isOn.value = true; wakeEvents.tryEmit(Unit) }
                    Intent.ACTION_SCREEN_OFF -> isOn.value = false
                }
            }
        }
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
        appContext.registerReceiver(r, f)
        receiver = r
    }

    override fun stop() {
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
    }
}
