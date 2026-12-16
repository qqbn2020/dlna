package com.tvcast.dlna

import com.tvcast.player.PlayerManager
import com.tvcast.util.TvLog
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/**
 * GENA 事件订阅管理：记录订阅者并向其回调地址发送 NOTIFY 状态事件。
 * 支持 AVTransport（播放状态，含暂停/恢复）与 RenderingControl（音量）两个服务的事件。
 *
 * 注意：NOTIFY 不是 HttpURLConnection 允许的方法（会抛 ProtocolException），
 * 因此这里用原生 Socket 手写 HTTP 请求，保证事件能真正送达手机端。
 */
object EventSubscribers {

    fun get(): EventSubscribers = this

    private const val TAG = "EventSubscribers"
    private const val DEFAULT_TIMEOUT_MS = 1800_000L // 30min
    private const val MAX_FAILURES = 3
    private const val CONNECT_TIMEOUT_MS = 3000

    private class Subscriber {
        var sid: String = ""
        var callbackUrl: String? = null
        var expiresAt: Long = 0
        var seq = 0
        var failures = 0
    }

    private val byService: MutableMap<String, MutableList<Subscriber>> = HashMap()
    private var locationBase = ""
    /** 事件回传线程池：NOTIFY 是网络 I/O（3s 超时），绝不能阻塞播放器/SOAP 线程。 */
    private val notifyPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "GenaNotify").apply { isDaemon = true }
    }

    fun setLocationBase(base: String) {
        locationBase = base
    }

    /** 当前订阅数（供待机页展示连接状态）。 */
    @Synchronized
    fun subscriberCount(service: String): Int = byService[service]?.size ?: 0

    @Synchronized
    fun totalSubscriberCount(): Int = byService.values.sumOf { it.size }

    /** 处理 SUBSCRIBE/UNSUBSCRIBE，返回 HTTP 响应头（SID/TIMEOUT）。 */
    @Synchronized
    fun handleSubscription(service: String, method: String, headers: Map<String, String>): String {
        purgeExpired() // 每次订阅请求顺带清理过期订阅，防止泄漏
        val sid = header(headers, "SID")
        if ("UNSUBSCRIBE" == method) {
            if (sid == null) return "PRECONDITION_FAILED"
            byService[service]?.removeAll { it.sid == sid }
            return "OK"
        }
        // SUBSCRIBE
        if (sid != null) {
            val list = byService[service]
            if (list != null) {
                for (s in list) {
                    if (s.sid == sid) {
                        s.expiresAt = System.currentTimeMillis() + timeoutMs(headers)
                        s.failures = 0
                        return "RENEWED:$sid"
                    }
                }
            }
            return "PRECONDITION_FAILED" // 未知 SID
        }
        val callback = header(headers, "CALLBACK")
        if (callback.isNullOrEmpty()) return "PRECONDITION_FAILED"
        // CALLBACK: <http://192.168.1.3:2869/Callback> —— 取第一个 <> 内 URL
        val a = callback.indexOf('<')
        val b = callback.indexOf('>', a)
        if (a < 0 || b < 0 || b <= a + 1) return "BAD_REQUEST"
        val url = callback.substring(a + 1, b).trim()

        val s = Subscriber()
        s.sid = "uuid:" + UUID.randomUUID()
        s.callbackUrl = url
        s.expiresAt = System.currentTimeMillis() + timeoutMs(headers)
        val list = byService.getOrPut(service) { ArrayList() }
        list.add(s)

        // 发送初始事件（SEQ: 0）
        sendInitial(service, s)
        return "SUBSCRIBED:" + s.sid
    }

    private fun timeoutMs(headers: Map<String, String>): Long {
        val t = header(headers, "TIMEOUT")
        if (t != null && t.uppercase().contains("SECOND-")) {
            try {
                val v = t.substring(t.uppercase().indexOf("SECOND-") + 7).trim().toLong()
                if (v > 0) return minOf(v * 1000, 3600_000L * 4)
            } catch (ignored: NumberFormatException) {
            }
        }
        return DEFAULT_TIMEOUT_MS
    }

    private fun sendInitial(service: String, s: Subscriber) {
        val pm = PlayerManager.get()
        val lastChange = when (service) {
            "AVTransport" -> UpnpXml.avtLastChange(
                pm.transportState, pm.currentUri, pm.currentTitle,
                UpnpXml.formatTime(pm.duration), UpnpXml.formatTime(pm.position)
            )
            "RenderingControl" -> UpnpXml.rcsLastChange(kotlin.math.round(pm.volume * 100).toInt(), pm.isMuted)
            else -> return
        }
        notifyAsync(s, lastChange)
    }

    /** 播放状态变化时通知所有 AVTransport 订阅者（暂停/恢复即靠它回传给手机端）。 */
    @Synchronized
    fun notifyTransportState(state: String?, uri: String?, title: String?, duration: String?, relTime: String?) {
        val list = byService["AVTransport"] ?: return
        if (list.isEmpty()) return
        val lastChange = UpnpXml.avtLastChange(state, uri, title, duration, relTime)
        for (s in ArrayList(list)) notifyAsync(s, lastChange)
    }

    /** 音量变化时通知所有 RenderingControl 订阅者。 */
    @Synchronized
    fun notifyVolume(volume: Int, mute: Boolean) {
        val list = byService["RenderingControl"] ?: return
        if (list.isEmpty()) return
        val lastChange = UpnpXml.rcsLastChange(volume, mute)
        for (s in ArrayList(list)) notifyAsync(s, lastChange)
    }

    private fun notifyAsync(s: Subscriber, lastChangeXml: String) {
        // 异步发送：避免网络超时阻塞播放器状态回调线程
        notifyPool.execute { notifyBlocking(s, lastChangeXml) }
    }

    /** 用原生 Socket 发送 NOTIFY（HttpURLConnection 的方法白名单不含 NOTIFY）。 */
    private fun notifyBlocking(s: Subscriber, lastChangeXml: String) {
        val cb = s.callbackUrl
        if (cb == null || s.expiresAt < System.currentTimeMillis()) {
            dropSubscriber(s)
            return
        }
        try {
            val url = URL(cb)
            val host = url.host
            val port = if (url.port > 0) url.port else 80
            val path = url.file.ifEmpty { "/" }
            val body = UpnpXml.propertySetXml(lastChangeXml).toByteArray(Charsets.UTF_8)
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = CONNECT_TIMEOUT_MS
                sock.tcpNoDelay = true
                val out = sock.getOutputStream()
                val head = buildString {
                    append("NOTIFY ").append(path).append(" HTTP/1.1\r\n")
                    append("HOST: ").append(host).append(':').append(port).append("\r\n")
                    append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n")
                    append("CONTENT-LENGTH: ").append(body.size).append("\r\n")
                    append("NT: upnp:event\r\n")
                    append("NTS: upnp:propchange\r\n")
                    append("SID: ").append(s.sid).append("\r\n")
                    append("SEQ: ").append(s.seq).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(head.toByteArray(Charsets.US_ASCII))
                out.write(body)
                out.flush()
                // 读一个字节确保对端已响应，不关心状态码
                try {
                    sock.getInputStream().read()
                } catch (ignored: Exception) {
                }
            }
            synchronized(this) {
                s.seq++
                s.failures = 0
            }
            TvLog.d(TAG, "NOTIFY 已发送: ${s.sid} SEQ=${s.seq}")
        } catch (e: Exception) {
            // GENA 规定 SEQ 按事件递增（含失败事件）；连续失败则剔除订阅，避免拖死通知线程池
            synchronized(this) {
                s.seq++
                s.failures++
                if (s.failures >= MAX_FAILURES) {
                    var removed = false
                    for (list in byService.values) removed = removed || list.remove(s)
                    if (removed) TvLog.w(TAG, "剔除失效订阅: ${s.sid} (连续失败 ${s.failures} 次)")
                }
            }
        }
    }

    private fun dropSubscriber(s: Subscriber) {
        synchronized(this) {
            for (list in byService.values) list.remove(s)
        }
    }

    /** 清理过期订阅。 */
    @Synchronized
    fun purgeExpired() {
        val now = System.currentTimeMillis()
        for (list in byService.values) list.removeAll { it.expiresAt < now }
    }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers[name] ?: headers[name.lowercase()]
}
