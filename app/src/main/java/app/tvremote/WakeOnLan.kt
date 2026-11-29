package app.tvremote

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

object WakeOnLan {

    private val MAC_RE = Regex("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$")

    fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac.trim())

    private fun macBytes(mac: String): ByteArray? {
        val clean = mac.trim()
        if (!MAC_RE.matches(clean)) return null
        val parts = clean.split(':', '-')
        val out = ByteArray(6)
        for (i in 0 until 6) out[i] = parts[i].toInt(16).toByte()
        return out
    }

    /** Blocking: call from a background thread only. */
    fun send(mac: String, ip: String?) {
        val m = macBytes(mac) ?: return
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(m, 0, packet, 6 + i * 6, 6)

        val targets = ArrayList<String>()
        targets.add("255.255.255.255")
        if (ip != null) {
            val p = ip.split('.')
            if (p.size == 4) targets.add("${p[0]}.${p[1]}.${p[2]}.255")
        }

        val socket = DatagramSocket()
        try {
            socket.broadcast = true
            for (t in targets) {
                try {
                    socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(t), 9))
                } catch (e: Exception) {
                    // try the next target
                }
            }
        } finally {
            socket.close()
        }
    }
}
