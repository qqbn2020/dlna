package com.tvcast.airplay;

import android.content.Context;
import android.util.Log;

import com.tvcast.player.PlayerManager;
import com.tvcast.util.Bplist;
import com.tvcast.util.NetworkUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;

/**
 * AirPlay 基础接收（实验性）：
 *  - mDNS 广播 _airplay._tcp.local.，让 iPhone 的"隔空播放"菜单能看到本机
 *  - 处理 POST /play（视频 URL 推送，解析二进制/文本 plist）、/stop、/rate（暂停/恢复）、/scrub（进度）
 *  - 屏幕镜像（实验性）：pair-setup/pair-verify 配对 + /stream 二进制流解码，见 AirplayMirror/AirplayPairing
 */
public final class AirplayServer {

    private static final String TAG = "AirplayServer";
    public static final int PORT = 7000;

    private final Context context;
    private ServerSocket serverSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = false;
    private JmDNS jmdns;
    private String serviceName = "TVCast";
    private final AirplayPairing pairing = new AirplayPairing();
    private final AirplayMirror mirror;

    public AirplayServer(Context context) {
        this.context = context.getApplicationContext();
        this.mirror = new AirplayMirror(this.context);
    }

    public void start() throws IOException {
        if (running) return;
        InetAddress ip = NetworkUtil.getLocalIp();
        if (ip == null) throw new IOException("无局域网 IP");

        serverSocket = new ServerSocket(PORT, 16);
        running = true;

        serviceName = "TVCast-" + android.os.Build.MODEL;
        try {
            jmdns = JmDNS.create(ip, "tvcast");
            Map<String, String> txt = new HashMap<>();
            txt.put("deviceid", macAddress());
            // 含镜像位（bit14=0x4000 等）：完整特性掩码，实验性镜像依赖对端兼容
            txt.put("features", "0x5A7FFFF7");
            txt.put("model", "AppleTV3,2");
            txt.put("srcvers", "220.68");
            txt.put("pi", UUID.randomUUID().toString());
            txt.put("protocols", "1");
            txt.put("flags", "0x4");
            ServiceInfo info = ServiceInfo.create("_airplay._tcp.local.", serviceName, PORT, 0, 0, txt);
            jmdns.registerService(info);
            Log.i(TAG, "AirPlay 服务已广播: " + serviceName);
        } catch (Exception e) {
            Log.w(TAG, "mDNS 广播失败（AirPlay 可能搜不到，但 DLNA/网页推屏不受影响）", e);
        }

        pool.execute(this::acceptLoop);
        Log.i(TAG, "AirPlay HTTP 已启动, 端口 " + PORT);
    }

    private static String macAddress() {
        try {
            java.net.NetworkInterface ni = java.net.NetworkInterface.getByInetAddress(NetworkUtil.getLocalIp());
            if (ni != null && ni.getHardwareAddress() != null) {
                StringBuilder sb = new StringBuilder();
                for (byte b : ni.getHardwareAddress()) sb.append(String.format("%02X", b));
                return sb.toString();
            }
        } catch (Exception ignored) {}
        return "AA:BB:CC:DD:EE:FF";
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                if (running) Log.w(TAG, "AirPlay accept 异常", e);
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(15000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String path = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            int contentLength = 0;
            boolean chunked = false;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                    String v = line.substring(idx + 1).trim();
                    headers.put(k, v);
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                    }
                    if ("transfer-encoding".equals(k) && v.toLowerCase(Locale.US).contains("chunked")) {
                        chunked = true;
                    }
                }
            }

            // 镜像流：长连接 chunked 流，先解析路径再特殊处理（不读 body）
            String probePath = path;
            int pq = probePath.indexOf('?');
            if (pq >= 0) probePath = probePath.substring(0, pq);
            if ("/stream".equals(probePath)) {
                mirror.startSession(in, out);
                return;
            }

            byte[] body = new byte[Math.max(0, Math.min(contentLength, 2 * 1024 * 1024))];
            if (body.length > 0) {
                int read = 0;
                while (read < body.length) {
                    int r = in.read(body, read, body.length - read);
                    if (r < 0) break;
                    read += r;
                }
            }

            route(method, path, headers, body, out);
        } catch (SocketTimeoutException e) {
            // keep-alive 空闲超时
        } catch (Exception e) {
            Log.w(TAG, "AirPlay 处理异常", e);
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void route(String method, String path, Map<String, String> headers, byte[] body, OutputStream out) throws IOException {
        String cleanPath = path;
        int q = cleanPath.indexOf('?');
        String query = "";
        if (q >= 0) {
            query = cleanPath.substring(q + 1);
            cleanPath = cleanPath.substring(0, q);
        }
        Log.d(TAG, "AirPlay " + method + " " + cleanPath);

        PlayerManager pm = PlayerManager.get();

        // ---- 镜像配对（实验性） ----
        if ("POST".equals(method) && "/pair-setup".equals(cleanPath)) {
            byte[] resp = pairing.handlePairSetup(body);
            respondBplist(out, resp != null ? 200 : 500, resp);
        } else if ("POST".equals(method) && "/pair-verify".equals(cleanPath)) {
            byte[] resp = pairing.handlePairVerify(body);
            if (resp != null) respondBplist(out, 200, resp);
            else respondBplist(out, 200, new byte[0]);
        } else if ("POST".equals(method) && "/fp-setup".equals(cleanPath)) {
            // FairPlay 握手：无法实现（需要苹果的 FP 算法），新 iOS 镜像会因此中断
            Log.w(TAG, "fp-setup 请求（FairPlay）：实验版不支持，镜像可能中断");
            respond(out, 501, "");
        } else if ("POST".equals(method) && "/photo".equals(cleanPath)) {
            respond(out, 200, "");
        } else if ("POST".equals(method) && "/play".equals(cleanPath)) {
            String url = extractUrl(body);
            if (url != null && !url.isEmpty()) {
                pm.setUri(url, "AirPlay 投屏");
                respond(out, 200, "");
            } else {
                respond(out, 400, "");
            }
        } else if ("POST".equals(method) && "/stop".equals(cleanPath)) {
            pm.stopByRemote();
            respond(out, 200, "");
        } else if ("POST".equals(method) && "/rate".equals(cleanPath)) {
            // /rate?value=0 暂停；value=1 恢复
            String value = param(query, "value");
            if ("0".equals(value)) pm.pause();
            else pm.play();
            respond(out, 200, "");
        } else if (("POST".equals(method) || "GET".equals(method)) && "/scrub".equals(cleanPath)) {
            String pos = param(query, "position");
            try {
                pm.seekTo((long) (Double.parseDouble(pos) * 1000));
            } catch (Exception ignored) {}
            respond(out, 200, "");
        } else if ("GET".equals(method) && "/server-info".equals(cleanPath)) {
            respond(out, 200, serverInfoPlist());
        } else if ("GET".equals(method) && "/playback-info".equals(cleanPath)) {
            respond(out, 200, playbackInfoPlist(pm));
        } else if ("POST".equals(method) && "/reverse".equals(cleanPath)) {
            // 事件通道（Upgrade PTTH/1.0）：基础实现不支持，按 101 升级后直接断开
            out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: PTTH/1.0\r\n"
                    + "Connection: Upgrade\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } else {
            respond(out, 404, "");
        }
    }

    /** 从请求体提取视频 URL：优先二进制 plist 的 Content-Location/url，其次文本里的 http 链接。 */
    private String extractUrl(byte[] body) {
        if (body == null || body.length == 0) return null;
        try {
            Map<String, Object> map = Bplist.parse(body);
            if (map != null) {
                Object loc = map.get("Content-Location");
                if (loc instanceof String) return (String) loc;
                Object url = map.get("url");
                if (url instanceof String) return (String) url;
            }
        } catch (Exception e) {
            Log.d(TAG, "bplist 解析失败，尝试文本模式");
        }
        // 文本格式: "Content-Location: http://..." 或裸 URL
        String text = new String(body, StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(https?://[\\w./:%#&=?~+\\-]+)").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String param(String query, String name) {
        for (String p : query.split("&")) {
            int idx = p.indexOf('=');
            if (idx > 0 && p.substring(0, idx).equals(name)) {
                try {
                    return java.net.URLDecoder.decode(p.substring(idx + 1), "UTF-8");
                } catch (Exception e) {
                    return p.substring(idx + 1);
                }
            }
        }
        return null;
    }

    private static String serverInfoPlist() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
                + "<plist version=\"1.0\"><dict>"
                + "<key>deviceid</key><string>AA:BB:CC:DD:EE:FF</string>"
                + "<key>features</key><integer>119</integer>"
                + "<key>model</key><string>AppleTV3,2</string>"
                + "<key>name</key><string>TVCast</string>"
                + "<key>protovers</key><string>1.0</string>"
                + "<key>srcvers</key><string>220.68</string>"
                + "</dict></plist>";
    }

    private static String playbackInfoPlist(PlayerManager pm) {
        long duration = pm.getDuration() / 1000;
        long position = pm.getPosition() / 1000;
        String rate = "PLAYING".equals(pm.getTransportState()) ? "1.0" : "0.0";
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
                + "<plist version=\"1.0\"><dict>"
                + "<key>duration</key><real>" + duration + "</real>"
                + "<key>loadedTimeRanges</key><array><dict>"
                + "<key>duration</key><real>" + duration + "</real>"
                + "<key>start</key><real>0.0</real>"
                + "</dict></array>"
                + "<key>playbackBufferEmpty</key><true/>"
                + "<key>rate</key><real>" + rate + "</real>"
                + "<key>readyToPlay</key><true/>"
                + "<key>seekableTimeRanges</key><array><dict>"
                + "<key>duration</key><real>" + duration + "</real>"
                + "<key>start</key><real>0.0</real>"
                + "</dict></array>"
                + "<key>position</key><real>" + position + "</real>"
                + "</dict></plist>";
    }

    private static void respond(OutputStream out, int code, String body) throws IOException {
        byte[] data = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    /** bplist 响应（pair-setup/pair-verify 用，Content-Type 必须是 octet-stream）。 */
    private static void respondBplist(OutputStream out, int code, byte[] data) throws IOException {
        byte[] body = data == null ? new byte[0] : data;
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + body.length + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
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

    public void shutdown() {
        running = false;
        try {
            if (jmdns != null) {
                jmdns.unregisterAllServices();
                jmdns.close();
            }
        } catch (Exception ignored) {}
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        pool.shutdownNow();
        Log.i(TAG, "AirPlay 服务已停止");
    }
}
