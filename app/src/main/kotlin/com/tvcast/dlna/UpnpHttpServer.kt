package com.tvcast.dlna

import android.content.Context
import com.tvcast.player.PlayerManager
import com.tvcast.util.NetworkUtil
import com.tvcast.util.Settings
import com.tvcast.util.TvLog
import com.tvcast.web.PushPage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private class HttpRequest {
    var method: String = ""
    var path: String = ""
    val headers: MutableMap<String, String> = HashMap()
    var body: ByteArray = ByteArray(0)
    var wantClose = false

    fun header(name: String): String? = headers[name] ?: headers[name.lowercase(Locale.US)]
}

private class HttpResponse {
    var status = 200
    var contentType = "text/xml; charset=\"utf-8\""
    var body: ByteArray = ByteArray(0)
    val headers: MutableMap<String, String> = HashMap()
}

/**
 * 内建 UPnP HTTP 服务器（基于原始 ServerSocket，无第三方依赖）。
 * 路由：
 *   GET  /description.xml                 设备描述
 *   GET  /{Service}.xml                   SCPD（assets 内静态文件）
 *   POST /control/{Service}               SOAP 控制
 *   SUBSCRIBE/UNSUBSCRIBE /event/{Service} GENA 事件订阅
 *   GET  / , /push                        网页推屏页
 *   POST /api/push, /api/control, /api/status  网页推屏接口
 */
class UpnpHttpServer(context: Context, val port: Int) {

    private val context = context.applicationContext
    private var serverSocket: ServerSocket? = null
    /** 固定上限：家庭内网设备数有限，避免异常客户端打满线程。 */
    private val pool: ExecutorService = Executors.newFixedThreadPool(32) { r ->
        Thread(r, "UpnpHttp").apply { isDaemon = true }
    }

    @Volatile
    private var running = false

    @Synchronized
    @Throws(IOException::class)
    fun start() {
        if (running) return
        // 绑定失败时向上抛 IOException，由 DlnaService 换端口重试
        val server = ServerSocket(port, 64)
        serverSocket = server
        running = true
        activePort = port
        onPortChanged?.invoke(port)
        pool.execute {
            while (running) {
                try {
                    val s = server.accept()
                    s.soTimeout = SOCKET_TIMEOUT_MS
                    pool.execute { handleConnection(s) }
                } catch (e: IOException) {
                    if (running) TvLog.w(TAG, "accept 失败", e)
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    TvLog.w(TAG, "连接池已满，拒绝新连接")
                }
            }
        }
        TvLog.i(TAG, "UPnP HTTP 服务器已启动, 端口 $port")
    }

    @Synchronized
    fun shutdown() {
        if (running) {
            running = false
            try {
                serverSocket?.close()
            } catch (ignored: IOException) {
            }
            if (activePort == port) activePort = 0
            onPortChanged?.invoke(0)
        }
        // 关键：回收线程池。start() 绑定端口失败时也需要调用，否则换端口重试会泄漏线程
        pool.shutdownNow()
    }

    // ---------------- connection handling ----------------

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val inStream = socket.getInputStream()
            val out = socket.getOutputStream()
            while (running) {
                val req = readRequest(inStream) ?: break
                val resp = route(req)
                writeResponse(out, req, resp)
                // 响应统一使用 Connection: close，逐请求关闭以简化实现并提高兼容性
                break
            }
        } catch (e: Exception) {
            // 超时/连接复位：正常情况，忽略
        } finally {
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
        }
    }

    // ---------------- routing ----------------

    private fun route(req: HttpRequest): HttpResponse {
        val path = stripQuery(req.path)
        TvLog.d(TAG, req.method + " " + path)

        // 网页推屏（二维码直连）
        if ("/" == path || "/push" == path) return html(PushPage.load(context))
        if ("/api/status" == path && "GET" == req.method) return json(statusJson())
        if ("/api/push" == path && "POST" == req.method) {
            val body = String(req.body, Charsets.UTF_8)
            val uri = extractJsonString(body, "uri")
            var title = extractJsonString(body, "title")
            val sub = extractJsonString(body, "sub")
            if (uri.isNullOrEmpty()) return json("{\"ok\":false,\"err\":\"missing uri\"}")
            if (title.isNullOrEmpty()) title = "网页推屏"
            val pm = PlayerManager.get()
            // 请求头透传（防盗链流）
            val headers = HashMap<String, String>()
            val ua = extractJsonString(body, "ua")
            val referer = extractJsonString(body, "referer")
            if (!ua.isNullOrEmpty()) headers["User-Agent"] = ua
            if (!referer.isNullOrEmpty()) headers["Referer"] = referer
            // 图片链接走图片页，其余按视频播放
            if (isImageUri(uri)) pm.setImage(uri, title)
            else pm.setUri(uri, title, sub, headers.ifEmpty { null })
            return json("{\"ok\":true}")
        }
        if ("/api/control" == path && "POST" == req.method) {
            val body = String(req.body, Charsets.UTF_8)
            val action = extractJsonString(body, "action")
            val pm = PlayerManager.get()
            when (action) {
                "play" -> pm.play()
                "pause" -> pm.pause()
                "stop" -> pm.stopByRemote()
                "volup" -> pm.setVolume(minOf(1f, pm.volume + 0.1f))
                "voldown" -> pm.setVolume(maxOf(0f, pm.volume - 0.1f))
                "seek" -> extractJsonNumber(body, "value")?.let { pm.seekTo(it.toLong() * 1000) }
                "speed" -> extractJsonNumber(body, "value")?.let { pm.setSpeed(it.toFloat()) }
                "quality" -> pm.setQuality(extractJsonString(body, "value") ?: "auto")
                else -> return json("{\"ok\":false,\"err\":\"unknown action\"}")
            }
            return json("{\"ok\":true}")
        }

        // 设备描述
        if ("/description.xml" == path) {
            val name = Settings.getDeviceName(context)
            val udn = Settings.getUdn(context)
            val ip = NetworkUtil.getLocalIp()?.hostAddress ?: "0.0.0.0"
            return xml(UpnpXml.deviceDescription(name, udn, "http://$ip:$port"))
        }

        // SCPD 静态文件
        if ("/AVTransport.xml" == path || "/RenderingControl.xml" == path || "/ConnectionManager.xml" == path) {
            val data = readAsset(path.substring(1))
            return if (data != null) bytes(data) else notFound()
        }

        // SOAP 控制
        if (path.startsWith("/control/")) {
            if ("POST" != req.method) return notFound()
            val service = path.substring("/control/".length)
            if (service !in SERVICES) return notFound()
            val r = SoapActionHandler.handle(req.header("SOAPACTION"), String(req.body, Charsets.UTF_8))
            val resp = xml(r.xml)
            resp.status = if (r.ok) 200 else 500
            return resp
        }

        // GENA 订阅
        if (path.startsWith("/event/")) {
            val service = path.substring("/event/".length)
            val result = EventSubscribers.get().handleSubscription(service, req.method, req.headers)
            val resp = HttpResponse()
            resp.status = if (result.contains("FAILED") || result == "BAD_REQUEST") 412 else 200
            if (result.startsWith("SUBSCRIBED:") || result.startsWith("RENEWED:")) {
                val sid = result.substring(result.indexOf(':') + 1)
                resp.headers["SID"] = sid
                resp.headers["TIMEOUT"] = "Second-1800"
            }
            return resp
        }

        return notFound()
    }

    /** 网页推屏状态回显所需的最小状态快照。 */
    private fun statusJson(): String {
        val pm = PlayerManager.get()
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("{\"ok\":true,\"state\":\"").append(pm.transportState).append('"')
            append(",\"title\":\"").append(esc(pm.currentTitle)).append('"')
            append(",\"uri\":\"").append(esc(pm.currentUri)).append('"')
            append(",\"position\":").append(pm.position / 1000)
            append(",\"duration\":").append(maxOf(0, pm.duration) / 1000)
            append(",\"volume\":").append((pm.volume * 100).toInt())
            append(",\"muted\":").append(pm.isMuted)
            append(",\"subscribers\":").append(EventSubscribers.get().totalSubscriberCount())
            append('}')
        }
    }

    private fun readAsset(name: String): ByteArray? {
        return try {
            context.assets.open(name).use { input ->
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    bos.write(buf, 0, r)
                }
                bos.toByteArray()
            }
        } catch (e: IOException) {
            null
        }
    }

    companion object {
        private const val TAG = "UpnpHttpServer"
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 5 * 1024 * 1024
        private val SERVICES = setOf("AVTransport", "RenderingControl", "ConnectionManager")
        private val IMAGE_SUFFIXES = listOf(".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp", ".heic")

        /** 当前 HTTP 服务端口（供二维码/网页推屏使用）。 */
        @Volatile
        var activePort = 0

        /** 端口就绪/失效回调，主界面据此即时刷新二维码，替代固定延时猜测。 */
        @Volatile
        var onPortChanged: ((Int) -> Unit)? = null

        /** URL 是否为图片（忽略查询串）。 */
        fun isImageUri(uri: String): Boolean {
            val lower = uri.lowercase()
            val qi = lower.indexOf('?')
            val p = if (qi >= 0) lower.substring(0, qi) else lower
            return IMAGE_SUFFIXES.any { p.endsWith(it) }
        }

        /** 读取一个完整 HTTP 请求（头 + Content-Length/Chunked 指定的 body）。 */
        @Throws(IOException::class)
        private fun readRequest(input: InputStream): HttpRequest? {
            val head = ByteArrayOutputStream()
            // 4 字节滚动窗口检测 \r\n\r\n / \n\n，兼容只用 LF 的发送端
            var w0: Int
            var w1 = -1
            var w2 = -1
            var w3 = -1
            var found = false
            while (true) {
                val cur = input.read()
                if (cur == -1) break
                head.write(cur)
                w0 = w1; w1 = w2; w2 = w3; w3 = cur
                if (w0 == 0x0D && w1 == 0x0A && w2 == 0x0D && w3 == 0x0A) {
                    found = true
                    break
                }
                if (w2 == 0x0A && w3 == 0x0A) {
                    found = true
                    break
                }
                if (head.size() > MAX_HEADER_BYTES) break
            }
            if (!found) return if (head.size() == 0) null else HttpRequest()

            val headStr = String(head.toByteArray(), Charsets.UTF_8)
            val req = HttpRequest()
            val lines = headStr.split("\r\n|\n".toRegex())
            if (lines.isEmpty() || lines[0].isEmpty()) return null
            val rl = lines[0].split(" ".toRegex())
            if (rl.size < 2) return null
            req.method = rl[0].uppercase(Locale.US)
            req.path = rl[1]

            var contentLength = 0
            var chunked = false
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    val k = lines[i].substring(0, idx).trim().lowercase(Locale.US)
                    val v = lines[i].substring(idx + 1).trim()
                    req.headers[k] = v
                    when (k) {
                        "content-length" -> contentLength = v.toIntOrNull() ?: 0
                        "transfer-encoding" -> chunked = v.contains("chunked", ignoreCase = true)
                        "connection" -> if (v.equals("close", ignoreCase = true)) req.wantClose = true
                    }
                }
            }

            req.body = when {
                chunked -> readChunked(input)
                contentLength > 0 -> readFixed(input, contentLength.coerceAtMost(MAX_BODY_BYTES))
                else -> ByteArray(0)
            }
            return req
        }

        @Throws(IOException::class)
        private fun readFixed(input: InputStream, length: Int): ByteArray {
            val buf = ByteArray(length)
            var total = 0
            while (total < length) {
                val r = input.read(buf, total, length - total)
                if (r < 0) break
                total += r
            }
            return if (total == length) buf else buf.copyOf(total)
        }

        /** 解析 HTTP chunked 编码（AirPlay/部分浏览器 POST 会使用）。 */
        @Throws(IOException::class)
        private fun readChunked(input: InputStream): ByteArray {
            val bos = ByteArrayOutputStream()
            while (bos.size() < MAX_BODY_BYTES) {
                val line = readAsciiLine(input) ?: break
                val semi = line.indexOf(';')
                val sizeHex = (if (semi >= 0) line.substring(0, semi) else line).trim()
                val size = try {
                    sizeHex.toInt(16)
                } catch (e: NumberFormatException) {
                    break
                }
                if (size <= 0) break
                val chunk = readFixed(input, size.coerceAtMost(MAX_BODY_BYTES - bos.size()))
                bos.write(chunk, 0, chunk.size)
                // 跳过 chunk 后的 CRLF
                input.read(); input.read()
                if (chunk.size < size) break
            }
            return bos.toByteArray()
        }

        private fun readAsciiLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (sb.length < 1024) {
                val c = input.read()
                if (c == -1) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                sb.append(c.toChar())
            }
            return sb.toString()
        }

        @Throws(IOException::class)
        private fun writeResponse(out: OutputStream, req: HttpRequest, resp: HttpResponse) {
            val sb = StringBuilder("HTTP/1.1 " + resp.status + " " + statusText(resp.status) + "\r\n")
            sb.append("CONTENT-TYPE: ").append(resp.contentType).append("\r\n")
            sb.append("CONTENT-LENGTH: ").append(resp.body.size).append("\r\n")
            sb.append("SERVER: Android UPnP/1.0 TVCast/1.0\r\n")
            for (h in resp.headers.entries) sb.append(h.key).append(": ").append(h.value).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.write(resp.body)
            out.flush()
            req.wantClose = true
        }

        private fun statusText(code: Int): String = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            412 -> "Precondition Failed"
            500 -> "Internal Server Error"
            else -> "Status"
        }

        private fun stripQuery(path: String): String {
            val q = path.indexOf('?')
            return if (q >= 0) path.substring(0, q) else path
        }

        private fun xml(content: String): HttpResponse = HttpResponse().apply {
            body = content.toByteArray(Charsets.UTF_8)
        }

        private fun html(content: String): HttpResponse = HttpResponse().apply {
            contentType = "text/html; charset=\"utf-8\""
            body = content.toByteArray(Charsets.UTF_8)
        }

        private fun json(content: String): HttpResponse = HttpResponse().apply {
            contentType = "application/json; charset=\"utf-8\""
            body = content.toByteArray(Charsets.UTF_8)
        }

        /** 极简 JSON 字符串字段提取（避免引入 JSON 库）；按 key 缓存正则。
         *  不用 getOrPut：Kotlin 会生成 HashMap.getOrDefault（API 24+），与 minSdk 21 冲突。 */
        private val jsonStringRegexCache = HashMap<String, Regex>()
        private val jsonNumberRegexCache = HashMap<String, Regex>()

        private fun cachedRegex(cache: HashMap<String, Regex>, key: String, build: () -> Regex): Regex =
            synchronized(cache) { cache[key] ?: build().also { cache[key] = it } }

        private fun extractJsonString(jsonText: String?, key: String): String? {
            if (jsonText == null) return null
            val regex = cachedRegex(jsonStringRegexCache, key) {
                Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            }
            val m = regex.find(jsonText) ?: return null
            return (m.groupValues[1])
                .replace("\\\"", "\"").replace("\\\\", "\\").replace("\\/", "/")
        }

        /** 极简 JSON 数值字段提取。 */
        private fun extractJsonNumber(jsonText: String?, key: String): Double? {
            if (jsonText == null) return null
            val regex = cachedRegex(jsonNumberRegexCache, key) {
                Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)")
            }
            val m = regex.find(jsonText)
            if (m != null) return m.groupValues[1].toDoubleOrNull()
            // 兼容字符串形式的数值
            return extractJsonString(jsonText, key)?.trim()?.toDoubleOrNull()
        }

        private fun bytes(data: ByteArray): HttpResponse = HttpResponse().apply {
            body = data
            contentType = "text/xml; charset=\"utf-8\""
        }

        private fun notFound(): HttpResponse = HttpResponse().apply { status = 404 }
    }
}
