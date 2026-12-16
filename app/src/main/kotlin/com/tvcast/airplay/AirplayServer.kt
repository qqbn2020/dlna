package com.tvcast.airplay

import android.content.Context
import com.tvcast.player.PlayerManager
import com.tvcast.util.Bplist
import com.tvcast.util.NetworkUtil
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.regex.Pattern
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import com.tvcast.util.TvLog

/**
 * AirPlay 基础接收（实验性）：
 *  - mDNS 广播 _airplay._tcp.local.，让 iPhone 的"隔空播放"菜单能看到本机
 *  - 处理 POST /play（视频 URL 推送，解析二进制/文本 plist）、/stop、/rate（暂停/恢复）、/scrub（进度）
 *  - 屏幕镜像（实验性）：pair-setup/pair-verify 配对 + /stream 二进制流解码，见 AirplayMirror/AirplayPairing
 */
class AirplayServer(context: Context) {

    private val context = context.applicationContext
    private var serverSocket: ServerSocket? = null
    private val pool: ExecutorService = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "AirplayHttp").apply { isDaemon = true }
    }

    @Volatile
    private var running = false
    private var jmdns: JmDNS? = null
    private var serviceName = "TVCast"
    private val pairing = AirplayPairing()
    private val mirror = AirplayMirror(this.context)

    @Throws(IOException::class)
    fun start() {
        if (running) return
        val ip = NetworkUtil.getLocalIp() ?: throw IOException("无局域网 IP")

        serverSocket = ServerSocket(PORT, 16)
        running = true

        serviceName = "TVCast-" + android.os.Build.MODEL
        try {
            val dns = JmDNS.create(ip, "tvcast")
            jmdns = dns
            val txt = HashMap<String, String>()
            txt["deviceid"] = macAddress()
            // 含镜像位（bit14=0x4000 等）：完整特性掩码，实验性镜像依赖对端兼容
            txt["features"] = "0x5A7FFFF7"
            txt["model"] = "AppleTV3,2"
            txt["srcvers"] = "220.68"
            txt["pi"] = UUID.randomUUID().toString()
            txt["protocols"] = "1"
            txt["flags"] = "0x4"
            val info = ServiceInfo.create("_airplay._tcp.local.", serviceName, PORT, 0, 0, txt)
            dns.registerService(info)
            TvLog.i(TAG, "AirPlay 服务已广播: $serviceName")
        } catch (e: Exception) {
            TvLog.w(TAG, "mDNS 广播失败（AirPlay 可能搜不到，但 DLNA/网页推屏不受影响）", e)
        }

        pool.execute { acceptLoop() }
        TvLog.i(TAG, "AirPlay HTTP 已启动, 端口 $PORT")
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val s = serverSocket!!.accept()
                pool.execute { handle(s) }
            } catch (e: IOException) {
                if (running) TvLog.w(TAG, "AirPlay accept 异常", e)
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val inStream = socket.getInputStream()
            val out = socket.getOutputStream()

            val requestLine = readLine(inStream)
            if (requestLine.isNullOrEmpty()) return
            val parts = requestLine.split(" ".toRegex())
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val path = parts[1]

            val headers = HashMap<String, String>()
            var contentLength = 0
            var chunked = false
            while (true) {
                val line = readLine(inStream) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase(Locale.US)
                    val v = line.substring(idx + 1).trim()
                    headers[k] = v
                    if ("content-length" == k) {
                        contentLength = v.toIntOrNull() ?: 0
                    }
                    if ("transfer-encoding" == k && v.lowercase(Locale.US).contains("chunked")) {
                        chunked = true
                    }
                }
            }

            // 镜像流：长连接 chunked 流，先解析路径再特殊处理（不读 body）
            var probePath = path
            val pq = probePath.indexOf('?')
            if (pq >= 0) probePath = probePath.substring(0, pq)
            if ("/stream" == probePath) {
                mirror.startSession(inStream, out)
                return
            }

            // chunked 上传（部分 iOS 客户端的 /play plist）需要解码后再交给路由
            val body = if (chunked) readChunkedBody(inStream) else {
                val buf = ByteArray(maxOf(0, minOf(contentLength, 2 * 1024 * 1024)))
                var total = 0
                while (total < buf.size) {
                    val r = inStream.read(buf, total, buf.size - total)
                    if (r < 0) break
                    total += r
                }
                if (total == buf.size) buf else buf.copyOf(total)
            }

            route(method, path, body, out)
        } catch (e: SocketTimeoutException) {
            // keep-alive 空闲超时
        } catch (e: Exception) {
            TvLog.w(TAG, "AirPlay 处理异常", e)
        } finally {
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
        }
    }

    @Throws(IOException::class)
    private fun route(
        method: String, path: String, body: ByteArray, out: OutputStream
    ) {
        var cleanPath = path
        var query = ""
        val q = cleanPath.indexOf('?')
        if (q >= 0) {
            query = cleanPath.substring(q + 1)
            cleanPath = cleanPath.substring(0, q)
        }
        TvLog.d(TAG, "AirPlay $method $cleanPath")

        val pm = PlayerManager.get()

        // ---- 镜像配对（实验性） ----
        if ("POST" == method && "/pair-setup" == cleanPath) {
            val resp = pairing.handlePairSetup()
            respondBplist(out, if (resp != null) 200 else 500, resp)
        } else if ("POST" == method && "/pair-verify" == cleanPath) {
            val resp = pairing.handlePairVerify(body)
            if (resp != null) respondBplist(out, 200, resp)
            else respondBplist(out, 200, ByteArray(0))
        } else if ("POST" == method && "/fp-setup" == cleanPath) {
            // FairPlay 握手：无法实现（需要苹果的 FP 算法），新 iOS 镜像会因此中断
            TvLog.w(TAG, "fp-setup 请求（FairPlay）：实验版不支持，镜像可能中断")
            respond(out, 501, "")
        } else if ("POST" == method && "/photo" == cleanPath) {
            respond(out, 200, "")
        } else if ("POST" == method && "/play" == cleanPath) {
            val url = extractUrl(body)
            if (!url.isNullOrEmpty()) {
                pm.setUri(url, "AirPlay 投屏")
                respond(out, 200, "")
            } else {
                respond(out, 400, "")
            }
        } else if ("POST" == method && "/stop" == cleanPath) {
            pm.stopByRemote()
            respond(out, 200, "")
        } else if ("POST" == method && "/rate" == cleanPath) {
            // /rate?value=0 暂停；value=1 恢复
            val value = param(query, "value")
            if ("0" == value) pm.pause()
            else pm.play()
            respond(out, 200, "")
        } else if (("POST" == method || "GET" == method) && "/scrub" == cleanPath) {
            val pos = param(query, "position")
            try {
                pm.seekTo((pos!!.toDouble() * 1000).toLong())
            } catch (ignored: Exception) {
            }
            respond(out, 200, "")
        } else if ("GET" == method && "/server-info" == cleanPath) {
            respond(out, 200, serverInfoPlist())
        } else if ("GET" == method && "/playback-info" == cleanPath) {
            respond(out, 200, playbackInfoPlist(pm))
        } else if ("POST" == method && "/reverse" == cleanPath) {
            // 事件通道（Upgrade PTTH/1.0）：基础实现不支持，按 101 升级后直接断开
            out.write(
                ("HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: PTTH/1.0\r\n"
                    + "Connection: Upgrade\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            out.flush()
        } else {
            respond(out, 404, "")
        }
    }

    /** 从请求体提取视频 URL：优先二进制 plist 的 Content-Location/url，其次文本里的 http 链接。 */
    private fun extractUrl(body: ByteArray?): String? {
        if (body == null || body.isEmpty()) return null
        try {
            val map = Bplist.parse(body)
            if (map != null) {
                val loc = map["Content-Location"]
                if (loc is String) return loc
                val url = map["url"]
                if (url is String) return url
            }
        } catch (e: Exception) {
            TvLog.d(TAG, "bplist 解析失败，尝试文本模式")
        }
        // 文本格式: "Content-Location: http://..." 或裸 URL
        val text = String(body, Charsets.UTF_8)
        val m = Pattern.compile("(https?://[\\w./:%#&=?~+\\-]+)").matcher(text)
        return if (m.find()) m.group(1) else null
    }

    fun shutdown() {
        running = false
        try {
            jmdns?.let {
                it.unregisterAllServices()
                it.close()
            }
        } catch (ignored: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (ignored: IOException) {
        }
        pool.shutdownNow()
        TvLog.i(TAG, "AirPlay 服务已停止")
    }

    companion object {
        private const val TAG = "AirplayServer"
        const val PORT = 7000

        private fun macAddress(): String {
            try {
                val ni = java.net.NetworkInterface.getByInetAddress(NetworkUtil.getLocalIp())
                val hw = ni?.hardwareAddress
                if (hw != null) {
                    val sb = StringBuilder()
                    for (b in hw) sb.append(String.format("%02X", b))
                    return sb.toString()
                }
            } catch (ignored: Exception) {
            }
            return "AA:BB:CC:DD:EE:FF"
        }

        private fun param(query: String, name: String): String? {
            for (p in query.split("&".toRegex())) {
                val idx = p.indexOf('=')
                if (idx > 0 && p.substring(0, idx) == name) {
                    return try {
                        java.net.URLDecoder.decode(p.substring(idx + 1), "UTF-8")
                    } catch (e: Exception) {
                        p.substring(idx + 1)
                    }
                }
            }
            return null
        }

        private fun serverInfoPlist(): String {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">" +
                    "<plist version=\"1.0\"><dict>" +
                    "<key>deviceid</key><string>AA:BB:CC:DD:EE:FF</string>" +
                    "<key>features</key><integer>119</integer>" +
                    "<key>model</key><string>AppleTV3,2</string>" +
                    "<key>name</key><string>TVCast</string>" +
                    "<key>protovers</key><string>1.0</string>" +
                    "<key>srcvers</key><string>220.68</string>" +
                    "</dict></plist>"
        }

        private fun playbackInfoPlist(pm: PlayerManager): String {
            val duration = pm.duration / 1000
            val position = pm.position / 1000
            val rate = if ("PLAYING" == pm.transportState) "1.0" else "0.0"
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">" +
                    "<plist version=\"1.0\"><dict>" +
                    "<key>duration</key><real>" + duration + "</real>" +
                    "<key>loadedTimeRanges</key><array><dict>" +
                    "<key>duration</key><real>" + duration + "</real>" +
                    "<key>start</key><real>0.0</real>" +
                    "</dict></array>" +
                    "<key>playbackBufferEmpty</key><true/>" +
                    "<key>rate</key><real>" + rate + "</real>" +
                    "<key>readyToPlay</key><true/>" +
                    "<key>seekableTimeRanges</key><array><dict>" +
                    "<key>duration</key><real>" + duration + "</real>" +
                    "<key>start</key><real>0.0</real>" +
                    "</dict></array>" +
                    "<key>position</key><real>" + position + "</real>" +
                    "</dict></plist>"
        }

        @Throws(IOException::class)
        private fun respond(out: OutputStream, code: Int, body: String?) {
            val data = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val head = "HTTP/1.1 " + code + " " + (if (code == 200) "OK" else "Error") + "\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: " + data.size + "\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(data)
            out.flush()
        }

        /** bplist 响应（pair-setup/pair-verify 用，Content-Type 必须是 octet-stream）。 */
        @Throws(IOException::class)
        private fun respondBplist(out: OutputStream, code: Int, data: ByteArray?) {
            val body = data ?: ByteArray(0)
            val head = "HTTP/1.1 " + code + " " + (if (code == 200) "OK" else "Error") + "\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: " + body.size + "\r\n\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(body)
            out.flush()
        }

        @Throws(IOException::class)
        private fun readLine(input: InputStream): String? {
            val bos = ByteArrayOutputStream()
            var c: Int
            while (true) {
                c = input.read()
                if (c == -1 || c == '\n'.code) break
                if (c != '\r'.code) bos.write(c)
                if (bos.size() > 8192) break
            }
            if (c == -1 && bos.size() == 0) return null
            return bos.toString("UTF-8")
        }

        /** 解码 HTTP chunked 请求体（上限 2MB）。 */
        private fun readChunkedBody(input: InputStream): ByteArray {
            val limit = 2 * 1024 * 1024
            val bos = ByteArrayOutputStream()
            while (bos.size() < limit) {
                val sizeHex = (readLine(input) ?: break).substringBefore(';').trim()
                val size = sizeHex.toIntOrNull(16) ?: break
                if (size <= 0) break
                val chunk = ByteArray(size.coerceAtMost(limit - bos.size()))
                var total = 0
                while (total < chunk.size) {
                    val r = input.read(chunk, total, chunk.size - total)
                    if (r < 0) break
                    total += r
                }
                bos.write(chunk, 0, total)
                input.read(); input.read() // 跳过 CRLF
                if (total < chunk.size) break
            }
            return bos.toByteArray()
        }
    }
}
