package app.pwhs.blockads.service.vpn

/** Chọn chu kỳ probe kết nối theo trạng thái màn hình; màn tắt giãn dần để radio ngủ. */
object ProbeSchedule {
    const val SCREEN_ON_MS = 60_000L
    private val SCREEN_OFF_STEPS_MS = longArrayOf(60_000L, 5 * 60_000L, 15 * 60_000L)

    /** [healthyStreak] = số lần probe HEALTHY liên tiếp; lỗi thì về 0 để dò dày lại. */
    fun nextDelayMs(screenOn: Boolean, healthyStreak: Int): Long {
        if (screenOn || healthyStreak <= 0) return SCREEN_ON_MS
        return SCREEN_OFF_STEPS_MS[healthyStreak.coerceAtMost(SCREEN_OFF_STEPS_MS.size - 1)]
    }
}
