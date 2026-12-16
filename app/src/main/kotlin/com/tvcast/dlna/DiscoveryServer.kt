package com.tvcast.dlna

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import com.tvcast.util.TvLog

/**
 * UDP 自动发现应答服务（端口 49411）。
 * 手机端配套 App 广播 "TVCAST_DISCOVER"，本服务回 JSON：
 * {"name":"设备名","ip":"192.168.1.5","port":"49152"}
 * 让手机端免手输电视 IP。
 */
class DiscoveryServer(name: String?, ip: String?, httpPort: String?) : Thread("DiscoveryServer") {

    @Volatile
    private var running = true
    private var socket: DatagramSocket? = null
    private val name = name ?: "TVCast"
    private val ip = ip ?: ""
    private val httpPort = httpPort ?: ""

    init {
        isDaemon = true
    }

    override fun run() {
        val s = try {
            DatagramSocket(null).also {
                it.reuseAddress = true
                it.bind(InetSocketAddress(PORT))
                it.soTimeout = 5000
            }
        } catch (e: IOException) {
            TvLog.e(TAG, "发现服务端口监听失败: ${e.message}")
            return
        }
        socket = s

        val buf = ByteArray(512)
        while (running) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                s.receive(packet)
                val msg = String(packet.data, packet.offset, packet.length).trim()
                if (msg.startsWith(QUERY)) {
                    val reply = "{\"name\":\"" + UpnpXml.escape(name) +
                            "\",\"ip\":\"" + ip +
                            "\",\"port\":\"" + httpPort + "\"}"
                    val data = reply.toByteArray(Charsets.UTF_8)
                    val resp = DatagramPacket(data, data.size, packet.address, packet.port)
                    s.send(resp)
                    TvLog.d(TAG, "应答发现请求: ${packet.address.hostAddress}")
                }
            } catch (e: SocketTimeoutException) {
                // 超时继续
            } catch (e: IOException) {
                if (running) TvLog.w(TAG, "发现服务异常", e)
            }
        }
    }

    fun shutdown() {
        running = false
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TAG = "DiscoveryServer"
        const val PORT = 49411
        const val QUERY = "TVCAST_DISCOVER"
    }
}
