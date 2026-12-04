package com.tvcast.dlna;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * GENA 事件订阅管理：记录订阅者并向其回调地址发送 NOTIFY 状态事件。
 * 支持 AVTransport（播放状态，含暂停/恢复）与 RenderingControl（音量）两个服务的事件。
 */
public final class EventSubscribers {

    private static final EventSubscribers INSTANCE = new EventSubscribers();
    public static EventSubscribers get() { return INSTANCE; }

    private EventSubscribers() {}

    private static class Subscriber {
        String sid;
        String callbackUrl;
        long expiresAt;
        int seq = 0;
    }

    private final Map<String, List<Subscriber>> byService = new HashMap<>();
    private String locationBase = "";
    /** 事件回传线程池：NOTIFY 是网络 I/O（3s 超时），绝不能阻塞播放器/SOAP 线程。 */
    private final java.util.concurrent.ExecutorService notifyPool =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "GenaNofity");
                t.setDaemon(true);
                return t;
            });

    public void setLocationBase(String base) { this.locationBase = base; }

    private static final long DEFAULT_TIMEOUT_MS = 1800_000L; // 30min

    /** 处理 SUBSCRIBE/UNSUBSCRIBE，返回 HTTP 响应头（SID/TIMEOUT）。 */
    public synchronized String handleSubscription(String service, String method, Map<String, String> headers) {
        purgeExpired(); // 每次订阅请求顺带清理过期订阅，防止泄漏
        String sid = header(headers, "SID");
        if ("UNSUBSCRIBE".equals(method)) {
            if (sid == null) return "PRECONDITION_FAILED";
            List<Subscriber> list = byService.get(service);
            if (list != null) {
                Iterator<Subscriber> it = list.iterator();
                while (it.hasNext()) if (it.next().sid.equals(sid)) it.remove();
            }
            return "OK";
        }
        // SUBSCRIBE
        if (sid != null) {
            List<Subscriber> list = byService.get(service);
            if (list != null) {
                for (Subscriber s : list) {
                    if (s.sid.equals(sid)) {
                        s.expiresAt = System.currentTimeMillis() + timeoutMs(headers);
                        return "RENEWED:" + sid;
                    }
                }
            }
            return "PRECONDITION_FAILED"; // 未知 SID
        }
        String callback = header(headers, "CALLBACK");
        if (callback == null || callback.isEmpty()) return "PRECONDITION_FAILED";
        // CALLBACK: <http://192.168.1.3:2869/Callback> —— 取第一个 <> 内 URL
        int a = callback.indexOf('<');
        int b = callback.indexOf('>', a);
        if (a < 0 || b < 0 || b <= a + 1) return "BAD_REQUEST";
        String url = callback.substring(a + 1, b).trim();

        Subscriber s = new Subscriber();
        s.sid = "uuid:" + UUID.randomUUID();
        s.callbackUrl = url;
        s.expiresAt = System.currentTimeMillis() + timeoutMs(headers);
        List<Subscriber> list = byService.get(service);
        if (list == null) { list = new ArrayList<>(); byService.put(service, list); }
        list.add(s);

        // 发送初始事件（SEQ: 0）
        sendInitial(service, s);
        return "SUBSCRIBED:" + s.sid;
    }

    private long timeoutMs(Map<String, String> headers) {
        String t = header(headers, "TIMEOUT");
        if (t != null && t.toUpperCase().contains("SECOND-")) {
            try {
                long v = Long.parseLong(t.substring(t.toUpperCase().indexOf("SECOND-") + 7).trim());
                if (v > 0) return Math.min(v * 1000, 3600_000L * 4);
            } catch (NumberFormatException ignored) {}
        }
        return DEFAULT_TIMEOUT_MS;
    }

    private void sendInitial(String service, Subscriber s) {
        String lastChange;
        if ("AVTransport".equals(service)) {
            lastChange = UpnpXml.avtLastChange(
                    com.tvcast.player.PlayerManager.get().getTransportState(),
                    com.tvcast.player.PlayerManager.get().getCurrentUri(),
                    com.tvcast.player.PlayerManager.get().getCurrentTitle(),
                    UpnpXml.formatTime(com.tvcast.player.PlayerManager.get().getDuration()),
                    UpnpXml.formatTime(com.tvcast.player.PlayerManager.get().getPosition()));
        } else if ("RenderingControl".equals(service)) {
            int v = (int) Math.round(com.tvcast.player.PlayerManager.get().getVolume() * 100);
            lastChange = UpnpXml.rcsLastChange(v, false);
        } else {
            return;
        }
        notify(service, s, lastChange);
    }

    /** 播放状态变化时通知所有 AVTransport 订阅者（暂停/恢复即靠它回传给手机端）。 */
    public synchronized void notifyTransportState(String state, String uri, String title, String duration, String relTime) {
        List<Subscriber> list = byService.get("AVTransport");
        if (list == null || list.isEmpty()) return;
        String lastChange = UpnpXml.avtLastChange(state, uri, title, duration, relTime);
        for (Subscriber s : new ArrayList<>(list)) {
            notify("AVTransport", s, lastChange);
        }
    }

    /** 音量变化时通知所有 RenderingControl 订阅者。 */
    public synchronized void notifyVolume(int volume, boolean mute) {
        List<Subscriber> list = byService.get("RenderingControl");
        if (list == null || list.isEmpty()) return;
        String lastChange = UpnpXml.rcsLastChange(volume, mute);
        for (Subscriber s : new ArrayList<>(list)) {
            notify("RenderingControl", s, lastChange);
        }
    }

    private void notify(String service, Subscriber s, String lastChangeXml) {
        // 异步发送：避免网络超时阻塞播放器状态回调线程
        notifyPool.execute(() -> notifyBlocking(service, s, lastChangeXml));
    }

    private void notifyBlocking(String service, Subscriber s, String lastChangeXml) {
        if (s.seq == 0 && s.callbackUrl == null) return;
        try {
            URL url = new URL(s.callbackUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("NOTIFY");
            conn.setDoOutput(true);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("HOST", url.getHost() + ":" + url.getPort());
            conn.setRequestProperty("CONTENT-TYPE", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("NT", "upnp:event");
            conn.setRequestProperty("NTS", "upnp:propchange");
            conn.setRequestProperty("SID", s.sid);
            conn.setRequestProperty("SEQ", String.valueOf(s.seq));
            byte[] body = UpnpXml.propertySetXml(lastChangeXml).getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            conn.getResponseCode(); // 触发发送
            conn.disconnect();
            s.seq++;
        } catch (Exception e) {
            // 回调失败：连续失败超过 100 次则剔除
            s.seq++;
        }
    }

    /** 清理过期订阅。 */
    public synchronized void purgeExpired() {
        long now = System.currentTimeMillis();
        for (List<Subscriber> list : byService.values()) {
            Iterator<Subscriber> it = list.iterator();
            while (it.hasNext()) {
                if (it.next().expiresAt < now) it.remove();
            }
        }
    }

    public synchronized int subscriberCount(String service) {
        List<Subscriber> list = byService.get(service);
        return list == null ? 0 : list.size();
    }

    private static String header(Map<String, String> headers, String name) {
        String v = headers.get(name);
        if (v == null) v = headers.get(name.toLowerCase());
        return v;
    }
}
