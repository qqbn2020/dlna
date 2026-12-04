package com.tvcast.miracast;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.util.Log;

import com.tvcast.mirror.MirrorDecoder;
import com.tvcast.mirror.MirrorServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Miracast / Wi-Fi Display Sink（实验性，多数电视需要 root/系统签名）：
 *  - RTSP (TCP 7236)：M1 OPTIONS / M3 GET_PARAMETER / M4 SET_PARAMETER / M5 route / M6 SETUP / M7 PLAY / TEARDOWN
 *  - RTP (UDP)：接收 MPEG2-TS → TsDemuxer 提取 H264 → MediaCodec 解码渲染
 *  - 尝试通过 WifiP2pManager 广播 WFD IE（未 root 设备上通常失败，此时源端无法发现本机，
 *    但协议栈保留：可用于 rooted ROM 或调试工具直连）
 */
public final class MiracastServer {

    private static final String TAG = "MiracastServer";
    public static final int RTSP_PORT = 7236;
    public static final int RTP_PORT = 1028;

    private final Context context;
    private ServerSocket rtspSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = false;

    // 会话状态
    private volatile DatagramSocket rtpSocket;
    private volatile Thread rtpThread;
    private volatile TsDemuxer demuxer;
    private volatile MirrorDecoder decoder;
    private volatile int rtpPort = RTP_PORT;
    private volatile int width = 1920, height = 1080;

    public MiracastServer(Context context) {
        this.context = context.getApplicationContext();
    }

    public void start() {
        if (running) return;
        running = true;
        pool.execute(() -> {
            try {
                rtspSocket = new ServerSocket(RTSP_PORT, 8);
                Log.i(TAG, "Miracast RTSP 已监听: " + RTSP_PORT);
                advertiseWfd();
                while (running) {
                    Socket s = rtspSocket.accept();
                    final Socket sock = s;
                    pool.execute(() -> handleRtsp(sock));
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "Miracast RTSP 异常", e);
            }
        });
    }

    /** 尝试广播 WFD IE + 建立 P2P 组（未 root 大概率失败，仅日志提示）。 */
    private void advertiseWfd() {
        try {
            android.net.wifi.p2p.WifiP2pManager mgr =
                    (android.net.wifi.p2p.WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
            if (mgr == null) {
                Log.w(TAG, "设备不支持 Wi-Fi Direct，Miracast 源端无法发现本机");
                return;
            }
            Object channel = mgr.initialize(context, context.getMainLooper(), null);
            // 反射构造 WifiP2pWfdInfo（hidden API）
            Class<?> wfdInfoCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo");
            Object wfd = wfdInfoCls.getDeclaredConstructor().newInstance();
            wfdInfoCls.getMethod("setWfdEnabled", boolean.class).invoke(wfd, true);
            wfdInfoCls.getMethod("setDeviceType", int.class).invoke(wfd, 1); // 1 = WFD Sink
            wfdInfoCls.getMethod("setSessionAvailable", boolean.class).invoke(wfd, true);
            wfdInfoCls.getMethod("setControlPort", int.class).invoke(wfd, RTSP_PORT);
            try {
                wfdInfoCls.getMethod("setMaxThroughput", int.class).invoke(wfd, 50);
            } catch (Exception ignored) {}
            try {
                mgr.getClass().getMethod("setWfdInfo",
                        android.net.wifi.p2p.WifiP2pManager.Channel.class, wfdInfoCls,
                        android.net.wifi.p2p.WifiP2pManager.ActionListener.class)
                        .invoke(mgr, channel, wfd, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                            @Override public void onSuccess() { Log.i(TAG, "WFD IE 广播成功"); }
                            @Override public void onFailure(int reason) { Log.w(TAG, "WFD IE 广播失败 reason=" + reason + "（需要 root/系统权限）"); }
                        });
            } catch (Exception e) {
                Log.w(TAG, "setWfdInfo 反射调用失败（非系统应用无法广播 WFD IE）");
            }
            // 建立持久 P2P 组以接受源端连接
            try {
                mgr.createGroup((android.net.wifi.p2p.WifiP2pManager.Channel) channel,
                        new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                            @Override public void onSuccess() { Log.i(TAG, "P2P 组已创建"); }
                            @Override public void onFailure(int reason) { Log.w(TAG, "P2P 组创建失败 reason=" + reason); }
                        });
            } catch (Exception e) {
                Log.w(TAG, "createGroup 调用失败", e);
            }
        } catch (Throwable t) {
            Log.w(TAG, "WFD 初始化失败", t);
        }
    }

    // ---------------- RTSP ----------------

    private void handleRtsp(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            while (running) {
                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) break;
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) break;
                String method = parts[0].toUpperCase(Locale.US);
                String uri = parts[1];

                Map<String, String> headers = new HashMap<>();
                String line;
                int contentLength = 0;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int idx = line.indexOf(':');
                    if (idx > 0) {
                        String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                        String v = line.substring(idx + 1).trim();
                        headers.put(k, v);
                        if ("content-length".equals(k)) {
                            try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                        }
                    }
                }
                byte[] body = new byte[Math.max(0, Math.min(contentLength, 65536))];
                int read = 0;
                while (read < body.length) {
                    int r = in.read(body, read, body.length - read);
                    if (r < 0) break;
                    read += r;
                }

                String cseq = headers.getOrDefault("cseq", "1");
                boolean keepGoing = dispatch(method, uri, cseq, new String(body, StandardCharsets.UTF_8),
                        headers.getOrDefault("transport", ""), out);
                out.flush();
                if (!keepGoing) break;
            }
        } catch (IOException e) {
            Log.i(TAG, "RTSP 连接结束: " + e.getMessage());
        } finally {
            stopSession();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /** 返回 false 表示会话结束（TEARDOWN）。 */
    private boolean dispatch(String method, String uri, String cseq, String body,
                             String transportHeader, OutputStream out) throws IOException {
        Log.d(TAG, "WFD " + method + " " + uri);

        switch (method) {
            case "OPTIONS": {
                respond(out, cseq, "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN");
                return true;
            }
            case "GET_PARAMETER": {
                // M3：能力协商
                StringBuilder sb = new StringBuilder();
                sb.append("wfd_video_formats: 00 00 03 10 00000002 00000000 00000000 00002f2f\r\n");
                sb.append("wfd_audio_codecs: LPCM 00000002 00\r\n");
                sb.append("wfd_client_rtp_ports: RTP/AVP/UDP;unicast;").append(RTP_PORT).append(" 0 mode=play\r\n");
                sb.append("wfd_uibc_capability: none\r\n");
                sb.append("wfd_content_protection: none\r\n");
                byte[] b = sb.toString().getBytes(StandardCharsets.UTF_8);
                out.write(("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n"
                        + "Content-Type: text/parameters\r\nContent-Length: " + b.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(b);
                return true;
            }
            case "SET_PARAMETER": {
                // M4/M5：解析源端声明的 RTP 端口、分辨率等
                parseClientRtpPorts(body);
                respond(out, cseq, "");
                return true;
            }
            case "SETUP": {
                // M6：Transport 头里的 client_port 即双方约定端口
                parseClientRtpPorts(transportHeader);
                respond(out, cseq, "Session: 1\r\nTransport: RTP/AVP/UDP;unicast;client_port="
                        + rtpPort + ";server_port=" + rtpPort);
                return true;
            }
            case "PLAY": {
                respond(out, cseq, "");
                startRtpSession();
                return true;
            }
            case "PAUSE": {
                respond(out, cseq, "");
                paused = true;
                return true;
            }
            case "TEARDOWN": {
                respond(out, cseq, "");
                stopSession();
                return false;
            }
            default: {
                respond(out, cseq, "");
                return true;
            }
        }
    }

    private volatile boolean paused = false;

    private void parseClientRtpPorts(String body) {
        // 源端在 wfd_client_rtp_ports 里声明 sink 应使用的 RTP 端口
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("client_port\\s*=\\s*(\\d+)").matcher(body);
        if (m.find()) {
            try { rtpPort = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        // 源端声明的视频分辨率（wfd_video_formats 选定值），粗略解析 cbm40 参数
        java.util.regex.Matcher vm = java.util.regex.Pattern
                .compile("wfd_video_formats:\\s*([\\w ]+)").matcher(body);
        if (vm.find()) {
            Log.d(TAG, "源端视频格式: " + vm.group(1));
        }
    }

    private static void respond(OutputStream out, String cseq, String extraHeaders) throws IOException {
        String head = "RTSP/1.0 200 OK\r\n"
                + "CSeq: " + cseq + "\r\n"
                + (extraHeaders == null || extraHeaders.isEmpty() ? "" : extraHeaders + "\r\n")
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------- RTP / 解码 ----------------

    private void startRtpSession() {
        stopSession();
        paused = false;
        width = 1920;
        height = 1080;
        notifySessionStart();

        rtpThread = new Thread(() -> {
            try {
                rtpSocket = new DatagramSocket(null);
                rtpSocket.setReuseAddress(true);
                rtpSocket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), rtpPort));
                Log.i(TAG, "RTP 接收已启动, 端口 " + rtpPort);

                demuxer = new TsDemuxer(this::onFrame);
                byte[] buf = new byte[65536];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (running && rtpSocket != null && !rtpSocket.isClosed()) {
                    rtpSocket.receive(pkt);
                    // RTP 头：12 字节固定 + CSRC
                    if (pkt.getLength() <= 12) continue;
                    int cc = buf[0] & 0x0F;
                    boolean ext = (buf[0] & 0x10) != 0;
                    int off = 12 + cc * 4;
                    if (ext && pkt.getLength() > off + 4) {
                        int extLen = ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
                        off += 4 + extLen * 4;
                    }
                    if (off < pkt.getLength()) {
                        demuxer.feed(buf, off, pkt.getLength() - off);
                    }
                }
            } catch (Exception e) {
                Log.i(TAG, "RTP 接收结束: " + e.getMessage());
            } finally {
                stopDecoder();
            }
        }, "MiracastRtp");
        rtpThread.setDaemon(true);
        rtpThread.start();
    }

    private void onFrame(byte[] annexb) {
        if (paused) return;
        // 从 SPS 解析分辨率
        if (annexb.length > 5 && annexb[3] == 1) {
            int type = annexb[4] & 0x1F;
            if (type == 7) {
                int[] dim = com.tvcast.airplay.SpsParser.parse(
                        java.util.Arrays.copyOfRange(annexb, 4, annexb.length));
                if (dim != null && (dim[0] != width || dim[1] != height)) {
                    width = dim[0];
                    height = dim[1];
                    Log.i(TAG, "Miracast 分辨率: " + width + "x" + height);
                    stopDecoder(); // 用新 SPS 重建解码器
                }
            }
        }
        MirrorDecoder dec = decoder;
        if (dec == null) {
            tryAttachSurface();
            dec = decoder;
        }
        if (dec != null) dec.feed(annexb);
    }

    private void notifySessionStart() {
        try {
            Intent intent = new Intent(context, com.tvcast.mirror.MirrorActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "拉起镜像页失败", e);
        }
    }

    private void tryAttachSurface() {
        MirrorServer.SurfaceProvider p = MirrorServer.get().getSurfaceProvider();
        if (p == null) return;
        android.view.Surface surface = p.obtainSurface();
        if (surface == null || !surface.isValid()) return;
        try {
            // 无 SPS/PPS 时先按默认 1080p 配置（SPS 到来会重建）
            decoder = new MirrorDecoder(surface, null, null, width, height);
            Log.i(TAG, "Miracast 解码器已创建");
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

    public void stopSession() {
        Thread t = rtpThread;
        rtpThread = null;
        DatagramSocket s = rtpSocket;
        rtpSocket = null;
        if (s != null) s.close();
        stopDecoder();
        if (t != null) t.interrupt();
    }

    public void shutdown() {
        running = false;
        stopSession();
        try {
            if (rtspSocket != null) rtspSocket.close();
        } catch (IOException ignored) {}
        pool.shutdownNow();
        Log.i(TAG, "Miracast 服务已停止");
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
            if (bos.size() > 8192) break;
        }
        if (c == -1 && bos.size() == 0) return null;
        return bos.toString("UTF-8");
    }
}
