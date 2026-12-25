package app.pwhs.blockads.ui.browser.media

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.pwhs.blockads.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Sleep timer for browser media ("nghe dạng audio" before sleeping).
 *
 * Lives in the ":browser" process next to [BrowserMediaService]. Runs on a main-looper
 * Handler: while media plays the service holds a partial wakelock, so the timer still
 * fires with the screen off. When it fires playback is paused (the notification stays,
 * so the user can resume later).
 */
object SleepTimer {

    sealed interface Mode {
        data object Off : Mode
        data class Minutes(val minutes: Int) : Mode
        /** Stop when the current video ends (and block autoplay-next). */
        data object EndOfVideo : Mode
    }

    data class State(val mode: Mode = Mode.Off, val endsAtElapsed: Long = 0L) {
        val isActive: Boolean get() = mode != Mode.Off
        fun remainingMs(now: Long = SystemClock.elapsedRealtime()): Long =
            if (mode is Mode.Minutes) (endsAtElapsed - now).coerceAtLeast(0L) else 0L
    }

    private val presets: List<Mode> = buildList {
        add(Mode.Off)
        if (BuildConfig.DEBUG) add(Mode.Minutes(1))
        add(Mode.Minutes(15))
        add(Mode.Minutes(30))
        add(Mode.Minutes(45))
        add(Mode.Minutes(60))
        add(Mode.EndOfVideo)
    }

    private const val NEW_VIDEO_WINDOW_MS = 10_000L
    private val handler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Title playing when EndOfVideo was armed; a different playing title = next video started. */
    @Volatile private var armedTitle: String = ""
    private var appContext: Context? = null

    private val fireRunnable = Runnable { fire() }

    /** Advance to the next preset (Off → 15 → 30 → 45 → 60 → end of video → Off). */
    fun cycle(context: Context) {
        val current = _state.value.mode
        val idx = presets.indexOf(current).takeIf { it >= 0 } ?: 0
        set(context, presets[(idx + 1) % presets.size])
    }

    fun set(context: Context, mode: Mode) {
        appContext = context.applicationContext
        handler.removeCallbacks(fireRunnable)
        armedTitle = BrowserMediaCoordinator.currentTitle
        _state.value = when (mode) {
            is Mode.Minutes -> {
                val ms = mode.minutes * 60_000L
                handler.postDelayed(fireRunnable, ms)
                State(mode, SystemClock.elapsedRealtime() + ms)
            }
            else -> State(mode)
        }
        refreshNotification()
    }

    fun cancel(context: Context) = set(context, Mode.Off)

    /**
     * Called on every media state report. In EndOfVideo mode, pause as soon as a
     * different video starts playing (site autoplay we couldn't prevent), or when
     * the current one reaches its end.
     */
    fun onMediaState(title: String, playing: Boolean, posMs: Long, durMs: Long) {
        if (_state.value.mode != Mode.EndOfVideo) return
        if (title.isBlank()) return
        if (armedTitle.isBlank()) armedTitle = title
        // The reported title flips between document.title and MediaSession metadata, so a
        // different title alone is not "next video": it must also be near the start. A title
        // change mid-video is just the same video relabelled — adopt it.
        val titleChanged = title != armedTitle
        if (titleChanged && posMs >= NEW_VIDEO_WINDOW_MS) armedTitle = title
        val nextStarted = playing && titleChanged && posMs < NEW_VIDEO_WINDOW_MS
        val reachedEnd = durMs > 0 && posMs >= durMs - 1_000L
        if (nextStarted || reachedEnd) handler.post { fire() }
    }

    private fun fire() {
        if (!_state.value.isActive) return
        _state.value = State()
        handler.removeCallbacks(fireRunnable)
        BrowserMediaCoordinator.actionListener?.onPause()
        // Chỉ nhắn service khi nó còn sống: startService lúc nền sẽ dựng service không foreground
        // (rồi startForeground bị chặn trên Android 12+) và rò service.
        if (!BrowserMediaCoordinator.serviceActive) return
        appContext?.let { ctx ->
            runCatching {
                ctx.startService(
                    Intent(ctx, BrowserMediaService::class.java)
                        .setAction(BrowserMediaService.ACTION_PAUSE)
                )
            }
        }
    }

    private fun refreshNotification() {
        val ctx = appContext ?: return
        if (BrowserMediaCoordinator.currentTitle.isBlank() || !BrowserMediaCoordinator.serviceActive) return
        runCatching {
            ctx.startService(
                Intent(ctx, BrowserMediaService::class.java)
                    .setAction(BrowserMediaService.ACTION_REFRESH)
            )
        }
    }

    /** Short label, e.g. "23 phút", "Hết video", or null when off. */
    fun label(context: Context, s: State = _state.value): String? = when (val m = s.mode) {
        Mode.Off -> null
        Mode.EndOfVideo -> context.getString(app.pwhs.blockads.R.string.browser_sleep_end_of_video)
        is Mode.Minutes -> {
            val min = ((s.remainingMs() + 59_999L) / 60_000L).toInt()
            context.getString(app.pwhs.blockads.R.string.browser_sleep_minutes_left, min)
        }
    }
}
