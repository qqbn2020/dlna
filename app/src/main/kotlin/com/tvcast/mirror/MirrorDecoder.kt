package com.tvcast.mirror

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import com.tvcast.util.TvLog

/**
 * H264 硬解码器：把手机端推来的 Annex-B 帧解码渲染到 Surface。
 * SPS/PPS 通过 MediaFormat csd-0/csd-1 配置，帧数据经阻塞队列送入解码线程。
 */
class MirrorDecoder(surface: Surface, csd0: ByteArray?, csd1: ByteArray?, width: Int, height: Int) {

    private val queue = LinkedBlockingQueue<ByteArray>(180)

    @Volatile
    private var running = true
    private val codec: MediaCodec
    private val worker: Thread

    init {
        codec = MediaCodec.createDecoderByType("video/avc")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        if (csd0 != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        if (csd1 != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
        codec.configure(format, surface, null, 0)
        codec.start()

        worker = Thread({ loop() }, "MirrorDecoder").apply {
            isDaemon = true
            start()
        }
    }

    /** 投喂一帧（队列满时丢弃最旧的帧，保证低延迟）。 */
    fun feed(frame: ByteArray?) {
        if (!running || frame == null || frame.isEmpty()) return
        if (!queue.offer(frame)) {
            queue.poll()
            queue.offer(frame)
        }
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val frame = queue.poll(300, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val bb = codec.getInputBuffer(inIdx)
                        if (bb != null && frame.size <= bb.capacity()) {
                            bb.clear()
                            bb.put(frame)
                            codec.queueInputBuffer(inIdx, 0, frame.size, 0, 0)
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        }
                    }
                }
                // 持续取输出并渲染
                var outIdx = codec.dequeueOutputBuffer(info, 0)
                while (outIdx >= 0) {
                    codec.releaseOutputBuffer(outIdx, true)
                    outIdx = codec.dequeueOutputBuffer(info, 0)
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                TvLog.w(TAG, "解码异常: ${e.message}")
                try {
                    Thread.sleep(50)
                } catch (ie: InterruptedException) {
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            worker.interrupt()
            codec.stop()
        } catch (ignored: Exception) {
        }
        try {
            codec.release()
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TAG = "MirrorDecoder"
    }
}
