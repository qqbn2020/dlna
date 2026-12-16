package com.tvcast.phone

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.view.Surface
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import com.tvcast.phone.util.TvLog

/**
 * 手机端镜像推流客户端：
 *  MediaProjection 录屏 → H264 编码（MediaCodec Surface 输入）→ TCP 长连接推流到电视。
 *  协议与 TV 端 MirrorServer 对应：
 *   - 首行文本头 MIRROR {"w":..,"h":..}
 *   - 帧前缀 4 字节长度（最高位=1 表示编码器配置帧 SPS/PPS）
 *   - JSON 命令帧 {"cmd":"pause"/"resume"/"stop"}
 */
class MirrorClient(
    private val host: String,
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val dpi: Int,
    private val listener: Listener?
) {

    interface Listener {
        fun onConnected()
        fun onError(message: String?)
        fun onDisconnected()
    }

    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var encoder: MediaCodec? = null
    private var encoderInput: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var workThread: Thread? = null

    @Volatile
    private var running = false

    fun start() {
        running = true
        val thread = Thread({ runClient() }, "MirrorClient")
        workThread = thread
        thread.start()
    }

    private fun runClient() {
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, PORT), 8000)
            s.tcpNoDelay = true
            socket = s
            val stream = DataOutputStream(s.getOutputStream())
            out = stream

            // 1. 文本头
            val header = "MIRROR {\"w\":$width,\"h\":$height}\n"
            stream.write(header.toByteArray(Charsets.UTF_8))
            stream.flush()

            // 2. 编码器（Surface 输入）
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = codec
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormatSurface())
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = codec.createInputSurface()
            encoderInput = inputSurface
            codec.start()

            // 3. VirtualDisplay 把屏幕内容喂给编码器
            val vd = projection.createVirtualDisplay(
                "tvcast_mirror", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null
            )
            virtualDisplay = vd
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stop()
                }
            }, null)

            listener?.onConnected()

            // 4. 编码输出循环
            val info = MediaCodec.BufferInfo()
            val startNs = System.nanoTime()
            while (running) {
                val idx = codec.dequeueOutputBuffer(info, 20_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    TvLog.d(TAG, "编码器输出格式: ${codec.outputFormat}")
                } else if (idx >= 0) {
                    val ob: ByteBuffer? = codec.getOutputBuffer(idx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val frame = ByteArray(info.size)
                        ob.get(frame)
                        val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        writeFrame(frame, config)
                    }
                    codec.releaseOutputBuffer(idx, false)
                }
                // 保持帧率节奏（编码器自身由屏幕刷新驱动，这里只做轻量保护）
                if (System.nanoTime() - startNs > 4L * 60 * 60 * 1_000_000_000L) break // 4h 自动重连保护
            }
        } catch (e: Exception) {
            TvLog.e(TAG, "推流异常", e)
            if (running) listener?.onError(e.message)
        } finally {
            cleanup()
            listener?.onDisconnected()
        }
    }

    @Throws(IOException::class)
    private fun writeFrame(data: ByteArray, config: Boolean) {
        val stream = out ?: return
        stream.writeInt(if (config) (data.size or 0x80000000.toInt()) else data.size)
        stream.write(data)
        if (config || data.size > 512 * 1024) stream.flush()
    }

    // ---------------- 控制命令 ----------------

    fun pause() {
        sendCommand("pause")
    }

    fun resume() {
        sendCommand("resume")
    }

    private fun sendCommand(cmd: String) {
        val t = Thread({
            try {
                val json = ("{\"cmd\":\"" + cmd + "\"}").toByteArray(Charsets.UTF_8)
                out?.let {
                    it.writeInt(json.size)
                    it.write(json)
                    it.flush()
                }
            } catch (ignored: Exception) {
            }
        }, "MirrorCmd")
        t.isDaemon = true
        t.start()
    }

    fun stop() {
        running = false
        // 发送停止命令并断开
        sendCommand("stop")
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun cleanup() {
        running = false
        try {
            virtualDisplay?.release()
        } catch (ignored: Exception) {
        }
        try {
            encoderInput?.release()
        } catch (ignored: Exception) {
        }
        try {
            encoder?.let {
                it.stop()
                it.release()
            }
        } catch (ignored: Exception) {
        }
        try {
            projection.stop()
        } catch (ignored: Exception) {
        }
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
        encoder = null
        virtualDisplay = null
        socket = null
    }

    companion object {
        private const val TAG = "MirrorClient"
        const val PORT = 49410

        /** 兼容写法：隔离 MediaCodecInfo 引用，避免个别设备上的初始化问题。 */
        private fun colorFormatSurface(): Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    }
}
