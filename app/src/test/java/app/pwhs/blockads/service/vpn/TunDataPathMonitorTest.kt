package app.pwhs.blockads.service.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunDataPathMonitorTest {
    private fun s(rx: Long, tx: Long) = TunDataPathMonitor.Sample(rx, tx)

    @Test fun `first sample never stalls`() {
        assertFalse(TunDataPathMonitor().isStalled(s(1000, 0)))
    }

    @Test fun `inbound traffic without replies is a stall`() {
        val m = TunDataPathMonitor()
        m.isStalled(s(100, 80))
        assertTrue(m.isStalled(s(150, 80)))
    }

    @Test fun `replies flowing is healthy`() {
        val m = TunDataPathMonitor()
        m.isStalled(s(100, 80))
        assertFalse(m.isStalled(s(150, 81)))
    }

    @Test fun `idle tunnel is not a stall`() {
        val m = TunDataPathMonitor()
        m.isStalled(s(100, 80))
        assertFalse(m.isStalled(s(105, 80)))
    }

    @Test fun `counter reset after restart is ignored`() {
        val m = TunDataPathMonitor()
        m.isStalled(s(100, 80))
        assertFalse(m.isStalled(s(10, 0)))
    }

    @Test fun `parse reads rx and tx`() {
        val sample = TunDataPathMonitor.parse("""{"rx":5,"tx":3,"dropped":0,"writeErrors":0}""")
        assertTrue(sample == s(5, 3))
        assertTrue(TunDataPathMonitor.parse("garbage") == null)
    }
}
