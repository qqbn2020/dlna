package com.tvcast.dlna

import com.tvcast.util.TvLog
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * SSDP 组播服务：
 * 1. 监听 239.255.255.250:1900 的 M-SEARCH 并应答（让手机 App 能"搜到"这台电视）；
 * 2. 周期性发送 ssdp:alive NOTIFY（兜底发现）；
 * 3. 关闭时发送 ssdp:byebye。
 */
class SsdpServer(private val locationBase: String, private val udn: String) : Thread("SsdpServer") {

    @Volatile
    private var running = true
    private var socket: MulticastSocket? = null
    private var sendSocket: DatagramSocket? = null
    private var aliveTimer: ScheduledExecutorService? = null

    init {
        isDaemon = true
    }

    override fun run() {
        val s = try {
            MulticastSocket(InetSocketAddress(SSDP_PORT)).also {
                it.reuseAddress = true
                it.timeToLive = 4
                val group = InetAddress.getByName(SSDP_ADDR)
                it.joinGroup(group)
            }
        } catch (e: IOException) {
            TvLog.e(TAG, "SSDP 启动失败（1900 端口占用或无网络权限）", e)
            return
        }
        socket = s
        // 应答/广播复用同一个发送 socket，避免每次 M-SEARCH 都新建并关闭 DatagramSocket
        sendSocket = try {
            DatagramSocket(null).also { it.reuseAddress = true; it.bind(null) }
        } catch (e: IOException) {
            TvLog.w(TAG, "SSDP 发送 socket 创建失败", e)
            null
        }

        startAliveTimer()

        val buf = ByteArray(2048)
        while (running) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                s.receive(packet)
                val msg = String(packet.data, packet.offset, packet.length)
                if (msg.startsWith("M-SEARCH")) {
                    handleSearch(msg, packet.address, packet.port)
                }
            } catch (e: IOException) {
                if (running) TvLog.w(TAG, "SSDP 接收异常", e)
            }
        }
    }

    private fun handleSearch(msg: String, addr: InetAddress, port: Int) {
        val st = extractHeader(msg, "ST")?.trim() ?: return

        val targets = arrayOf<Array<String?>>(
            arrayOf("ssdp:all", null),
            arrayOf("upnp:rootdevice", "upnp:rootdevice"),
            arrayOf("uuid:" + udn.replace("uuid:", ""), udn),
            arrayOf("urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"),
            arrayOf("urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1"),
            arrayOf("urn:schemas-upnp-org:service:RenderingControl:1", "urn:schemas-upnp-org:service:RenderingControl:1"),
            arrayOf("urn:schemas-upnp-org:service:ConnectionManager:1", "urn:schemas-upnp-org:service:ConnectionManager:1")
        )

        for (t in targets) {
            if (!t[0].equals(st, ignoreCase = true)) continue
            if ("ssdp:all".equals(st, ignoreCase = true)) {
                // 应答所有 ST
                respond(addr, port, "upnp:rootdevice")
                respond(addr, port, udn)
                respond(addr, port, "urn:schemas-upnp-org:device:MediaRenderer:1")
                respond(addr, port, "urn:schemas-upnp-org:service:AVTransport:1")
                respond(addr, port, "urn:schemas-upnp-org:service:RenderingControl:1")
                respond(addr, port, "urn:schemas-upnp-org:service:ConnectionManager:1")
            } else {
                respond(addr, port, st)
            }
            // M-SEARCH 通常只对一个 ST 应答
            if (!"ssdp:all".equals(st, ignoreCase = true)) break
        }
    }

    private fun respond(addr: InetAddress, port: Int, st: String) {
        val resp = "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=" + MAX_AGE + "\r\n" +
                "EXT:\r\n" +
                "LOCATION: " + locationBase + "/description.xml\r\n" +
                "SERVER: Android UPnP/1.0 TVCast/1.0\r\n" +
                "ST: " + st + "\r\n" +
                "USN: " + udn + (if (st == udn) "" else "::$st") + "\r\n" +
                "\r\n"
        send(resp.toByteArray(), addr, port)
    }

    private fun sendAlive() {
        val base = "NOTIFY * HTTP/1.1\r\n" +
                "HOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n" +
                "CACHE-CONTROL: max-age=" + MAX_AGE + "\r\n" +
                "LOCATION: " + locationBase + "/description.xml\r\n" +
                "NTS: ssdp:alive\r\n" +
                "SERVER: Android UPnP/1.0 TVCast/1.0\r\n"
        val pairs = arrayOf(
            arrayOf("upnp:rootdevice", "upnp:rootdevice"),
            arrayOf(udn, udn),
            arrayOf("urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"),
            arrayOf("urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1"),
            arrayOf("urn:schemas-upnp-org:service:RenderingControl:1", "urn:schemas-upnp-org:service:RenderingControl:1"),
            arrayOf("urn:schemas-upnp-org:service:ConnectionManager:1", "urn:schemas-upnp-org:service:ConnectionManager:1")
        )
        for (p in pairs) {
            val usn = if (p[1] == udn) udn else "$udn::${p[1]}"
            val msg = base + "NT: " + p[0] + "\r\nUSN: " + usn + "\r\n\r\n"
            try {
                send(msg.toByteArray(), InetAddress.getByName(SSDP_ADDR), SSDP_PORT)
            } catch (ignored: IOException) {
            }
        }
    }

    private fun sendByebye() {
        val pairs = arrayOf(
            arrayOf("upnp:rootdevice", "upnp:rootdevice"),
            arrayOf(udn, udn),
            arrayOf("urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"),
            arrayOf("urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1")
        )
        for (p in pairs) {
            val usn = if (p[1] == udn) udn else "$udn::${p[1]}"
            val msg = "NOTIFY * HTTP/1.1\r\n" +
                    "HOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n" +
                    "NT: " + p[0] + "\r\n" +
                    "NTS: ssdp:byebye\r\n" +
                    "USN: " + usn + "\r\n\r\n"
            try {
                send(msg.toByteArray(), InetAddress.getByName(SSDP_ADDR), SSDP_PORT)
            } catch (ignored: IOException) {
            }
        }
    }

    private fun send(data: ByteArray, addr: InetAddress, port: Int) {
        val s = sendSocket ?: return
        try {
            synchronized(s) { s.send(DatagramPacket(data, data.size, addr, port)) }
        } catch (e: IOException) {
            TvLog.w(TAG, "SSDP 发送失败", e)
        }
    }

    private fun startAliveTimer() {
        val timer = Executors.newSingleThreadScheduledExecutor()
        aliveTimer = timer
        // 启动时连发 3 次，之后每 600s 一次（MAX_AGE=1800 有三倍冗余）
        for (i in 0 until 3) {
            timer.execute { sendAlive() }
        }
        timer.scheduleWithFixedDelay({ sendAlive() }, 300, 600, TimeUnit.SECONDS)
    }

    /** 停止服务并发送 byebye。 */
    fun shutdown() {
        running = false
        try {
            aliveTimer?.shutdownNow()
            sendByebye()
            socket?.close()
            sendSocket?.close()
            sendSocket = null
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TAG = "SsdpServer"
        const val SSDP_ADDR = "239.255.255.250"
        const val SSDP_PORT = 1900
        private const val MAX_AGE = 1800

        private fun extractHeader(msg: String, name: String): String? {
            for (line in msg.split("\r\n|\n".toRegex())) {
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                    return line.substring(idx + 1)
                }
            }
            return null
        }
    }
}
