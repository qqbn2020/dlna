package com.tvcast.airplay;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.tvcast.mirror.MirrorDecoder;
import com.tvcast.mirror.MirrorServer;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * AirPlay 屏幕镜像流接收（实验性）：
 *  - 处理 POST /stream 的 chunked 二进制流
 *  - 消息格式：8 字节大端长度 + 载荷；载荷内子包：
 *      0x00000080 = SPS/PPS 参数包（内含 "h264" 标记）
 *      0x00000000 = 未加密 H264 NAL 帧
 *      0x00000002 = FairPlay 加密帧（无法解密，丢弃）
 *  - 解码渲染复用 MirrorDecoder + MirrorActivity（Surface 由 MirrorServer 的 provider 提供）
 */
public final class AirplayMirror {

    private static final String TAG = "AirplayMirror";
    private static final int MAX_PAYLOAD = 16 * 1024 * 1024;

    private final Context context;
    private volatile MirrorDecoder decoder;
    private volatile boolean paused = false;
    private volatile int width = 1280, height = 720;
    private volatile byte[] csd0, csd1;

    public AirplayMirror(Context context) {
        this.context = context.getApplicationContext();
    }

    /** /stream 会话入口（在连接线程上运行，直到流结束）。 */
    public void startSession(InputStream rawIn, OutputStream out) {
        Log.i(TAG, "AirPlay 镜像会话开始");
        try {
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: 0\r\n\r\n").getBytes("UTF-8"));
            out.flush();

            DataInputStream in = new DataInputStream(new DechunkInputStream(rawIn));
            notifySessionStart();

            while (!Thread.currentThread().isInterrupted()) {
                long size = in.readLong();
                if (size <= 0 || size > MAX_PAYLOAD) {
                    Log.i(TAG, "镜像流结束（size=" + size + "）");
                    break;
                }
                byte[] payload = new byte[(int) size];
                in.readFully(payload);
                parsePayload(payload);
            }
        } catch (IOException e) {
            Log.i(TAG, "镜像流断开: " + e.getMessage());
        } finally {
            stopDecoder();
            Log.i(TAG, "AirPlay 镜像会话结束");
        }
    }

    private void parsePayload(byte[] payload) {
        try {
            ByteBuffer bb = ByteBuffer.wrap(payload);
            int header = bb.getInt();
            if (header == 0x00000080) {
                // SPS/PPS 参数包
                int paramSize = bb.getInt();
                byte[] param = new byte[paramSize];
                bb.get(param);
                int payloadSize = bb.getInt();
                // param 以 ASCII "h264" 标记开头
                if (paramSize > 4) {
                    handleSpsPps(Arrays.copyOfRange(param, 4, paramSize));
                }
                if (payloadSize > 0) {
                    byte[] frame = new byte[payloadSize];
                    bb.get(frame);
                    feedFrame(frame);
                }
            } else if (header == 0x00000000) {
                int payloadSize = bb.getInt();
                bb.getInt(); // payload index
                if (payloadSize > 0) {
                    byte[] frame = new byte[payloadSize];
                    bb.get(frame);
                    feedFrame(frame);
                }
            } else if (header == 0x00000002) {
                Log.w(TAG, "收到 FairPlay 加密视频帧（本实验版无法解密，已丢弃）");
            } else {
                Log.d(TAG, "未知镜像子包 header=0x" + Integer.toHexString(header) + "，跳过");
            }
        } catch (Exception e) {
            Log.w(TAG, "镜像载荷解析异常", e);
        }
    }

    private void handleSpsPps(byte[] spspps) {
        // spspps 为带起始码的 NAL 序列，拆出 SPS(7) / PPS(8)
        int i = 0;
        byte[] curSps = null, curPps = null;
        while (i < spspps.length - 4) {
            int scLen = 0;
            if (spspps[i] == 0 && spspps[i + 1] == 0 && spspps[i + 2] == 1) scLen = 3;
            else if (spspps[i] == 0 && spspps[i + 1] == 0 && spspps[i + 2] == 0 && spspps[i + 3] == 1) scLen = 4;
            else { i++; continue; }
            int start = i + scLen;
            int next = indexOfNextStartCode(spspps, start);
            byte[] nal = Arrays.copyOfRange(spspps, start, next < 0 ? spspps.length : next);
            if (nal.length > 1) {
                int type = nal[0] & 0x1F;
                if (type == 7) curSps = spsToAnnexB(nal);
                else if (type == 8) curPps = spsToAnnexB(nal);
            }
            i = start;
        }
        if (curSps != null) csd0 = curSps;
        if (curPps != null) csd1 = curPps;
        if (curSps != null) {
            int[] dim = SpsParser.parse(curSps);
            if (dim != null && (dim[0] != width || dim[1] != height)) {
                width = dim[0];
                height = dim[1];
                Log.i(TAG, "镜像分辨率: " + width + "x" + height);
                // 通知宽高比更新（MirrorActivity 会调整 SurfaceView 比例）
                notifySessionStart();
            }
        }
        // 分辨率/参数更新后重建解码器
        tryAttachSurface(true);
    }

    private static byte[] spsToAnnexB(byte[] nal) {
        byte[] out = new byte[nal.length + 4];
        out[0] = out[1] = out[2] = 0;
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    private static int indexOfNextStartCode(byte[] d, int from) {
        for (int i = from; i < d.length - 3; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
            if (i < d.length - 4 && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return i;
        }
        return -1;
    }

    private void feedFrame(byte[] frame) {
        MirrorDecoder dec = decoder;
        if (paused || dec == null) return;
        dec.feed(frame);
    }

    private void notifySessionStart() {
        try {
            Intent intent = new Intent(context, com.tvcast.mirror.MirrorActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "拉起镜像页失败（Android 10+ 可能需悬浮窗权限）", e);
        }
    }

    /** 等待 Surface 并创建/重建解码器。 */
    private void tryAttachSurface(boolean forceRebuild) {
        MirrorServer.SurfaceProvider p = MirrorServer.get().getSurfaceProvider();
        if (p == null) return;
        if (forceRebuild) stopDecoder();
        if (decoder != null) return;
        android.view.Surface surface = p.obtainSurface();
        if (surface == null || !surface.isValid()) return;
        try {
            decoder = new MirrorDecoder(surface, csd0, csd1, width, height);
            Log.i(TAG, "AirPlay 镜像解码器已创建 " + width + "x" + height);
        } catch (Exception e) {
            Log.e(TAG, "解码器创建失败", e);
            decoder = null;
        }
    }

    private void stopDecoder() {
        MirrorDecoder dec = decoder;
        decoder = null;
        if (dec != null) dec.stop();
    }

    // ---------------- chunked transfer 解码 ----------------

    /** RFC 7230 chunked 编码解包流。 */
    static final class DechunkInputStream extends InputStream {

        private final InputStream in;
        private long chunkRemaining = 0;
        private boolean done = false;

        DechunkInputStream(InputStream in) { this.in = in; }

        @Override
        public int read() throws IOException {
            if (done) return -1;
            if (chunkRemaining == 0 && !nextChunk()) return -1;
            int c = in.read();
            if (c < 0) { done = true; return -1; }
            chunkRemaining--;
            if (chunkRemaining == 0) consumeCrlf();
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done) return -1;
            if (chunkRemaining == 0 && !nextChunk()) return -1;
            int n = in.read(b, off, (int) Math.min(len, chunkRemaining));
            if (n < 0) { done = true; return -1; }
            chunkRemaining -= n;
            if (chunkRemaining == 0) consumeCrlf();
            return n;
        }

        private boolean nextChunk() throws IOException {
            String line = readLine(in);
            if (line == null) { done = true; return false; }
            int semi = line.indexOf(';');
            String hex = semi >= 0 ? line.substring(0, semi) : line;
            long size;
            try {
                size = Long.parseLong(hex.trim(), 16);
            } catch (NumberFormatException e) {
                done = true;
                return false;
            }
            if (size == 0) {
                // 消费尾部头直到空行
                String t;
                while ((t = readLine(in)) != null && !t.isEmpty()) { }
                done = true;
                return false;
            }
            chunkRemaining = size;
            return true;
        }

        private void consumeCrlf() throws IOException {
            int c1 = in.read(), c2 = in.read();
            if (c1 != '\r' || c2 != '\n') {
                // 容错：某些实现只有 LF
            }
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') break;
                if (c != '\r') bos.write(c);
                if (bos.size() > 4096) break;
            }
            if (c == -1 && bos.size() == 0) return null;
            return bos.toString("UTF-8");
        }
    }
}
