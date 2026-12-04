package com.tvcast.mirror;

import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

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
public final class MirrorServer {

    private static final String TAG = "MirrorServer";
    public static final int PORT = 49410;

    public interface Listener {
        /** 收到镜像会话（可拉起 MirrorActivity）。 */
        void onSessionStart(int width, int height);
        void onSessionEnd();
    }

    private static final MirrorServer INSTANCE = new MirrorServer();

    public static MirrorServer get() { return INSTANCE; }

    private MirrorServer() {}

    private volatile Listener listener;
    private volatile MirrorDecoder decoder;
    private volatile SurfaceProvider surfaceProvider;
    private ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile boolean hasSession = false;
    private volatile int width, height;
    private volatile boolean paused = false;
    private volatile byte[] csd0, csd1;
    private Socket currentClient;

    public interface SurfaceProvider {
        android.view.Surface obtainSurface();
    }

    public void setListener(Listener l) { this.listener = l; }
    public void setSurfaceProvider(SurfaceProvider p) { this.surfaceProvider = p; }
    /** 供 AirPlay 镜像等其他会话复用当前渲染面。 */
    public SurfaceProvider getSurfaceProvider() { return surfaceProvider; }

    public boolean hasSession() { return hasSession; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }

    /** 启动监听（幂等）。 */
    public void start() {
        if (!running.compareAndSet(false, true)) return;
        Thread t = new Thread(this::acceptLoop, "MirrorServer");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "镜像服务已启动, 端口 " + PORT);
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(PORT, 8);
        } catch (IOException e) {
            Log.e(TAG, "镜像端口监听失败", e);
            running.set(false);
            return;
        }
        while (running.get()) {
            try {
                Socket s = serverSocket.accept();
                if (currentClient != null && !currentClient.isClosed()) {
                    // 单会话：拒绝新连接（或踢掉旧的，这里直接拒绝）
                    try { s.close(); } catch (IOException ignored) {}
                    continue;
                }
                currentClient = s;
                handleClient(s);
            } catch (IOException e) {
                if (running.get()) Log.w(TAG, "镜像 accept 异常", e);
            }
        }
    }

    private void handleClient(Socket socket) {
        hasSession = true;
        paused = false;
        csd0 = null;
        csd1 = null;
        Log.i(TAG, "镜像客户端接入: " + socket.getRemoteSocketAddress());
        try {
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(socket.getInputStream());

            // 1. 文本头: MIRROR {...}
            String header = readLine(in);
            if (header == null || !header.startsWith("MIRROR")) {
                throw new IOException("协议头错误: " + header);
            }
            width = 1080;
            height = 1920;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"w\"\\s*:\\s*(\\d+)").matcher(header);
            if (m.find()) width = Integer.parseInt(m.group(1));
            m = java.util.regex.Pattern.compile("\"h\"\\s*:\\s*(\\d+)").matcher(header);
            if (m.find()) height = Integer.parseInt(m.group(1));
            Log.i(TAG, "镜像会话: " + width + "x" + height);

            if (listener != null) {
                try { listener.onSessionStart(width, height); } catch (Exception ignored) {}
            }
            // 尝试立即绑定 Surface（MirrorActivity 已在前台时）
            tryAttachSurface();

            // 2. 帧循环
            while (running.get()) {
                int len = in.readInt();
                if (len == 0) break;
                boolean config = len < 0;
                int size = len & 0x7FFFFFFF;
                if (size <= 0 || size > 4 * 1024 * 1024) break;
                byte[] data = new byte[size];
                in.readFully(data);

                if (!config && size > 1 && data[0] == '{') {
                    // JSON 命令帧
                    String cmd = new String(data);
                    if (cmd.contains("\"pause\"")) {
                        paused = true;
                        Log.d(TAG, "镜像暂停");
                    } else if (cmd.contains("\"resume\"")) {
                        paused = false;
                        Log.d(TAG, "镜像恢复");
                    } else if (cmd.contains("\"stop\"")) {
                        break;
                    }
                    continue;
                }

                if (config) {
                    // 编码器配置帧（SPS / PPS）
                    if (csd0 == null) csd0 = data;
                    else if (csd1 == null) csd1 = data;
                    continue;
                }

                MirrorDecoder dec = decoder;
                if (paused || dec == null) continue; // 暂停/无渲染面时丢帧
                dec.feed(data);
            }
        } catch (EOFException | IOException e) {
            Log.i(TAG, "镜像连接结束: " + e.getMessage());
        } finally {
            hasSession = false;
            stopDecoder();
            try { socket.close(); } catch (IOException ignored) {}
            if (currentClient == socket) currentClient = null;
            if (listener != null) {
                try { listener.onSessionEnd(); } catch (Exception ignored) {}
            }
        }
    }

    private static String readLine(DataInputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** MirrorActivity 有可用 Surface 时创建解码器（用会话起始的 SPS/PPS 初始化）。 */
    public void tryAttachSurface() {
        SurfaceProvider p = surfaceProvider;
        if (p == null || decoder != null) return;
        android.view.Surface surface = p.obtainSurface();
        if (surface == null || !surface.isValid()) return;
        try {
            decoder = new MirrorDecoder(surface, csd0, csd1, width, height);
            Log.i(TAG, "镜像解码器已创建");
        } catch (Exception e) {
            Log.e(TAG, "解码器创建失败", e);
            decoder = null;
        }
    }

    public void detachSurface() {
        stopDecoder();
    }

    private void stopDecoder() {
        MirrorDecoder dec = decoder;
        decoder = null;
        if (dec != null) dec.stop();
    }

    /** 本地主动断开（MirrorActivity 的"断开"按钮）。 */
    public void stopSession() {
        Socket s = currentClient;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    public void shutdown() {
        running.set(false);
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        stopDecoder();
        try {
            if (currentClient != null) currentClient.close();
        } catch (IOException ignored) {}
    }
}
