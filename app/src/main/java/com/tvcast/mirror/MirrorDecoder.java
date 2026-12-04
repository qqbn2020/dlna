package com.tvcast.mirror;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * H264 硬解码器：把手机端推来的 Annex-B 帧解码渲染到 Surface。
 * SPS/PPS 通过 MediaFormat csd-0/csd-1 配置，帧数据经阻塞队列送入解码线程。
 */
public final class MirrorDecoder {

    private static final String TAG = "MirrorDecoder";

    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(180);
    private volatile boolean running = true;
    private final MediaCodec codec;
    private final Thread worker;

    public MirrorDecoder(Surface surface, byte[] csd0, byte[] csd1, int width, int height) throws Exception {
        codec = MediaCodec.createDecoderByType("video/avc");
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        if (csd0 != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
        if (csd1 != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
        codec.configure(format, surface, null, 0);
        codec.start();

        worker = new Thread(this::loop, "MirrorDecoder");
        worker.setDaemon(true);
        worker.start();
    }

    /** 投喂一帧（队列满时丢弃最旧的帧，保证低延迟）。 */
    public void feed(byte[] frame) {
        if (!running || frame == null || frame.length == 0) return;
        if (!queue.offer(frame)) {
            queue.poll();
            queue.offer(frame);
        }
    }

    private void loop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                byte[] frame = queue.poll(300, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer bb = codec.getInputBuffer(inIdx);
                        if (bb != null && frame.length <= bb.capacity()) {
                            bb.clear();
                            bb.put(frame);
                            codec.queueInputBuffer(inIdx, 0, frame.length, 0, 0);
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                        }
                    }
                }
                // 持续取输出并渲染
                int outIdx = codec.dequeueOutputBuffer(info, 0);
                while (outIdx >= 0) {
                    codec.releaseOutputBuffer(outIdx, true);
                    outIdx = codec.dequeueOutputBuffer(info, 0);
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Log.w(TAG, "解码异常: " + e.getMessage());
                try { Thread.sleep(50); } catch (InterruptedException ie) { break; }
            }
        }
    }

    public void stop() {
        running = false;
        try {
            worker.interrupt();
            codec.stop();
        } catch (Exception ignored) {}
        try {
            codec.release();
        } catch (Exception ignored) {}
    }
}
