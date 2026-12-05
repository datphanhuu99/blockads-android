package app.pwhs.blockads.service.vpn

import org.json.JSONObject

/**
 * Detects a tunnel that still accepts packets from apps but never delivers a reply —
 * the case the connectivity probe cannot see (it bypasses the TUN) and that otherwise
 * needs the user to toggle the VPN. DNS is answered inside the engine, so a healthy
 * tunnel always writes something back while apps are sending.
 */
internal class TunDataPathMonitor(private val minInboundPackets: Long = MIN_INBOUND_PACKETS) {
    data class Sample(val rx: Long, val tx: Long)

    private var last: Sample? = null

    fun reset() { last = null }

    /** Returns true when, since the previous sample, apps sent traffic but got nothing back. */
    fun isStalled(current: Sample?): Boolean {
        if (current == null) return false
        val prev = last
        last = current
        if (prev == null || current.rx < prev.rx || current.tx < prev.tx) return false
        return current.rx - prev.rx >= minInboundPackets && current.tx == prev.tx
    }

    companion object {
        const val MIN_INBOUND_PACKETS = 20L

        fun parse(json: String?): Sample? = runCatching {
            val o = JSONObject(json ?: return null)
            Sample(o.getLong("rx"), o.getLong("tx"))
        }.getOrNull()
    }
}
