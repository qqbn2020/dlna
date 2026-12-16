package com.tvcast.mirror

import android.view.Surface
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import com.tvcast.util.TvLog

/**
 * 镜像流接收服务（TCP 49410）。
 *
 * 协议（配套手机端 App）：
 *  1. 连接后客户端先发送一行文本头：MIRROR {"w":1080,"h":2340}
 *  2. 之后每帧为 4 字节大端长度 + 数据：
 *     - 长度值最高位为 1（负数）表示该帧为编码器配置帧（SPS/PPS，csd-0/csd-1）
 *     - 否则为 H264 Annex-B NAL 数据
 *  3. JSON 命令帧：内容为 {"cmd":"pause"} / {"cmd":"resume"} / {"cmd":"stop"}
 */
object MirrorServer {

    private const val TAG = "MirrorServer"
    const val PORT = 49410

    interface Listener {
        /** 收到镜像会话（可拉起 MirrorActivity）。 */
        fun onSessionStart(width: Int, height: Int)
        fun onSessionEnd()
    }

    fun interface SurfaceProvider {
        fun obtainSurface(): Surface?
    }

    fun get(): MirrorServer = this

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var decoder: MirrorDecoder? = null

    @Volatile
    private var provider: SurfaceProvider? = null
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var hasSessionValue = false

    @Volatile
    private var widthValue = 0

    @Volatile
    private var heightValue = 0

    @Volatile
    private var paused = false

    @Volatile
    private var csd0: ByteArray? = null

    @Volatile
    private var csd1: ByteArray? = null
    private var currentClient: Socket? = null

    fun setListener(l: Listener?) {
        listener = l
    }

    fun setSurfaceProvider(p: SurfaceProvider?) {
        provider = p
    }

    /** 供 AirPlay 镜像等其他会话复用当前渲染面。 */
    val surfaceProvider: SurfaceProvider? get() = provider

    fun hasSession(): Boolean = hasSessionValue
    val width: Int get() = widthValue
    val height: Int get() = heightValue

    /** 启动监听（幂等）。 */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({ acceptLoop() }, "MirrorServer").apply {
            isDaemon = true
            start()
        }
        TvLog.i(TAG, "镜像服务已启动, 端口 $PORT")
    }

    private fun acceptLoop() {
        val server = try {
            ServerSocket(PORT, 8)
        } catch (e: IOException) {
            TvLog.e(TAG, "镜像端口监听失败", e)
            running.set(false)
            return
        }
        serverSocket = server
        while (running.get()) {
            try {
                val s = server.accept()
                val prev = currentClient
                if (prev != null && !prev.isClosed) {
                    // 单会话：拒绝新连接（或踢掉旧的，这里直接拒绝）
                    try {
                        s.close()
                    } catch (ignored: IOException) {
                    }
                    continue
                }
                currentClient = s
                handleClient(s)
            } catch (e: IOException) {
                if (running.get()) TvLog.w(TAG, "镜像 accept 异常", e)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        hasSessionValue = true
        paused = false
        csd0 = null
        csd1 = null
        TvLog.i(TAG, "镜像客户端接入: ${socket.remoteSocketAddress}")
        try {
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())

            // 1. 文本头: MIRROR {...}
            val header = readLine(input)
            if (header == null || !header.startsWith("MIRROR")) {
                throw IOException("协议头错误: $header")
            }
            widthValue = 1080
            heightValue = 1920
            var m = Pattern.compile("\"w\"\\s*:\\s*(\\d+)").matcher(header)
            if (m.find()) widthValue = m.group(1)?.toInt() ?: widthValue
            m = Pattern.compile("\"h\"\\s*:\\s*(\\d+)").matcher(header)
            if (m.find()) heightValue = m.group(1)?.toInt() ?: heightValue
            TvLog.i(TAG, "镜像会话: ${widthValue}x${heightValue}")

            listener?.let { l ->
                try {
                    l.onSessionStart(widthValue, heightValue)
                } catch (ignored: Exception) {
                }
            }
            // 尝试立即绑定 Surface（MirrorActivity 已在前台时）
            tryAttachSurface()

            // 2. 帧循环
            while (running.get()) {
                val len = input.readInt()
                if (len == 0) break
                val config = len < 0
                val size = len and 0x7FFFFFFF
                if (size <= 0 || size > 4 * 1024 * 1024) break
                val data = ByteArray(size)
                input.readFully(data)

                if (!config && size > 1 && data[0] == '{'.code.toByte()) {
                    // JSON 命令帧
                    val cmd = String(data)
                    if (cmd.contains("\"pause\"")) {
                        paused = true
                        TvLog.d(TAG, "镜像暂停")
                    } else if (cmd.contains("\"resume\"")) {
                        paused = false
                        TvLog.d(TAG, "镜像恢复")
                    } else if (cmd.contains("\"stop\"")) {
                        break
                    }
                    continue
                }

                if (config) {
                    // 编码器配置帧（SPS / PPS）
                    if (csd0 == null) csd0 = data
                    else if (csd1 == null) csd1 = data
                    continue
                }

                val dec = decoder
                if (paused || dec == null) continue // 暂停/无渲染面时丢帧
                dec.feed(data)
            }
        } catch (e: IOException) {
            TvLog.i(TAG, "镜像连接结束: ${e.message}")
        } finally {
            hasSessionValue = false
            stopDecoder()
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
            if (currentClient === socket) currentClient = null
            listener?.let { l ->
                try {
                    l.onSessionEnd()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun readLine(input: DataInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) break
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 4096) break
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    /** MirrorActivity 有可用 Surface 时创建解码器（用会话起始的 SPS/PPS 初始化）。 */
    fun tryAttachSurface() {
        val p = provider ?: return
        if (decoder != null) return
        val surface = p.obtainSurface() ?: return
        if (!surface.isValid) return
        try {
            decoder = MirrorDecoder(surface, csd0, csd1, widthValue, heightValue)
            TvLog.i(TAG, "镜像解码器已创建")
        } catch (e: Exception) {
            TvLog.e(TAG, "解码器创建失败", e)
            decoder = null
        }
    }

    fun detachSurface() {
        stopDecoder()
    }

    private fun stopDecoder() {
        val dec = decoder
        decoder = null
        dec?.stop()
    }

    /** 本地主动断开（MirrorActivity 的"断开"按钮）。 */
    fun stopSession() {
        try {
            currentClient?.close()
        } catch (ignored: IOException) {
        }
    }

    fun shutdown() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (ignored: IOException) {
        }
        stopDecoder()
        try {
            currentClient?.close()
        } catch (ignored: IOException) {
        }
    }
}
