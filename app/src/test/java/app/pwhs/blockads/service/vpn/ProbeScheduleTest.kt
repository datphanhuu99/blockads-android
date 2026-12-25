package app.pwhs.blockads.service.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeScheduleTest {
    @Test fun screenOnAlways60s() {
        assertEquals(60_000L, ProbeSchedule.nextDelayMs(true, 0))
        assertEquals(60_000L, ProbeSchedule.nextDelayMs(true, 9))
    }
    @Test fun screenOffBacksOff() {
        assertEquals(60_000L, ProbeSchedule.nextDelayMs(false, 0))
        assertEquals(5 * 60_000L, ProbeSchedule.nextDelayMs(false, 1))
        assertEquals(15 * 60_000L, ProbeSchedule.nextDelayMs(false, 2))
        assertEquals(15 * 60_000L, ProbeSchedule.nextDelayMs(false, 50))
    }
}
