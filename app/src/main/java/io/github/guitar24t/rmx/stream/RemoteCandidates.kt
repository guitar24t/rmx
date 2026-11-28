package io.github.guitar24t.rmx.stream

import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Turns the console's ICE list into libwebrtc candidates, with Better xCloud's and Greenlight's
 * fixes for Remote Play: renumber and prioritize, add the console's own addresses from
 * /configuration (with the nano port 9002), and unwrap Teredo addresses into IPv4.
 */
object RemoteCandidates {
    private val PATTERN = Regex("""a=candidate:(\d+) (\d+) UDP (\d+) (\S+) (\d+) (.*)""")

    data class Parsed(val ip: String, val port: Int, val rest: String)

    fun consoleAddresses(configuration: JSONObject?): Map<String, Set<Int>> {
        val details = configuration?.optJSONObject("serverDetails") ?: return emptyMap()
        val out = LinkedHashMap<String, MutableSet<Int>>()
        for ((addrKey, portKey) in listOf("ipAddress" to "port", "ipV4Address" to "ipV4Port", "ipV6Address" to "ipV6Port")) {
            val ip = details.optString(addrKey).takeIf { it.isNotEmpty() && it != "null" } ?: continue
            val ports = out.getOrPut(ip) { linkedSetOf() }
            details.optInt(portKey, 0).takeIf { it > 0 }?.let(ports::add)
            ports.add(9002)
        }
        return out
    }

    fun build(raw: JSONArray, consoleAddrs: Map<String, Set<Int>>, preferIpv6: Boolean): List<IceCandidate> {
        val parsed = mutableListOf<Parsed>()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            val c = item.optString("candidate")
            if (c == "a=end-of-candidates") continue
            val m = PATTERN.find(c) ?: continue
            parsed += Parsed(m.groupValues[4], m.groupValues[5].toInt(), m.groupValues[6])
        }
        val ordered = if (preferIpv6) parsed.sortedBy { if (':' in it.ip) 0 else 1 } else parsed

        val lines = mutableListOf<String>()
        ordered.forEachIndexed { i, p ->
            val priority = if (i == 0) 2130706431L else 1L
            lines += "candidate:${i + 1} 1 UDP $priority ${p.ip} ${p.port} ${p.rest}"
        }
        // Teredo (2001:0::/32) hides the console's public IPv4 and port; offer them directly.
        for (p in ordered) {
            val (ip4, port) = teredo(p.ip) ?: continue
            lines += "candidate:${lines.size + 1} 1 UDP 1 $ip4 9002 typ host"
            lines += "candidate:${lines.size + 1} 1 UDP 1 $ip4 $port typ host"
        }
        for ((ip, ports) in consoleAddrs) {
            for (port in ports) lines += "candidate:${lines.size + 1} 1 UDP 1 $ip $port typ host"
        }
        return lines.distinct().map { IceCandidate("0", 0, it) }
    }

    /** Teredo: bytes 12..15 are the client IPv4 XOR 0xFF, bytes 10..11 the port XOR 0xFFFF. */
    fun teredo(ip: String): Pair<String, Int>? {
        if (!ip.startsWith("2001:")) return null
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() as? Inet6Address ?: return null
        val b = addr.address
        if (b[0] != 0x20.toByte() || b[1] != 0x01.toByte() || b[2] != 0.toByte() || b[3] != 0.toByte()) return null
        val ip4 = (12..15).joinToString(".") { ((b[it].toInt() xor 0xFF) and 0xFF).toString() }
        val port = (((b[10].toInt() and 0xFF) shl 8) or (b[11].toInt() and 0xFF)) xor 0xFFFF
        return ip4 to port
    }
}
