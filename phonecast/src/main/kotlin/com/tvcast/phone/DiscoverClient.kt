package com.tvcast.phone

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.regex.Pattern

/**
 * 电视自动发现客户端：向局域网广播 UDP 探测，收集 TVCast 设备应答。
 * 应答格式（TV 端 DiscoveryServer）：{"name":"..","ip":"..","port":".."}
 */
object DiscoverClient {

    const val PORT = 49411
    private const val QUERY = "TVCAST_DISCOVER"

    class Device(val name: String, val ip: String, val port: String)

    /** 阻塞式发现（调用方放子线程），约 2.5 秒。 */
    fun discover(timeoutMs: Int): List<Device> {
        val devices = ArrayList<Device>()
        var socket: DatagramSocket? = null
        try {
            val s = DatagramSocket()
            socket = s
            s.broadcast = true
            s.soTimeout = 250
            val query = QUERY.toByteArray(Charsets.UTF_8)
            // 广播 255.255.255.255 及通用子网广播
            val broadcast = InetAddress.getByName("255.255.255.255")
            for (i in 0 until 3) {
                s.send(DatagramPacket(query, query.size, broadcast, PORT))
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    s.receive(packet)
                    val msg = String(packet.data, packet.offset, packet.length).trim()
                    val d = parse(msg, packet.address.hostAddress ?: "")
                    if (d != null && !contains(devices, d)) devices.add(d)
                } catch (ignored: SocketTimeoutException) {
                }
            }
        } catch (ignored: Exception) {
        } finally {
            socket?.close()
        }
        return devices
    }

    private fun parse(json: String?, fallbackIp: String): Device? {
        if (json == null || !json.contains("\"ip\"")) return null
        val name = str(json, "name")
        var ip = str(json, "ip")
        val port = str(json, "port")
        if (ip.isNullOrEmpty()) ip = fallbackIp
        return Device(if (name.isNullOrEmpty()) "TVCast" else name, ip, port ?: "")
    }

    private fun str(json: String, key: String): String? {
        val m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json)
        return if (m.find()) m.group(1) else null
    }

    private fun contains(list: List<Device>, d: Device): Boolean {
        for (x in list) if (x.ip == d.ip) return true
        return false
    }
}
