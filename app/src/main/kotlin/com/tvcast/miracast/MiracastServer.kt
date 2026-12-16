package com.tvcast.miracast

import android.content.Context
import android.content.Intent
import android.net.wifi.p2p.WifiP2pManager
import com.tvcast.airplay.SpsParser
import com.tvcast.mirror.MirrorActivity
import com.tvcast.mirror.MirrorDecoder
import com.tvcast.mirror.MirrorServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.regex.Pattern
import com.tvcast.util.TvLog

/**
 * Miracast / Wi-Fi Display Sink（实验性，多数电视需要 root/系统签名）：
 *  - RTSP (TCP 7236)：M1 OPTIONS / M3 GET_PARAMETER / M4 SET_PARAMETER / M5 route / M6 SETUP / M7 PLAY / TEARDOWN
 *  - RTP (UDP)：接收 MPEG2-TS → TsDemuxer 提取 H264 → MediaCodec 解码渲染
 *  - 尝试通过 WifiP2pManager 广播 WFD IE（未 root 设备上通常失败，此时源端无法发现本机，
 *    但协议栈保留：可用于 rooted ROM 或调试工具直连）
 */
class MiracastServer(context: Context) {

    private val context = context.applicationContext
    private var rtspSocket: ServerSocket? = null
    private val pool: ExecutorService = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "MiracastRtsp").apply { isDaemon = true }
    }

    @Volatile
    private var running = false

    // 会话状态
    @Volatile
    private var rtpSocket: DatagramSocket? = null

    @Volatile
    private var rtpThread: Thread? = null

    @Volatile
    private var demuxer: TsDemuxer? = null

    @Volatile
    private var decoder: MirrorDecoder? = null

    @Volatile
    private var rtpPort = RTP_PORT

    @Volatile
    private var width = 1920

    @Volatile
    private var height = 1080

    @Volatile
    private var paused = false

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                val server = ServerSocket(RTSP_PORT, 8)
                rtspSocket = server
                TvLog.i(TAG, "Miracast RTSP 已监听: $RTSP_PORT")
                advertiseWfd()
                while (running) {
                    val sock = server.accept()
                    pool.execute { handleRtsp(sock) }
                }
            } catch (e: IOException) {
                if (running) TvLog.w(TAG, "Miracast RTSP 异常", e)
            }
        }
    }

    /** 尝试广播 WFD IE + 建立 P2P 组（未 root 大概率失败，仅日志提示）。 */
    private fun advertiseWfd() {
        try {
            val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (mgr == null) {
                TvLog.w(TAG, "设备不支持 Wi-Fi Direct，Miracast 源端无法发现本机")
                return
            }
            val channel = mgr.initialize(context, context.mainLooper, null)
            // 反射构造 WifiP2pWfdInfo（hidden API）
            val wfdInfoCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val wfd = wfdInfoCls.getDeclaredConstructor().newInstance()
            wfdInfoCls.getMethod("setWfdEnabled", Boolean::class.javaPrimitiveType).invoke(wfd, true)
            wfdInfoCls.getMethod("setDeviceType", Int::class.javaPrimitiveType).invoke(wfd, 1) // 1 = WFD Sink
            wfdInfoCls.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType).invoke(wfd, true)
            wfdInfoCls.getMethod("setControlPort", Int::class.javaPrimitiveType).invoke(wfd, RTSP_PORT)
            try {
                wfdInfoCls.getMethod("setMaxThroughput", Int::class.javaPrimitiveType).invoke(wfd, 50)
            } catch (ignored: Exception) {
            }
            try {
                mgr.javaClass.getMethod(
                    "setWfdInfo",
                    WifiP2pManager.Channel::class.java, wfdInfoCls,
                    WifiP2pManager.ActionListener::class.java
                ).invoke(mgr, channel, wfd, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { TvLog.i(TAG, "WFD IE 广播成功") }
                    override fun onFailure(reason: Int) {
                        TvLog.w(TAG, "WFD IE 广播失败 reason=$reason（需要 root/系统权限）")
                    }
                })
            } catch (e: Exception) {
                TvLog.w(TAG, "setWfdInfo 反射调用失败（非系统应用无法广播 WFD IE）")
            }
            // 建立持久 P2P 组以接受源端连接
            try {
                mgr.createGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { TvLog.i(TAG, "P2P 组已创建") }
                    override fun onFailure(reason: Int) { TvLog.w(TAG, "P2P 组创建失败 reason=$reason") }
                })
            } catch (e: Exception) {
                TvLog.w(TAG, "createGroup 调用失败", e)
            }
        } catch (t: Throwable) {
            TvLog.w(TAG, "WFD 初始化失败", t)
        }
    }

    // ---------------- RTSP ----------------

    private fun handleRtsp(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val out = socket.getOutputStream()
            while (running) {
                val requestLine = readLine(input)
                if (requestLine.isNullOrEmpty()) break
                val parts = requestLine.split(" ".toRegex())
                if (parts.size < 2) break
                val method = parts[0].uppercase(Locale.US)
                val uri = parts[1]

                val headers = HashMap<String, String>()
                var contentLength = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase(Locale.US)
                        val v = line.substring(idx + 1).trim()
                        headers[k] = v
                        if ("content-length" == k) {
                            contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                }
                val body = ByteArray(maxOf(0, minOf(contentLength, 65536)))
                var total = 0
                while (total < body.size) {
                    val r = input.read(body, total, body.size - total)
                    if (r < 0) break
                    total += r
                }

                // 不用 Map.getOrDefault（API 24+），保持 minSdk 21 兼容
                val cseq = headers["cseq"] ?: "1"
                val keepGoing = dispatch(
                    method, uri, cseq, String(body, Charsets.UTF_8),
                    headers["transport"] ?: "", out
                )
                out.flush()
                if (!keepGoing) break
            }
        } catch (e: IOException) {
            TvLog.i(TAG, "RTSP 连接结束: ${e.message}")
        } finally {
            stopSession()
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
        }
    }

    /** 返回 false 表示会话结束（TEARDOWN）。 */
    @Throws(IOException::class)
    private fun dispatch(
        method: String, uri: String, cseq: String, body: String,
        transportHeader: String, out: OutputStream
    ): Boolean {
        TvLog.d(TAG, "WFD $method $uri")

        when (method) {
            "OPTIONS" -> {
                respond(out, cseq, "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN")
                return true
            }
            "GET_PARAMETER" -> {
                // M3：能力协商
                val sb = StringBuilder()
                sb.append("wfd_video_formats: 00 00 03 10 00000002 00000000 00000000 00002f2f\r\n")
                sb.append("wfd_audio_codecs: LPCM 00000002 00\r\n")
                sb.append("wfd_client_rtp_ports: RTP/AVP/UDP;unicast;").append(RTP_PORT).append(" 0 mode=play\r\n")
                sb.append("wfd_uibc_capability: none\r\n")
                sb.append("wfd_content_protection: none\r\n")
                val b = sb.toString().toByteArray(Charsets.UTF_8)
                out.write(
                    ("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n"
                        + "Content-Type: text/parameters\r\nContent-Length: " + b.size + "\r\n\r\n")
                        .toByteArray(Charsets.UTF_8)
                )
                out.write(b)
                return true
            }
            "SET_PARAMETER" -> {
                // M4/M5：解析源端声明的 RTP 端口、分辨率等
                parseClientRtpPorts(body)
                respond(out, cseq, "")
                return true
            }
            "SETUP" -> {
                // M6：Transport 头里的 client_port 即双方约定端口
                parseClientRtpPorts(transportHeader)
                respond(
                    out, cseq, "Session: 1\r\nTransport: RTP/AVP/UDP;unicast;client_port="
                        + rtpPort + ";server_port=" + rtpPort
                )
                return true
            }
            "PLAY" -> {
                respond(out, cseq, "")
                startRtpSession()
                return true
            }
            "PAUSE" -> {
                respond(out, cseq, "")
                paused = true
                return true
            }
            "TEARDOWN" -> {
                respond(out, cseq, "")
                stopSession()
                return false
            }
            else -> {
                respond(out, cseq, "")
                return true
            }
        }
    }

    private fun parseClientRtpPorts(body: String) {
        // 源端在 wfd_client_rtp_ports 里声明 sink 应使用的 RTP 端口
        val m = Pattern.compile("client_port\\s*=\\s*(\\d+)").matcher(body)
        if (m.find()) {
            rtpPort = m.group(1)?.toIntOrNull() ?: rtpPort
        }
        // 源端声明的视频分辨率（wfd_video_formats 选定值），粗略解析 cbm40 参数
        val vm = Pattern.compile("wfd_video_formats:\\s*([\\w ]+)").matcher(body)
        if (vm.find()) {
            TvLog.d(TAG, "源端视频格式: ${vm.group(1)}")
        }
    }

    // ---------------- RTP / 解码 ----------------

    private fun startRtpSession() {
        stopSession()
        paused = false
        width = 1920
        height = 1080
        notifySessionStart()

        val thread = Thread({
            try {
                val sock = DatagramSocket(null)
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), rtpPort))
                rtpSocket = sock
                TvLog.i(TAG, "RTP 接收已启动, 端口 $rtpPort")

                val demux = TsDemuxer(
                    TsDemuxer.FrameCallback { annexb -> this@MiracastServer.onFrame(annexb) }
                )
                demuxer = demux
                val buf = ByteArray(65536)
                val pkt = DatagramPacket(buf, buf.size)
                while (running && !sock.isClosed) {
                    sock.receive(pkt)
                    // RTP 头：12 字节固定 + CSRC
                    if (pkt.length <= 12) continue
                    val cc = buf[0].toInt() and 0x0F
                    val ext = (buf[0].toInt() and 0x10) != 0
                    var off = 12 + cc * 4
                    if (ext && pkt.length > off + 4) {
                        val extLen = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
                        off += 4 + extLen * 4
                    }
                    if (off < pkt.length) {
                        demux.feed(buf, off, pkt.length - off)
                    }
                }
            } catch (e: Exception) {
                TvLog.i(TAG, "RTP 接收结束: ${e.message}")
            } finally {
                stopDecoder()
            }
        }, "MiracastRtp")
        thread.isDaemon = true
        rtpThread = thread
        thread.start()
    }

    private fun onFrame(annexb: ByteArray) {
        if (paused) return
        // 从 SPS 解析分辨率
        if (annexb.size > 5 && annexb[3].toInt() == 1) {
            val type = annexb[4].toInt() and 0x1F
            if (type == 7) {
                val dim = SpsParser.parse(annexb.copyOfRange(4, annexb.size))
                if (dim != null && (dim[0] != width || dim[1] != height)) {
                    width = dim[0]
                    height = dim[1]
                    TvLog.i(TAG, "Miracast 分辨率: ${width}x${height}")
                    stopDecoder() // 用新 SPS 重建解码器
                }
            }
        }
        var dec = decoder
        if (dec == null) {
            tryAttachSurface()
            dec = decoder
        }
        dec?.feed(annexb)
    }

    private fun notifySessionStart() {
        try {
            val intent = Intent(context, MirrorActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(intent)
        } catch (e: Exception) {
            TvLog.w(TAG, "拉起镜像页失败", e)
        }
    }

    private fun tryAttachSurface() {
        val p = MirrorServer.get().surfaceProvider ?: return
        val surface = p.obtainSurface() ?: return
        if (!surface.isValid) return
        try {
            // 无 SPS/PPS 时先按默认 1080p 配置（SPS 到来会重建）
            decoder = MirrorDecoder(surface, null, null, width, height)
            TvLog.i(TAG, "Miracast 解码器已创建")
        } catch (e: Exception) {
            TvLog.e(TAG, "解码器创建失败", e)
            decoder = null
        }
    }

    private fun stopDecoder() {
        val dec = decoder
        decoder = null
        dec?.stop()
    }

    fun stopSession() {
        val t = rtpThread
        rtpThread = null
        val s = rtpSocket
        rtpSocket = null
        s?.close()
        stopDecoder()
        t?.interrupt()
    }

    fun shutdown() {
        running = false
        stopSession()
        try {
            rtspSocket?.close()
        } catch (ignored: IOException) {
        }
        pool.shutdownNow()
        TvLog.i(TAG, "Miracast 服务已停止")
    }

    companion object {
        private const val TAG = "MiracastServer"
        const val RTSP_PORT = 7236
        const val RTP_PORT = 1028

        @Throws(IOException::class)
        private fun respond(out: OutputStream, cseq: String, extraHeaders: String?) {
            val head = "RTSP/1.0 200 OK\r\n" +
                    "CSeq: " + cseq + "\r\n" +
                    (if (extraHeaders.isNullOrEmpty()) "" else extraHeaders + "\r\n") +
                    "\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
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
    }
}
