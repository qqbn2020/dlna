package com.tvcast.dlna;

/**
 * UPnP XML 工具：转义、设备描述、SOAP 响应/错误、GENA 事件报文。
 */
public final class UpnpXml {

    private UpnpXml() {}

    public static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 反转义 SOAP 参数值（如被转义的 DIDL-Lite 元数据）。 */
    public static String unescape(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** 从 DIDL-Lite 元数据中提取 dc:title。 */
    public static String extractTitle(String didl) {
        if (didl == null || didl.isEmpty()) return "";
        String decoded = unescape(didl);
        int a = decoded.indexOf("<dc:title");
        if (a < 0) a = decoded.indexOf("<dc:title>");
        if (a < 0) return "";
        int gt = decoded.indexOf('>', a);
        int b = decoded.indexOf("</dc:title>", gt);
        if (gt < 0 || b < 0) return "";
        String title = decoded.substring(gt + 1, b).trim();
        // 标签值本身还可能带一层转义
        return unescape(title);
    }

    /** 设备描述 XML（MediaRenderer:1）。 */
    public static String deviceDescription(String friendlyName, String udn, String locationBase) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n"
                + "  <specVersion><major>1</major><minor>0</minor></specVersion>\n"
                + "  <device>\n"
                + "    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\n"
                + "    <friendlyName>" + escape(friendlyName) + "</friendlyName>\n"
                + "    <manufacturer>TVCast</manufacturer>\n"
                + "    <manufacturerURL>https://github.com/tvcast</manufacturerURL>\n"
                + "    <modelDescription>TVCast DLNA Media Renderer</modelDescription>\n"
                + "    <modelName>TVCast</modelName>\n"
                + "    <modelNumber>1.0</modelNumber>\n"
                + "    <UDN>" + escape(udn) + "</UDN>\n"
                + "    <serviceList>\n"
                + service("AVTransport", locationBase)
                + service("RenderingControl", locationBase)
                + service("ConnectionManager", locationBase)
                + "    </serviceList>\n"
                + "  </device>\n"
                + "</root>";
    }

    private static String service(String name, String locationBase) {
        return "      <service>\n"
                + "        <serviceType>urn:schemas-upnp-org:service:" + name + ":1</serviceType>\n"
                + "        <serviceId>urn:upnp-org:serviceId:" + name + "</serviceId>\n"
                + "        <SCPDURL>/" + name + ".xml</SCPDURL>\n"
                + "        <controlURL>/control/" + name + "</controlURL>\n"
                + "        <eventSubURL>/event/" + name + "</eventSubURL>\n"
                + "      </service>\n";
    }

    /** SOAP 成功响应信封。 */
    public static String soapResponse(String action, String serviceType, String outArgsXml) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n"
                + "  <s:Body>\n"
                + "    <u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:" + serviceType + ":1\">\n"
                + (outArgsXml == null ? "" : outArgsXml)
                + "    </u:" + action + "Response>\n"
                + "  </s:Body>\n"
                + "</s:Envelope>";
    }

    /** SOAP UPnP 错误响应信封。 */
    public static String soapFault(int errorCode, String errorDescription) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n"
                + "  <s:Body>\n"
                + "    <s:Fault>\n"
                + "      <faultcode>s:Client</faultcode>\n"
                + "      <faultstring>UPnPError</faultstring>\n"
                + "      <detail>\n"
                + "        <UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">\n"
                + "          <errorCode>" + errorCode + "</errorCode>\n"
                + "          <errorDescription>" + escape(errorDescription) + "</errorDescription>\n"
                + "        </UPnPError>\n"
                + "      </detail>\n"
                + "    </s:Fault>\n"
                + "  </s:Body>\n"
                + "</s:Envelope>";
    }

    /** GENA NOTIFY 事件体：propertyset + 转义的 LastChange。 */
    public static String propertySetXml(String lastChangeXml) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">\n"
                + "  <e:property><LastChange>" + escape(lastChangeXml) + "</LastChange></e:property>\n"
                + "</e:propertyset>";
    }

    /** AVTransport LastChange 事件。 */
    public static String avtLastChange(String transportState, String trackUri, String trackTitle, String duration, String relTime) {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">"
                + "<InstanceID val=\"0\">"
                + "<TransportState val=\"" + transportState + "\"/>"
                + "<TransportStatus val=\"OK\"/>"
                + "<CurrentTrackURI val=\"" + escape(trackUri == null ? "" : trackUri) + "\"/>"
                + "<CurrentTrackMetaData val=\"" + escape(trackTitle == null ? "" : trackTitle) + "\"/>"
                + "<CurrentTrackDuration val=\"" + (duration == null ? "0:00:00" : duration) + "\"/>"
                + "<RelativeTimePosition val=\"" + (relTime == null ? "0:00:00" : relTime) + "\"/>"
                + "</InstanceID></Event>";
    }

    /** RenderingControl LastChange 事件。 */
    public static String rcsLastChange(int volume, boolean mute) {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">"
                + "<InstanceID val=\"0\">"
                + "<Volume channel=\"Master\" val=\"" + volume + "\"/>"
                + "<Mute channel=\"Master\" val=\"" + (mute ? 1 : 0) + "\"/>"
                + "</InstanceID></Event>";
    }

    /** 毫秒 → H:MM:SS。 */
    public static String formatTime(long ms) {
        if (ms < 0) ms = 0;
        long totalSec = ms / 1000;
        return String.format("%d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60);
    }

    /** 解析 UPnP 时间（H:MM:SS[.frac] 或 秒数[.frac]）→ 毫秒。失败返回 -1。 */
    public static long parseTime(String s) {
        if (s == null || s.isEmpty() || "NOT_IMPLEMENTED".equals(s)) return -1;
        try {
            if (s.contains(":")) {
                if (s.startsWith("-")) return -1;
                String[] parts = s.split("\\.");
                String[] t = parts[0].split(":");
                long ms = 0;
                for (String v : t) ms = ms * 60 + Long.parseLong(v.trim());
                return ms * 1000;
            } else {
                return (long) (Double.parseDouble(s.trim()) * 1000);
            }
        } catch (Exception e) {
            return -1;
        }
    }
}
