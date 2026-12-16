package com.tvcast.dlna

/** UPnP XML 工具：转义、设备描述、SOAP 响应/错误、GENA 事件报文。 */
object UpnpXml {

    fun escape(s: String?): String {
        if (s == null) return ""
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '&' -> sb.append("&amp;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** 反转义 SOAP 参数值（如被转义的 DIDL-Lite 元数据）。 */
    fun unescape(s: String?): String {
        if (s == null) return ""
        return s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    /** 从 DIDL-Lite 元数据中提取 dc:title。 */
    fun extractTitle(didl: String?): String {
        if (didl.isNullOrEmpty()) return ""
        val decoded = unescape(didl)
        var a = decoded.indexOf("<dc:title")
        if (a < 0) a = decoded.indexOf("<dc:title>")
        if (a < 0) return ""
        val gt = decoded.indexOf('>', a)
        val b = decoded.indexOf("</dc:title>", gt)
        if (gt < 0 || b < 0) return ""
        val title = decoded.substring(gt + 1, b).trim()
        // 标签值本身还可能带一层转义
        return unescape(title)
    }

    /** 设备描述 XML（MediaRenderer:1）。 */
    fun deviceDescription(friendlyName: String?, udn: String?, locationBase: String?): String {
        // URLBase 为 UPnP 规范可选字段，给出后发送端解析相对 controlURL/eventSubURL 更可靠
        val urlBase = if (locationBase.isNullOrEmpty()) ""
        else "  <URLBase>" + escape(locationBase) + "</URLBase>\n"
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n" +
                "  <specVersion><major>1</major><minor>0</minor></specVersion>\n" +
                urlBase +
                "  <device>\n" +
                "    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\n" +
                "    <friendlyName>" + escape(friendlyName) + "</friendlyName>\n" +
                "    <manufacturer>TVCast</manufacturer>\n" +
                "    <manufacturerURL>https://github.com/tvcast</manufacturerURL>\n" +
                "    <modelDescription>TVCast DLNA Media Renderer</modelDescription>\n" +
                "    <modelName>TVCast</modelName>\n" +
                "    <modelNumber>1.0</modelNumber>\n" +
                "    <UDN>" + escape(udn) + "</UDN>\n" +
                "    <serviceList>\n" +
                service("AVTransport") +
                service("RenderingControl") +
                service("ConnectionManager") +
                "    </serviceList>\n" +
                "  </device>\n" +
                "</root>"
    }

    private fun service(name: String): String {
        return "      <service>\n" +
                "        <serviceType>urn:schemas-upnp-org:service:" + name + ":1</serviceType>\n" +
                "        <serviceId>urn:upnp-org:serviceId:" + name + "</serviceId>\n" +
                "        <SCPDURL>/" + name + ".xml</SCPDURL>\n" +
                "        <controlURL>/control/" + name + "</controlURL>\n" +
                "        <eventSubURL>/event/" + name + "</eventSubURL>\n" +
                "      </service>\n"
    }

    /** SOAP 成功响应信封。 */
    fun soapResponse(action: String, serviceType: String, outArgsXml: String?): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n" +
                "  <s:Body>\n" +
                "    <u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:" + serviceType + ":1\">\n" +
                (outArgsXml ?: "") +
                "    </u:" + action + "Response>\n" +
                "  </s:Body>\n" +
                "</s:Envelope>"
    }

    /** SOAP UPnP 错误响应信封。 */
    fun soapFault(errorCode: Int, errorDescription: String?): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\n" +
                "  <s:Body>\n" +
                "    <s:Fault>\n" +
                "      <faultcode>s:Client</faultcode>\n" +
                "      <faultstring>UPnPError</faultstring>\n" +
                "      <detail>\n" +
                "        <UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">\n" +
                "          <errorCode>" + errorCode + "</errorCode>\n" +
                "          <errorDescription>" + escape(errorDescription) + "</errorDescription>\n" +
                "        </UPnPError>\n" +
                "      </detail>\n" +
                "    </s:Fault>\n" +
                "  </s:Body>\n" +
                "</s:Envelope>"
    }

    /** GENA NOTIFY 事件体：propertyset + 转义的 LastChange。 */
    fun propertySetXml(lastChangeXml: String?): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">\n" +
                "  <e:property><LastChange>" + escape(lastChangeXml) + "</LastChange></e:property>\n" +
                "</e:propertyset>"
    }

    /** AVTransport LastChange 事件。 */
    fun avtLastChange(
        transportState: String?, trackUri: String?, trackTitle: String?,
        duration: String?, relTime: String?
    ): String {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">" +
                "<InstanceID val=\"0\">" +
                "<TransportState val=\"" + transportState + "\"/>" +
                "<TransportStatus val=\"OK\"/>" +
                "<CurrentTrackURI val=\"" + escape(trackUri ?: "") + "\"/>" +
                "<CurrentTrackMetaData val=\"" + escape(trackTitle ?: "") + "\"/>" +
                "<CurrentTrackDuration val=\"" + (duration ?: "0:00:00") + "\"/>" +
                "<RelativeTimePosition val=\"" + (relTime ?: "0:00:00") + "\"/>" +
                "</InstanceID></Event>"
    }

    /** RenderingControl LastChange 事件。 */
    fun rcsLastChange(volume: Int, mute: Boolean): String {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">" +
                "<InstanceID val=\"0\">" +
                "<Volume channel=\"Master\" val=\"" + volume + "\"/>" +
                "<Mute channel=\"Master\" val=\"" + (if (mute) 1 else 0) + "\"/>" +
                "</InstanceID></Event>"
    }

    /** 毫秒 → H:MM:SS。 */
    fun formatTime(ms: Long): String {
        val totalSec = ms.coerceAtLeast(0) / 1000
        return String.format("%d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
    }

    /** 解析 UPnP 时间（H:MM:SS[.frac] 或 秒数[.frac]）→ 毫秒。失败返回 -1。 */
    fun parseTime(s: String?): Long {
        if (s.isNullOrEmpty() || "NOT_IMPLEMENTED" == s) return -1
        return try {
            if (s.contains(":")) {
                if (s.startsWith("-")) return -1
                val parts = s.split("\\.".toRegex())
                val t = parts[0].split(":".toRegex())
                var ms = 0L
                for (v in t) ms = ms * 60 + v.trim().toLong()
                ms * 1000
            } else {
                (s.trim().toDouble() * 1000).toLong()
            }
        } catch (e: Exception) {
            -1
        }
    }
}
