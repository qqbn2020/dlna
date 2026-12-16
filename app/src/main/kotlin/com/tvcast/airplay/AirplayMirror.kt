package com.tvcast.airplay

import android.content.Context
import android.content.Intent
import com.tvcast.mirror.MirrorActivity
import com.tvcast.mirror.MirrorDecoder
import com.tvcast.mirror.MirrorServer
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import com.tvcast.util.TvLog

/**
 * AirPlay 屏幕镜像流接收（实验性）：
 *  - 处理 POST /stream 的 chunked 二进制流
 *  - 消息格式：8 字节大端长度 + 载荷；载荷内子包：
 *      0x00000080 = SPS/PPS 参数包（内含 "h264" 标记）
 *      0x00000000 = 未加密 H264 NAL 帧
 *      0x00000002 = FairPlay 加密帧（无法解密，丢弃）
 *  - 解码渲染复用 MirrorDecoder + MirrorActivity（Surface 由 MirrorServer 的 provider 提供）
 */
class AirplayMirror(context: Context) {

    private val context = context.applicationContext

    @Volatile
    private var decoder: MirrorDecoder? = null

    @Volatile
    private var paused = false

    @Volatile
    private var width = 1280

    @Volatile
    private var height = 720

    @Volatile
    private var csd0: ByteArray? = null

    @Volatile
    private var csd1: ByteArray? = null

    /** /stream 会话入口（在连接线程上运行，直到流结束）。 */
    fun startSession(rawIn: InputStream, out: OutputStream) {
        TvLog.i(TAG, "AirPlay 镜像会话开始")
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: 0\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            out.flush()

            val input = DataInputStream(DechunkInputStream(rawIn))
            notifySessionStart()

            while (!Thread.currentThread().isInterrupted) {
                val size = input.readLong()
                if (size <= 0 || size > MAX_PAYLOAD) {
                    TvLog.i(TAG, "镜像流结束（size=$size）")
                    break
                }
                val payload = ByteArray(size.toInt())
                input.readFully(payload)
                parsePayload(payload)
            }
        } catch (e: IOException) {
            TvLog.i(TAG, "镜像流断开: ${e.message}")
        } finally {
            stopDecoder()
            TvLog.i(TAG, "AirPlay 镜像会话结束")
        }
    }

    private fun parsePayload(payload: ByteArray) {
        try {
            val bb = ByteBuffer.wrap(payload)
            val header = bb.getInt()
            if (header == 0x00000080) {
                // SPS/PPS 参数包
                val paramSize = bb.getInt()
                val param = ByteArray(paramSize)
                bb.get(param)
                val payloadSize = bb.getInt()
                // param 以 ASCII "h264" 标记开头
                if (paramSize > 4) {
                    handleSpsPps(param.copyOfRange(4, paramSize))
                }
                if (payloadSize > 0) {
                    val frame = ByteArray(payloadSize)
                    bb.get(frame)
                    feedFrame(frame)
                }
            } else if (header == 0x00000000) {
                val payloadSize = bb.getInt()
                bb.getInt() // payload index
                if (payloadSize > 0) {
                    val frame = ByteArray(payloadSize)
                    bb.get(frame)
                    feedFrame(frame)
                }
            } else if (header == 0x00000002) {
                TvLog.w(TAG, "收到 FairPlay 加密视频帧（本实验版无法解密，已丢弃）")
            } else {
                TvLog.d(TAG, "未知镜像子包 header=0x" + Integer.toHexString(header) + "，跳过")
            }
        } catch (e: Exception) {
            TvLog.w(TAG, "镜像载荷解析异常", e)
        }
    }

    private fun handleSpsPps(spspps: ByteArray) {
        // spspps 为带起始码的 NAL 序列，拆出 SPS(7) / PPS(8)
        var i = 0
        var curSps: ByteArray? = null
        var curPps: ByteArray? = null
        while (i < spspps.size - 4) {
            val scLen = if (spspps[i].toInt() == 0 && spspps[i + 1].toInt() == 0
                && spspps[i + 2].toInt() == 1
            ) 3 else if (spspps[i].toInt() == 0 && spspps[i + 1].toInt() == 0
                && spspps[i + 2].toInt() == 0 && spspps[i + 3].toInt() == 1
            ) 4 else {
                i++
                continue
            }
            val start = i + scLen
            val next = indexOfNextStartCode(spspps, start)
            val nal = spspps.copyOfRange(start, if (next < 0) spspps.size else next)
            if (nal.size > 1) {
                val type = nal[0].toInt() and 0x1F
                if (type == 7) curSps = spsToAnnexB(nal)
                else if (type == 8) curPps = spsToAnnexB(nal)
            }
            i = start
        }
        if (curSps != null) csd0 = curSps
        if (curPps != null) csd1 = curPps
        if (curSps != null) {
            val dim = SpsParser.parse(curSps)
            if (dim != null && (dim[0] != width || dim[1] != height)) {
                width = dim[0]
                height = dim[1]
                TvLog.i(TAG, "镜像分辨率: ${width}x${height}")
                // 通知宽高比更新（MirrorActivity 会调整 SurfaceView 比例）
                notifySessionStart()
            }
        }
        // 分辨率/参数更新后重建解码器
        tryAttachSurface(true)
    }

    private fun feedFrame(frame: ByteArray) {
        if (paused) return
        decoder?.feed(frame)
    }

    private fun notifySessionStart() {
        try {
            val intent = Intent(context, MirrorActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(intent)
        } catch (e: Exception) {
            TvLog.w(TAG, "拉起镜像页失败（Android 10+ 可能需悬浮窗权限）", e)
        }
    }

    /** 等待 Surface 并创建/重建解码器。 */
    private fun tryAttachSurface(forceRebuild: Boolean) {
        val p = MirrorServer.get().surfaceProvider ?: return
        if (forceRebuild) stopDecoder()
        if (decoder != null) return
        val surface = p.obtainSurface() ?: return
        if (!surface.isValid) return
        try {
            decoder = MirrorDecoder(surface, csd0, csd1, width, height)
            TvLog.i(TAG, "AirPlay 镜像解码器已创建 ${width}x${height}")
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

    // ---------------- chunked transfer 解码 ----------------

    /** RFC 7230 chunked 编码解包流。 */
    class DechunkInputStream(private val input: InputStream) : InputStream() {

        private var chunkRemaining = 0L
        private var done = false

        @Throws(IOException::class)
        override fun read(): Int {
            if (done) return -1
            if (chunkRemaining == 0L && !nextChunk()) return -1
            val c = input.read()
            if (c < 0) {
                done = true
                return -1
            }
            chunkRemaining--
            if (chunkRemaining == 0L) consumeCrlf()
            return c
        }

        @Throws(IOException::class)
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (chunkRemaining == 0L && !nextChunk()) return -1
            val n = input.read(b, off, minOf(len.toLong(), chunkRemaining).toInt())
            if (n < 0) {
                done = true
                return -1
            }
            chunkRemaining -= n
            if (chunkRemaining == 0L) consumeCrlf()
            return n
        }

        @Throws(IOException::class)
        private fun nextChunk(): Boolean {
            val line = readLine(input) ?: run {
                done = true
                return false
            }
            val semi = line.indexOf(';')
            val hex = if (semi >= 0) line.substring(0, semi) else line
            val size = try {
                hex.trim().toLong(16)
            } catch (e: NumberFormatException) {
                done = true
                return false
            }
            if (size == 0L) {
                // 消费尾部头直到空行
                while (true) {
                    val t = readLine(input) ?: break
                    if (t.isEmpty()) break
                }
                done = true
                return false
            }
            chunkRemaining = size
            return true
        }

        @Throws(IOException::class)
        private fun consumeCrlf() {
            val c1 = input.read()
            val c2 = input.read()
            if (c1 != '\r'.code || c2 != '\n'.code) {
                // 容错：某些实现只有 LF
            }
        }

        companion object {
            @Throws(IOException::class)
            private fun readLine(inputStream: InputStream): String? {
                val bos = ByteArrayOutputStream()
                var c: Int
                while (true) {
                    c = inputStream.read()
                    if (c == -1 || c == '\n'.code) break
                    if (c != '\r'.code) bos.write(c)
                    if (bos.size() > 4096) break
                }
                if (c == -1 && bos.size() == 0) return null
                return bos.toString("UTF-8")
            }
        }
    }

    companion object {
        private const val TAG = "AirplayMirror"
        private const val MAX_PAYLOAD = 16 * 1024 * 1024

        private fun spsToAnnexB(nal: ByteArray): ByteArray {
            val out = ByteArray(nal.size + 4)
            out[0] = 0
            out[1] = 0
            out[2] = 0
            out[3] = 1
            System.arraycopy(nal, 0, out, 4, nal.size)
            return out
        }

        private fun indexOfNextStartCode(d: ByteArray, from: Int): Int {
            for (i in from until d.size - 3) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) return i
                if (i < d.size - 4 && d[i].toInt() == 0 && d[i + 1].toInt() == 0
                    && d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1
                ) return i
            }
            return -1
        }
    }
}
