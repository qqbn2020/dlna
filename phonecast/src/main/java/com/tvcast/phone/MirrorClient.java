package com.tvcast.phone;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.util.Log;
import android.view.Surface;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * 手机端镜像推流客户端：
 *  MediaProjection 录屏 → H264 编码（MediaCodec Surface 输入）→ TCP 长连接推流到电视。
 *  协议与 TV 端 MirrorServer 对应：
 *   - 首行文本头 MIRROR {"w":..,"h":..}
 *   - 帧前缀 4 字节长度（最高位=1 表示编码器配置帧 SPS/PPS）
 *   - JSON 命令帧 {"cmd":"pause"/"resume"/"stop"}
 */
public final class MirrorClient {

    private static final String TAG = "MirrorClient";
    public static final int PORT = 49410;

    public interface Listener {
        void onConnected();
        void onError(String message);
        void onDisconnected();
    }

    private final String host;
    private final MediaProjection projection;
    private final int width, height, dpi;
    private final Listener listener;

    private Socket socket;
    private DataOutputStream out;
    private MediaCodec encoder;
    private Surface encoderInput;
    private android.hardware.display.VirtualDisplay virtualDisplay;
    private Thread workThread;
    private volatile boolean running = false;

    public MirrorClient(String host, MediaProjection projection, int width, int height, int dpi, Listener listener) {
        this.host = host;
        this.projection = projection;
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.listener = listener;
    }

    public void start() {
        running = true;
        workThread = new Thread(this::run, "MirrorClient");
        workThread.start();
    }

    private void run() {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, PORT), 8000);
            socket.setTcpNoDelay(true);
            out = new DataOutputStream(socket.getOutputStream());

            // 1. 文本头
            String header = "MIRROR {\"w\":" + width + ",\"h\":" + height + "}\n";
            out.write(header.getBytes("UTF-8"));
            out.flush();

            // 2. 编码器（Surface 输入）
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo_CodecCapabilities.COLOR_FormatSurface());
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderInput = encoder.createInputSurface();
            encoder.start();

            // 3. VirtualDisplay 把屏幕内容喂给编码器
            virtualDisplay = projection.createVirtualDisplay(
                    "tvcast_mirror", width, height, dpi,
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    encoderInput, null, null);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    stop();
                }
            }, null);

            if (listener != null) listener.onConnected();

            // 4. 编码输出循环
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long startNs = System.nanoTime();
            while (running) {
                int idx = encoder.dequeueOutputBuffer(info, 20_000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.d(TAG, "编码器输出格式: " + encoder.getOutputFormat());
                } else if (idx >= 0) {
                    ByteBuffer ob = encoder.getOutputBuffer(idx);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        byte[] frame = new byte[info.size];
                        ob.get(frame);
                        boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        writeFrame(frame, config);
                    }
                    encoder.releaseOutputBuffer(idx, false);
                }
                // 保持帧率节奏（编码器自身由屏幕刷新驱动，这里只做轻量保护）
                if (System.nanoTime() - startNs > 4L * 60 * 60 * 1_000_000_000L) break; // 4h 自动重连保护
            }
        } catch (Exception e) {
            Log.e(TAG, "推流异常", e);
            if (running && listener != null) listener.onError(e.getMessage());
        } finally {
            cleanup();
            if (listener != null) listener.onDisconnected();
        }
    }

    private void writeFrame(byte[] data, boolean config) throws IOException {
        out.writeInt(config ? (data.length | 0x80000000) : data.length);
        out.write(data);
        if (config || data.length > 512 * 1024) out.flush();
    }

    // ---------------- 控制命令 ----------------

    public void pause() { sendCommand("pause"); }
    public void resume() { sendCommand("resume"); }

    private void sendCommand(String cmd) {
        Thread t = new Thread(() -> {
            try {
                byte[] json = ("{\"cmd\":\"" + cmd + "\"}").getBytes("UTF-8");
                out.writeInt(json.length);
                out.write(json);
                out.flush();
            } catch (Exception ignored) {}
        }, "MirrorCmd");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        // 发送停止命令并断开
        sendCommand("stop");
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {}
    }

    private void cleanup() {
        running = false;
        try {
            if (virtualDisplay != null) virtualDisplay.release();
        } catch (Exception ignored) {}
        try {
            if (encoderInput != null) encoderInput.release();
        } catch (Exception ignored) {}
        try {
            if (encoder != null) { encoder.stop(); encoder.release(); }
        } catch (Exception ignored) {}
        try {
            if (projection != null) projection.stop();
        } catch (Exception ignored) {}
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {}
        encoder = null;
        virtualDisplay = null;
        socket = null;
    }

    /** 兼容写法：隔离 MediaCodecInfo 引用，避免个别设备上的初始化问题。 */
    private static final class MediaCodecInfo_CodecCapabilities {
        static int COLOR_FormatSurface() {
            return android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
        }
    }
}
