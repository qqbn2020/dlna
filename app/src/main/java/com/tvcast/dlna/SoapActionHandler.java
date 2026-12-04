package com.tvcast.dlna;

import android.util.Log;

import com.tvcast.player.PlayerManager;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SOAP 动作分发器：解析 SOAPACTION 头与请求体，执行 AVTransport /
 * RenderingControl / ConnectionManager 动作并生成响应。
 *
 * 暂停与恢复链路（重点保证）：
 *  - AVTransport#Pause  -> PlayerManager.pause()   -> TransportState=PAUSED_PLAYBACK -> GENA 事件回传手机端
 *  - AVTransport#Play   -> PlayerManager.play()    -> TransportState=PLAYING        -> GENA 事件回传手机端
 *  - Stop 之后收到 Play  -> 用 lastUri 自动重新加载并播放（兼容"停止后恢复"的发送端行为）
 */
public final class SoapActionHandler {

    private static final String TAG = "SoapActionHandler";

    private SoapActionHandler() {}

    public static class SoapResult {
        public final boolean ok;
        public final String xml;
        public SoapResult(boolean ok, String xml) { this.ok = ok; this.xml = xml; }
    }

    public static SoapResult handle(String soapActionHeader, String body) {
        String action = null;
        String serviceType = null;
        if (soapActionHeader != null) {
            String h = soapActionHeader.trim();
            // 兼容各种引号格式（Emby/部分发送端只包一侧引号或带空格）
            if (h.startsWith("\"")) h = h.substring(1);
            if (h.endsWith("\"")) h = h.substring(0, h.length() - 1);
            h = h.trim();
            int idx = h.indexOf('#');
            if (idx > 0) {
                serviceType = h.substring(0, idx);
                action = h.substring(idx + 1).trim();
            }
        }
        if (body == null) body = "";

        // 某些 Emby/Plex 客户端不发送 SOAPACTION 头：从请求体解析动作与服务
        if (action == null || action.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<(?:[\\w]+:)?([\\w]+)\\s[^>]*xmlns:(?:[\\w]+)\\s*=\\s*\"urn:schemas-upnp-org:service:([\\w]+):1\"",
                            java.util.regex.Pattern.DOTALL)
                    .matcher(body);
            if (m.find()) {
                action = m.group(1);
                serviceType = "urn:schemas-upnp-org:service:" + m.group(2) + ":1";
                Log.d(TAG, "SOAPACTION 缺失，从 body 解析: " + serviceType + "#" + action);
            }
        }
        if (action == null || action.isEmpty()) {
            return new SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"));
        }

        String service = serviceType != null && serviceType.contains("AVTransport") ? "AVTransport"
                : serviceType != null && serviceType.contains("RenderingControl") ? "RenderingControl"
                : "ConnectionManager";

        // 动作名大小写归一化（部分发送端用 setAVTransportURI / SETAVTRANSPORTURI 等）
        action = normalizeAction(action);
        if (action == null) {
            return new SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"));
        }

        Log.d(TAG, "SOAP " + service + "#" + action);

        try {
            switch (service) {
                case "AVTransport": return handleAvTransport(action, body);
                case "RenderingControl": return handleRenderingControl(action, body);
                default: return handleConnectionManager(action, body);
            }
        } catch (Exception e) {
            Log.e(TAG, "SOAP 处理异常: " + action, e);
            return new SoapResult(false, UpnpXml.soapFault(501, "Action Failed"));
        }
    }

    /** 已知动作名大小写归一化；未知动作返回 null。 */
    private static final String[] KNOWN_ACTIONS = {
            "SetAVTransportURI", "Play", "Pause", "Stop", "Seek",
            "GetTransportInfo", "GetPositionInfo", "GetMediaInfo",
            "GetDeviceCapabilities", "GetTransportSettings",
            "Next", "Previous", "GetCurrentTransportActions",
            "GetVolume", "SetVolume", "GetMute", "SetMute",
            "GetProtocolInfo", "GetCurrentConnectionIDs", "GetCurrentConnectionInfo"
    };

    private static String normalizeAction(String action) {
        for (String known : KNOWN_ACTIONS) {
            if (known.equalsIgnoreCase(action)) return known;
        }
        return null;
    }

    // ---------------- AVTransport ----------------

    private static SoapResult handleAvTransport(String action, String body) {
        PlayerManager pm = PlayerManager.get();
        switch (action) {
            case "SetAVTransportURI": {
                String uri = arg(body, "CurrentURI");
                String metadata = arg(body, "CurrentURIMetaData");
                if (uri == null || uri.isEmpty()) {
                    return new SoapResult(false, UpnpXml.soapFault(402, "Invalid Args"));
                }
                String title = UpnpXml.extractTitle(metadata);
                if (isImageUrl(uri, metadata)) {
                    // 图片推送（相册/幻灯片）：走图片显示页
                    pm.setImage(uri, title);
                } else {
                    pm.setUri(uri, title);
                }
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
            }
            case "Play": {
                // 手机端点"恢复"时发的就是这条指令
                if (pm.hasMedia()) {
                    pm.play();
                    return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
                }
                return new SoapResult(false, UpnpXml.soapFault(701, "Transition not available"));
            }
            case "Pause": {
                // 手机端点"暂停"指令
                if (pm.hasMedia()) {
                    pm.pause();
                    return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
                }
                return new SoapResult(false, UpnpXml.soapFault(701, "Transition not available"));
            }
            case "Stop": {
                pm.stopByRemote();
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
            }
            case "Seek": {
                String unit = arg(body, "Unit");
                String target = arg(body, "Target");
                if ("REL_TIME".equalsIgnoreCase(unit) || "ABS_TIME".equalsIgnoreCase(unit)) {
                    long ms = UpnpXml.parseTime(target);
                    if (ms >= 0) pm.seekTo(ms);
                }
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
            }
            case "GetTransportInfo": {
                String out = outArg("CurrentTransportState", pm.getTransportState())
                        + outArg("CurrentTransportStatus", "OK")
                        + outArg("CurrentSpeed", "1");
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out));
            }
            case "GetPositionInfo": {
                String out = outArg("Track", "1")
                        + outArg("TrackDuration", UpnpXml.formatTime(pm.getDuration()))
                        + outArg("TrackMetaData", "")
                        + outArg("TrackURI", pm.getCurrentUri())
                        + outArg("RelTime", UpnpXml.formatTime(pm.getPosition()))
                        + outArg("AbsTime", UpnpXml.formatTime(pm.getPosition()))
                        + outArg("RelCount", "2147483647")
                        + outArg("AbsCount", "2147483647");
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out));
            }
            case "GetMediaInfo": {
                String out = outArg("NrTracks", "1")
                        + outArg("MediaDuration", UpnpXml.formatTime(pm.getDuration()))
                        + outArg("CurrentURI", pm.getCurrentUri())
                        + outArg("CurrentURIMetaData", "")
                        + outArg("NextURI", "")
                        + outArg("NextURIMetaData", "")
                        + outArg("PlayMedium", "NETWORK")
                        + outArg("RecordMedium", "NOT_IMPLEMENTED")
                        + outArg("WriteStatus", "NOT_IMPLEMENTED");
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out));
            }
            case "GetDeviceCapabilities": {
                String out = outArg("PlayMedia", "NETWORK")
                        + outArg("RecMedia", "NOT_IMPLEMENTED")
                        + outArg("RecQualityModes", "NOT_IMPLEMENTED");
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out));
            }
            case "GetTransportSettings": {
                String out = outArg("PlayMode", "NORMAL")
                        + outArg("RecQualityMode", "NOT_IMPLEMENTED");
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out));
            }
            case "GetCurrentTransportActions": {
                String actions = pm.isPaused() ? "Play,Stop,Seek"
                        : pm.hasMedia() ? "Pause,Stop,Seek" : "";
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", outArg("CurrentActions", actions)));
            }
            case "Next":
            case "Previous": {
                // 列表播放未实现，返回成功以兼容部分发送端
                return new SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null));
            }
            default:
                return new SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"));
        }
    }

    // ---------------- RenderingControl ----------------

    private static SoapResult handleRenderingControl(String action, String body) {
        PlayerManager pm = PlayerManager.get();
        switch (action) {
            case "GetVolume": {
                int v = (int) Math.round(pm.getVolume() * 100);
                return new SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", outArg("CurrentVolume", String.valueOf(v))));
            }
            case "SetVolume": {
                String desired = arg(body, "DesiredVolume");
                try {
                    int v = Integer.parseInt(desired.trim());
                    pm.setVolume(Math.max(0, Math.min(100, v)) / 100f);
                } catch (Exception ignored) {}
                return new SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", null));
            }
            case "GetMute": {
                return new SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", outArg("CurrentMute", pm.isMuted() ? "1" : "0")));
            }
            case "SetMute": {
                String desired = arg(body, "DesiredMute");
                pm.setMuted("1".equals(desired == null ? "" : desired.trim()) || "true".equalsIgnoreCase(desired == null ? "" : desired.trim()));
                return new SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", null));
            }
            default:
                return new SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"));
        }
    }

    // ---------------- ConnectionManager ----------------

    private static SoapResult handleConnectionManager(String action, String body) {
        switch (action) {
            case "GetProtocolInfo": {
                String sink = "http-get:*:*:*,http-get:*:video/*:*,http-get:*:audio/*:*,http-get:*:image/*:*";
                String out = outArg("Source", "")
                        + outArg("Sink", sink);
                return new SoapResult(true, UpnpXml.soapResponse(action, "ConnectionManager", out));
            }
            case "GetCurrentConnectionIDs": {
                return new SoapResult(true, UpnpXml.soapResponse(action, "ConnectionManager", outArg("ConnectionIDs", "0")));
            }
            case "GetCurrentConnectionInfo": {
                String out = outArg("RcsID", "0")
                        + outArg("AVTransportID", "0")
                        + outArg("ProtocolInfo", "")
                        + outArg("PeerConnectionManager", "")
                        + outArg("PeerConnectionID", "-1")
                        + outArg("Direction", "Input")
                        + outArg("Status", "OK");
                return new SoapResult(true, UpnpXml.soapResponse(action, "ConnectionManager", out));
            }
            default:
                return new SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"));
        }
    }

    // ---------------- helpers ----------------

    /** 判断是否为图片推送：DIDL 协议信息含 image/* 或 URL 扩展名为图片。 */
    private static boolean isImageUrl(String uri, String metadata) {
        if (metadata != null && metadata.toLowerCase().contains("image/")) return true;
        if (uri == null) return false;
        String lower = uri.toLowerCase();
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png")
                || path.endsWith(".gif") || path.endsWith(".bmp") || path.endsWith(".webp")
                || path.endsWith(".heic");
    }

    /** 从 SOAP 请求体提取单个参数值（参数值整体被 XML 转义，可安全用正则）。 */
    private static String arg(String body, String name) {
        if (body == null) return null;
        Pattern p = Pattern.compile("<" + name + "(?:\\s[^>]*)?>(.*?)</" + name + ">", Pattern.DOTALL);
        Matcher m = p.matcher(body);
        if (m.find()) {
            String v = m.group(1);
            // 兼容无值的自闭合/空标签
            return v == null ? "" : UpnpXml.unescape(v);
        }
        return null;
    }

    private static String outArg(String name, String value) {
        return "      <" + name + ">" + UpnpXml.escape(value == null ? "" : value) + "</" + name + ">\n";
    }
}
