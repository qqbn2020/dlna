package com.tvcast.cast;

import android.content.Context;
import android.util.Log;

import com.tvcast.player.PlayerManager;
import com.tvcast.util.NetworkUtil;
import com.tvcast.util.Settings;

import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Google Cast 基础接收（实验性）：
 *  - mDNS 广播 _googlecast._tcp.local. / _chromecast._tcp.local.
 *  - CASTV2 TLS 通道（8009）：心跳 / 连接管理 / 接收器状态 / 媒体控制（LOAD/PLAY/PAUSE/STOP/SEEK）
 *
 * ⚠️ 已知硬限制：官方发送端（Google Home、YouTube 等）会执行设备认证（factory device key 签名），
 *    非认证设备会被断开。本模块仅对不做设备认证的实验性发送端有效。
 */
public final class CastServer {

    private static final String TAG = "CastServer";
    public static final int PORT = 8009;
    private static final String DEFAULT_RECEIVER_APP = "CC1AD845"; // Default Media Receiver

    private final Context context;
    private SSLServerSocket serverSocket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = false;
    private JmDNS jmdns;
    private String deviceName = "TVCast";

    public CastServer(Context context) {
        this.context = context.getApplicationContext();
    }

    public void start() throws Exception {
        if (running) return;
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(buildKeyManagers(), null, new SecureRandom());
        serverSocket = (SSLServerSocket) ssl.getServerSocketFactory()
                .createServerSocket(PORT, 8, InetAddress.getByName("0.0.0.0"));
        running = true;

        advertise();
        pool.execute(this::acceptLoop);
        Log.i(TAG, "Google Cast TLS 已启动, 端口 " + PORT);
    }

    private void acceptLoop() {
        while (running) {
            try {
                SSLSocket s = (SSLSocket) serverSocket.accept();
                pool.execute(() -> handleChannel(s));
            } catch (Exception e) {
                if (running) Log.w(TAG, "Cast accept 异常", e);
            }
        }
    }

    // ---------------- 单通道会话 ----------------

    private void handleChannel(SSLSocket socket) {
        try {
            socket.setSoTimeout(600_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String senderId = "sender-" + UUID.randomUUID().toString().substring(0, 8);

            while (running) {
                int b0 = in.read(), b1 = in.read(), b2 = in.read(), b3 = in.read();
                if ((b0 | b1 | b2 | b3) < 0) break;
                int len = ((b0 & 0xFF) << 24) | ((b1 & 0xFF) << 16) | ((b2 & 0xFF) << 8) | (b3 & 0xFF);
                if (len <= 0 || len > 1024 * 1024) break;
                byte[] data = new byte[len];
                int read = 0;
                while (read < len) {
                    int r = in.read(data, read, len - read);
                    if (r < 0) throw new java.io.EOFException("cast 通道关闭");
                    read += r;
                }
                CastProto msg = CastProto.parse(data);
                if (msg == null) continue;
                handleMessage(socket, out, senderId, msg);
            }
        } catch (Exception e) {
            Log.d(TAG, "Cast 通道结束: " + e.getMessage());
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void handleMessage(SSLSocket socket, OutputStream out, String senderId, CastProto msg) throws Exception {
        PlayerManager pm = PlayerManager.get();
        Log.d(TAG, "CAST [" + msg.namespace + "] " + abbreviate(msg.payloadUtf8));

        switch (msg.namespace) {
            case CastProto.NS_HEARTBEAT: {
                if (msg.payloadUtf8.contains("PING")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_HEARTBEAT, "{\"type\":\"PONG\"}");
                }
                break;
            }
            case CastProto.NS_CONNECTION: {
                if (msg.payloadUtf8.contains("CLOSE")) {
                    socket.close();
                }
                break;
            }
            case CastProto.NS_RECEIVER: {
                if (msg.payloadUtf8.contains("GET_STATUS")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson());
                } else if (msg.payloadUtf8.contains("LAUNCH")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson());
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson("RUNNING"));
                } else if (msg.payloadUtf8.contains("STOP")) {
                    pm.stopByRemote();
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson());
                }
                break;
            }
            case CastProto.NS_MEDIA: {
                if (msg.payloadUtf8.contains("\"LOAD\"")) {
                    String url = extractJsonString(msg.payloadUtf8, "contentId");
                    String title = extractJsonString(msg.payloadUtf8, "title");
                    if (url != null && !url.isEmpty()) {
                        pm.setUri(url, title == null || title.isEmpty() ? "Cast 投屏" : title);
                        send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                    }
                } else if (msg.payloadUtf8.contains("\"PLAY\"")) {
                    pm.play();
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                } else if (msg.payloadUtf8.contains("\"PAUSE\"")) {
                    pm.pause();
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                } else if (msg.payloadUtf8.contains("\"STOP\"")) {
                    pm.stopByRemote();
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                } else if (msg.payloadUtf8.contains("\"SEEK\"")) {
                    String ct = extractJsonString(msg.payloadUtf8, "currentTime");
                    if (ct != null) {
                        try { pm.seekTo((long) (Double.parseDouble(ct) * 1000)); } catch (Exception ignored) {}
                    }
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                } else if (msg.payloadUtf8.contains("GET_STATUS")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0));
                }
                break;
            }
            default:
                Log.d(TAG, "未支持的 namespace: " + msg.namespace);
        }
    }

    private static String abbreviate(String s) {
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private static void send(OutputStream out, String from, String to, String ns, String payload) throws Exception {
        CastProto m = new CastProto();
        m.sourceId = from;
        m.destinationId = to;
        m.namespace = ns;
        m.payloadUtf8 = payload;
        byte[] body = m.encode();
        out.write(new byte[]{
                (byte) ((body.length >> 24) & 0xFF), (byte) ((body.length >> 16) & 0xFF),
                (byte) ((body.length >> 8) & 0xFF), (byte) (body.length & 0xFF)});
        out.write(body);
        out.flush();
    }

    private String receiverStatusJson() {
        return receiverStatusJson(null);
    }

    private String receiverStatusJson(String appState) {
        String app = "\"applications\":[{" +
                "\"appId\":\"" + DEFAULT_RECEIVER_APP + "\"," +
                "\"displayName\":\"TVCast\"," +
                "\"sessionId\":\"tvcast-session-1\"," +
                "\"statusText\":\"" + deviceName + "\"" + (appState != null ? ",\"isIdleScreen\":false" : "") + "}],";
        return "{\"requestId\":1,\"type\":\"RECEIVER_STATUS\",\"volume\":{\"level\":1,\"muted\":false},"
                + app + "\"isActiveInput\":true,\"standBy\":false}";
    }

    private static String mediaStatusJson(PlayerManager pm, int requestId) {
        boolean playing = "PLAYING".equals(pm.getTransportState());
        String state = playing ? "\"PLAYING\"" : ("PAUSED_PLAYBACK".equals(pm.getTransportState()) ? "\"PAUSED\"" : "\"IDLE\"");
        return "{\"requestId\":" + requestId + ",\"type\":\"MEDIA_STATUS\",\"status\":[{" +
                "\"mediaSessionId\":1,\"playerState\":" + state +
                ",\"currentTime\":" + (pm.getPosition() / 1000.0) +
                ",\"duration\":" + (pm.getDuration() / 1000.0) +
                ",\"volume\":{\"level\":1,\"muted\":false}}]}";
    }

    // ---------------- mDNS ----------------

    private void advertise() {
        try {
            InetAddress ip = NetworkUtil.getLocalIp();
            if (ip == null) return;
            deviceName = Settings.getDeviceName(context);
            String uuid = UUID.nameUUIDFromBytes(("tvcast-cast-" + deviceName).getBytes(StandardCharsets.UTF_8)).toString();

            jmdns = JmDNS.create(ip, "tvcast-cast");
            Map<String, String> txt = new HashMap<>();
            txt.put("id", uuid);
            txt.put("cd", UUID.nameUUIDFromBytes(uuid.getBytes(StandardCharsets.UTF_8)).toString());
            txt.put("ve", "02");
            txt.put("md", "Chromecast");
            txt.put("ic", "");
            txt.put("fn", deviceName);
            txt.put("ca", "4125");
            txt.put("bs", "");
            txt.put("st", "0");
            txt.put("rs", "");
            ServiceInfo info = ServiceInfo.create("_googlecast._tcp.local.", deviceName, PORT, 0, 0, txt);
            jmdns.registerService(info);
            Log.i(TAG, "Google Cast 已广播: " + deviceName);
        } catch (Exception e) {
            Log.w(TAG, "Cast mDNS 广播失败", e);
        }
    }

    // ---------------- 证书 ----------------

    /** 生成/加载自签 TLS 证书（BC 实现，首次生成后持久化）。 */
    private KeyManagerFactory buildKeyManagers() throws Exception {
        File p12 = new File(context.getFilesDir(), "cast.p12");
        if (!p12.exists()) generateCertificate(p12);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(p12)) {
            ks.load(fis, "tvcast".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "tvcast".toCharArray());
        return kmf;
    }

    private void generateCertificate(File p12) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        KeyPair kp = kpg.generateKeyPair();

        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                new org.bouncycastle.asn1.x500.X500Name("CN=TVCast,O=TVCast,C=CN"),
                BigInteger.valueOf(now),
                new Date(now - 86400000L),
                new Date(now + 3650L * 86400000L),
                new org.bouncycastle.asn1.x500.X500Name("CN=TVCast"),
                kp.getPublic());
        X509CertificateHolder holder = builder.build(
                new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate()));
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(holder);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("tvcast", kp.getPrivate(), "tvcast".toCharArray(),
                new X509Certificate[]{cert});
        try (FileOutputStream fos = new FileOutputStream(p12)) {
            ks.store(fos, "tvcast".toCharArray());
        }
        Log.i(TAG, "Cast TLS 证书已生成");
    }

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
        } catch (Exception ignored) {}
        pool.shutdownNow();
        Log.i(TAG, "Google Cast 服务已停止");
    }
}
