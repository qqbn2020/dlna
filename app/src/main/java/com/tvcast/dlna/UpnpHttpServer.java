package com.tvcast.dlna;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 内建 UPnP HTTP 服务器（基于原始 ServerSocket，无第三方依赖）。
 * 路由：
 *   GET  /description.xml                 设备描述
 *   GET  /{Service}.xml                   SCPD（assets 内静态文件）
 *   POST /control/{Service}               SOAP 控制（Play/Pause/Stop/Seek/SetVolume...）
 *   SUBSCRIBE/UNSUBSCRIBE /event/{Service} GENA 事件订阅
 */
public final class UpnpHttpServer {

    private static final String TAG = "UpnpHttpServer";

    /** 当前 HTTP 服务端口（供二维码/网页推屏使用）。 */
    public static volatile int activePort = 0;

    private final int port;
    private ServerSocket serverSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = false;
    private final Context context;

    public UpnpHttpServer(Context context, int port) {
        this.context = context.getApplicationContext();
        this.port = port;
    }

    public int getPort() { return port; }

    public synchronized void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(port, 64);
        running = true;
        activePort = port;
        pool.execute(() -> {
            while (running) {
                try {
                    Socket s = serverSocket.accept();
                    pool.execute(() -> handleConnection(s));
                } catch (IOException e) {
                    if (running) Log.w(TAG, "accept 失败", e);
                }
            }
        });
        Log.i(TAG, "UPnP HTTP 服务器已启动, 端口 " + port);
    }

    public synchronized void shutdown() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
    }

    // ---------------- connection handling ----------------

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            while (running) {
                HttpRequest req = readRequest(in);
                if (req == null) break;
                HttpResponse resp = route(req);
                writeResponse(out, req, resp);
                boolean close = req.wantClose || "close".equalsIgnoreCase(connValue(req));
                if (close) break;
            }
        } catch (Exception e) {
            // 超时/连接复位：正常情况，忽略
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static String connValue(HttpRequest req) {
        String v = req.header("connection");
        return v == null ? "" : v;
    }

    private static final class HttpRequest {
        String method;
        String path;
        Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        boolean wantClose;

        String header(String name) {
            String v = headers.get(name);
            if (v == null) v = headers.get(name.toLowerCase(Locale.US));
            return v;
        }
    }

    private static final class HttpResponse {
        int status = 200;
        String contentType = "text/xml; charset=\"utf-8\"";
        byte[] body = new byte[0];
        final Map<String, String> headers = new HashMap<>();
    }

    /** 读取一个完整 HTTP 请求（头 + Content-Length 指定的 body）。 */
    private static HttpRequest readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int prev = -1, cur;
        boolean found = false;
        while ((cur = in.read()) != -1) {
            head.write(cur);
            if (prev == '\r' && cur == '\n') {
                // 检查是否以 \r\n\r\n 结尾
                byte[] data = head.toByteArray();
                int n = data.length;
                if (n >= 4 && data[n - 4] == '\r' && data[n - 3] == '\n') { found = true; break; }
            }
            prev = cur;
            if (head.size() > 65536) break;
        }
        if (!found && head.size() == 0) return null;

        byte[] headBytes = head.toByteArray();
        String headStr = new String(headBytes, StandardCharsets.UTF_8);
        HttpRequest req = new HttpRequest();
        String[] lines = headStr.split("\r\n|\n");
        if (lines.length == 0 || lines[0].isEmpty()) return null;
        String[] rl = lines[0].split(" ");
        if (rl.length < 2) return null;
        req.method = rl[0].toUpperCase(Locale.US);
        req.path = rl[1];

        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx > 0) {
                String k = lines[i].substring(0, idx).trim().toLowerCase(Locale.US);
                String v = lines[i].substring(idx + 1).trim();
                req.headers.put(k, v);
                if ("content-length".equals(k)) {
                    try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                }
                if ("connection".equals(k) && v.equalsIgnoreCase("close")) req.wantClose = true;
            }
        }

        if (contentLength > 0) {
            if (contentLength > 5 * 1024 * 1024) contentLength = 5 * 1024 * 1024;
            req.body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int r = in.read(req.body, read, contentLength - read);
                if (r < 0) break;
                read += r;
            }
        }
        return req;
    }

    private static void writeResponse(OutputStream out, HttpRequest req, HttpResponse resp) throws IOException {
        String statusLine = "HTTP/1.1 " + resp.status + " " + statusText(resp.status) + "\r\n";
        StringBuilder sb = new StringBuilder(statusLine);
        sb.append("CONTENT-TYPE: ").append(resp.contentType).append("\r\n");
        sb.append("CONTENT-LENGTH: ").append(resp.body.length).append("\r\n");
        sb.append("SERVER: Android UPnP/1.0 TVCast/1.0\r\n");
        for (Map.Entry<String, String> h : resp.headers.entrySet()) {
            sb.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        sb.append("Connection: close\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(resp.body);
        out.flush();
        // 使用 Connection: close，逐请求关闭，简化实现并提高兼容性
        req.wantClose = true;
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 412: return "Precondition Failed";
            case 500: return "Internal Server Error";
            default: return "Status";
        }
    }

    // ---------------- routing ----------------

    private HttpResponse route(HttpRequest req) {
        String path = stripQuery(req.path);
        Log.d(TAG, req.method + " " + path);

        // 网页推屏（二维码直连）
        if ("/".equals(path) || "/push".equals(path)) {
            return html(com.tvcast.web.PushPage.HTML);
        }
        if ("/api/push".equals(path) && "POST".equals(req.method)) {
            String body = new String(req.body, StandardCharsets.UTF_8);
            String uri = extractJsonString(body, "uri");
            String title = extractJsonString(body, "title");
            String sub = extractJsonString(body, "sub");
            if (uri == null || uri.isEmpty()) {
                return json("{\"ok\":false,\"err\":\"missing uri\"}");
            }
            if (title == null || title.isEmpty()) title = "网页推屏";
            com.tvcast.player.PlayerManager pm = com.tvcast.player.PlayerManager.get();
            // 请求头透传（防盗链流）
            java.util.Map<String, String> headers = new HashMap<>();
            String ua = extractJsonString(body, "ua");
            String referer = extractJsonString(body, "referer");
            if (ua != null && !ua.isEmpty()) headers.put("User-Agent", ua);
            if (referer != null && !referer.isEmpty()) headers.put("Referer", referer);
            // 图片链接走图片页，其余按视频播放
            String lower = uri.toLowerCase();
            int qi = lower.indexOf('?');
            String p = qi >= 0 ? lower.substring(0, qi) : lower;
            boolean image = p.endsWith(".jpg") || p.endsWith(".jpeg") || p.endsWith(".png")
                    || p.endsWith(".gif") || p.endsWith(".bmp") || p.endsWith(".webp");
            if (image) pm.setImage(uri, title);
            else pm.setUri(uri, title, sub, headers.isEmpty() ? null : headers);
            return json("{\"ok\":true}");
        }
        if ("/api/control".equals(path) && "POST".equals(req.method)) {
            String body = new String(req.body, StandardCharsets.UTF_8);
            String action = extractJsonString(body, "action");
            com.tvcast.player.PlayerManager pm = com.tvcast.player.PlayerManager.get();
            if ("play".equals(action)) pm.play();
            else if ("pause".equals(action)) pm.pause();
            else if ("stop".equals(action)) pm.stopByRemote();
            else if ("volup".equals(action)) pm.setVolume(Math.min(1f, pm.getVolume() + 0.1f));
            else if ("voldown".equals(action)) pm.setVolume(Math.max(0f, pm.getVolume() - 0.1f));
            else if ("speed".equals(action)) {
                Double v = extractJsonNumber(body, "value");
                if (v != null) pm.setSpeed(v.floatValue());
            } else if ("quality".equals(action)) {
                String q = extractJsonString(body, "value");
                pm.setQuality(q == null ? "auto" : q);
            } else return json("{\"ok\":false,\"err\":\"unknown action\"}");
            return json("{\"ok\":true}");
        }

        // 设备描述
        if ("/description.xml".equals(path)) {
            String name = com.tvcast.util.Settings.getDeviceName(context);
            String udn = com.tvcast.util.Settings.getUdn(context);
            String ip = com.tvcast.util.NetworkUtil.getLocalIp() != null
                    ? com.tvcast.util.NetworkUtil.getLocalIp().getHostAddress() : "0.0.0.0";
            return xml(UpnpXml.deviceDescription(name, udn, "http://" + ip + ":" + port));
        }

        // SCPD 静态文件
        if ("/AVTransport.xml".equals(path) || "/RenderingControl.xml".equals(path) || "/ConnectionManager.xml".equals(path)) {
            byte[] data = readAsset(path.substring(1));
            if (data != null) return bytes(data);
            return notFound();
        }

        // SOAP 控制
        if (path.startsWith("/control/")) {
            if (!"POST".equals(req.method)) return notFound();
            String service = path.substring("/control/".length());
            if (!"AVTransport".equals(service) && !"RenderingControl".equals(service) && !"ConnectionManager".equals(service)) {
                return notFound();
            }
            SoapActionHandler.SoapResult r = SoapActionHandler.handle(req.header("SOAPACTION"), new String(req.body, StandardCharsets.UTF_8));
            HttpResponse resp = xml(r.xml);
            resp.status = r.ok ? 200 : 500;
            return resp;
        }

        // GENA 订阅
        if (path.startsWith("/event/")) {
            String service = path.substring("/event/".length());
            String result = EventSubscribers.get().handleSubscription(service, req.method, req.headers);
            HttpResponse resp = new HttpResponse();
            resp.status = result.contains("FAILED") ? 412 : 200;
            if (result.startsWith("SUBSCRIBED:") || result.startsWith("RENEWED:")) {
                String sid = result.substring(result.indexOf(':') + 1);
                resp.headers.put("SID", sid);
                resp.headers.put("TIMEOUT", "Second-1800");
            }
            return resp;
        }

        return notFound();
    }

    private static String stripQuery(String path) {
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    private byte[] readAsset(String name) {
        try (InputStream is = context.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static HttpResponse xml(String content) {
        HttpResponse resp = new HttpResponse();
        resp.body = content.getBytes(StandardCharsets.UTF_8);
        return resp;
    }

    private static HttpResponse html(String content) {
        HttpResponse resp = new HttpResponse();
        resp.contentType = "text/html; charset=\"utf-8\"";
        resp.body = content.getBytes(StandardCharsets.UTF_8);
        return resp;
    }

    private static HttpResponse json(String content) {
        HttpResponse resp = new HttpResponse();
        resp.contentType = "application/json; charset=\"utf-8\"";
        resp.body = content.getBytes(StandardCharsets.UTF_8);
        return resp;
    }

    /** 极简 JSON 字符串字段提取（避免引入 JSON 库）。 */
    private static String extractJsonString(String json, String key) {
        if (json == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json);
        if (m.find()) {
            return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\").replace("\\/", "/");
        }
        return null;
    }

    /** 极简 JSON 数值字段提取。 */
    private static Double extractJsonNumber(String json, String key) {
        if (json == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + key + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)")
                .matcher(json);
        if (m.find()) {
            try { return Double.parseDouble(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        // 兼容字符串形式的数值
        String s = extractJsonString(json, key);
        if (s != null) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static HttpResponse bytes(byte[] data) {
        HttpResponse resp = new HttpResponse();
        resp.body = data;
        resp.contentType = "text/xml; charset=\"utf-8\"";
        return resp;
    }

    private static HttpResponse notFound() {
        HttpResponse resp = new HttpResponse();
        resp.status = 404;
        return resp;
    }
}
