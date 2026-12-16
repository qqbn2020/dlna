package com.tvcast.dlna

import com.tvcast.util.TvLog
import com.tvcast.player.PlayerManager
import java.util.regex.Pattern
import kotlin.math.roundToInt

/**
 * SOAP 动作分发器：解析 SOAPACTION 头与请求体，执行 AVTransport /
 * RenderingControl / ConnectionManager 动作并生成响应。
 *
 * 暂停与恢复链路（重点保证）：
 *  - AVTransport#Pause  -> PlayerManager.pause()   -> TransportState=PAUSED_PLAYBACK -> GENA 事件回传手机端
 *  - AVTransport#Play   -> PlayerManager.play()    -> TransportState=PLAYING        -> GENA 事件回传手机端
 *  - Stop 之后收到 Play  -> 用 lastUri 自动重新加载并播放（兼容"停止后恢复"的发送端行为）
 */
object SoapActionHandler {

    private const val TAG = "SoapActionHandler"

    class SoapResult(val ok: Boolean, val xml: String)

    fun handle(soapActionHeader: String?, bodyText: String?): SoapResult {
        var action: String? = null
        var serviceType: String? = null
        if (soapActionHeader != null) {
            var h = soapActionHeader.trim()
            // 兼容各种引号格式（Emby/部分发送端只包一侧引号或带空格）
            if (h.startsWith("\"")) h = h.substring(1)
            if (h.endsWith("\"")) h = h.substring(0, h.length - 1)
            h = h.trim()
            val idx = h.indexOf('#')
            if (idx > 0) {
                serviceType = h.substring(0, idx)
                action = h.substring(idx + 1).trim()
            }
        }
        val body = bodyText ?: ""

        // 某些 Emby/Plex 客户端不发送 SOAPACTION 头：从请求体解析动作与服务
        if (action.isNullOrEmpty()) {
            val m = Pattern.compile(
                "<(?:[\\w]+:)?([\\w]+)\\s[^>]*xmlns:(?:[\\w]+)\\s*=\\s*\"urn:schemas-upnp-org:service:([\\w]+):1\"",
                Pattern.DOTALL
            ).matcher(body)
            if (m.find()) {
                action = m.group(1)
                serviceType = "urn:schemas-upnp-org:service:" + m.group(2) + ":1"
                TvLog.d(TAG, "SOAPACTION 缺失，从 body 解析: $serviceType#$action")
            }
        }
        if (action.isNullOrEmpty()) {
            return SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"))
        }

        // 动作名大小写归一化（部分发送端用 setAVTransportURI / SETAVTRANSPORTURI 等）
        val normalized = normalizeAction(action) ?: return SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"))

        // 服务类型优先取 SOAPACTION 头；头缺失时按动作名推断，避免 Play/Pause 被误判进 ConnectionManager
        val service = when {
            serviceType?.contains("AVTransport") == true -> "AVTransport"
            serviceType?.contains("RenderingControl") == true -> "RenderingControl"
            serviceType?.contains("ConnectionManager") == true -> "ConnectionManager"
            else -> inferService(normalized)
        }

        TvLog.d(TAG, "SOAP $service#$normalized")

        return try {
            when (service) {
                "AVTransport" -> handleAvTransport(normalized, body)
                "RenderingControl" -> handleRenderingControl(normalized, body)
                else -> handleConnectionManager(normalized)
            }
        } catch (e: Exception) {
            TvLog.e(TAG, "SOAP 处理异常: $normalized", e)
            SoapResult(false, UpnpXml.soapFault(501, "Action Failed"))
        }
    }

    /** SOAPACTION 头缺失时，按动作名推断所属服务。 */
    private fun inferService(action: String): String = when (action) {
        "SetAVTransportURI", "Play", "Pause", "Stop", "Seek",
        "GetTransportInfo", "GetPositionInfo", "GetMediaInfo",
        "GetDeviceCapabilities", "GetTransportSettings", "Next", "Previous",
        "GetCurrentTransportActions" -> "AVTransport"
        "GetVolume", "SetVolume", "GetMute", "SetMute" -> "RenderingControl"
        else -> "ConnectionManager"
    }

    /** 已知动作名大小写归一化；未知动作返回 null。 */
    private val KNOWN_ACTIONS = arrayOf(
        "SetAVTransportURI", "Play", "Pause", "Stop", "Seek",
        "GetTransportInfo", "GetPositionInfo", "GetMediaInfo",
        "GetDeviceCapabilities", "GetTransportSettings",
        "Next", "Previous", "GetCurrentTransportActions",
        "GetVolume", "SetVolume", "GetMute", "SetMute",
        "GetProtocolInfo", "GetCurrentConnectionIDs", "GetCurrentConnectionInfo"
    )

    private fun normalizeAction(action: String): String? {
        for (known in KNOWN_ACTIONS) {
            if (known.equals(action, ignoreCase = true)) return known
        }
        return null
    }

    // ---------------- AVTransport ----------------

    private fun handleAvTransport(action: String, body: String): SoapResult {
        val pm = PlayerManager.get()
        when (action) {
            "SetAVTransportURI" -> {
                val uri = arg(body, "CurrentURI")
                val metadata = arg(body, "CurrentURIMetaData")
                if (uri.isNullOrEmpty()) {
                    return SoapResult(false, UpnpXml.soapFault(402, "Invalid Args"))
                }
                val title = UpnpXml.extractTitle(metadata)
                if (isImageUrl(uri, metadata)) {
                    // 图片推送（相册/幻灯片）：走图片显示页
                    pm.setImage(uri, title)
                } else {
                    pm.setUri(uri, title)
                }
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
            }
            "Play" -> {
                // 手机端点"恢复"时发的就是这条指令
                if (pm.hasMedia()) {
                    pm.play()
                    return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
                }
                return SoapResult(false, UpnpXml.soapFault(701, "Transition not available"))
            }
            "Pause" -> {
                // 手机端点"暂停"指令
                if (pm.hasMedia()) {
                    pm.pause()
                    return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
                }
                return SoapResult(false, UpnpXml.soapFault(701, "Transition not available"))
            }
            "Stop" -> {
                pm.stopByRemote()
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
            }
            "Seek" -> {
                val unit = arg(body, "Unit")
                val target = arg(body, "Target")
                if ("REL_TIME".equals(unit, ignoreCase = true) || "ABS_TIME".equals(unit, ignoreCase = true)) {
                    val ms = UpnpXml.parseTime(target)
                    if (ms >= 0) pm.seekTo(ms)
                }
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
            }
            "GetTransportInfo" -> {
                val out = outArg("CurrentTransportState", pm.transportState) +
                        outArg("CurrentTransportStatus", "OK") +
                        outArg("CurrentSpeed", "1")
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out))
            }
            "GetPositionInfo" -> {
                val out = outArg("Track", "1") +
                        outArg("TrackDuration", UpnpXml.formatTime(pm.duration)) +
                        outArg("TrackMetaData", "") +
                        outArg("TrackURI", pm.currentUri) +
                        outArg("RelTime", UpnpXml.formatTime(pm.position)) +
                        outArg("AbsTime", UpnpXml.formatTime(pm.position)) +
                        outArg("RelCount", "2147483647") +
                        outArg("AbsCount", "2147483647")
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out))
            }
            "GetMediaInfo" -> {
                val out = outArg("NrTracks", "1") +
                        outArg("MediaDuration", UpnpXml.formatTime(pm.duration)) +
                        outArg("CurrentURI", pm.currentUri) +
                        outArg("CurrentURIMetaData", "") +
                        outArg("NextURI", "") +
                        outArg("NextURIMetaData", "") +
                        outArg("PlayMedium", "NETWORK") +
                        outArg("RecordMedium", "NOT_IMPLEMENTED") +
                        outArg("WriteStatus", "NOT_IMPLEMENTED")
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out))
            }
            "GetDeviceCapabilities" -> {
                val out = outArg("PlayMedia", "NETWORK") +
                        outArg("RecMedia", "NOT_IMPLEMENTED") +
                        outArg("RecQualityModes", "NOT_IMPLEMENTED")
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out))
            }
            "GetTransportSettings" -> {
                val out = outArg("PlayMode", "NORMAL") +
                        outArg("RecQualityMode", "NOT_IMPLEMENTED")
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", out))
            }
            "GetCurrentTransportActions" -> {
                val actions = if (pm.isPaused) "Play,Stop,Seek"
                else if (pm.hasMedia()) "Pause,Stop,Seek" else ""
                return SoapResult(
                    true,
                    UpnpXml.soapResponse(action, "AVTransport", outArg("CurrentActions", actions))
                )
            }
            "Next", "Previous" -> {
                // 列表播放未实现，返回成功以兼容部分发送端
                return SoapResult(true, UpnpXml.soapResponse(action, "AVTransport", null))
            }
            else -> return SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"))
        }
    }

    // ---------------- RenderingControl ----------------

    private fun handleRenderingControl(action: String, body: String): SoapResult {
        val pm = PlayerManager.get()
        when (action) {
            "GetVolume" -> {
                val v = (pm.volume * 100).roundToInt()
                return SoapResult(
                    true,
                    UpnpXml.soapResponse(action, "RenderingControl", outArg("CurrentVolume", v.toString()))
                )
            }
            "SetVolume" -> {
                val desired = arg(body, "DesiredVolume")
                try {
                    val v = desired!!.trim().toInt()
                    pm.setVolume(v.coerceIn(0, 100) / 100f)
                } catch (ignored: Exception) {
                }
                return SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", null))
            }
            "GetMute" -> {
                return SoapResult(
                    true,
                    UpnpXml.soapResponse(action, "RenderingControl", outArg("CurrentMute", if (pm.isMuted) "1" else "0"))
                )
            }
            "SetMute" -> {
                val desired = arg(body, "DesiredMute") ?: ""
                val d = desired.trim()
                pm.setMuted("1" == d || "true".equals(d, ignoreCase = true))
                return SoapResult(true, UpnpXml.soapResponse(action, "RenderingControl", null))
            }
            else -> return SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"))
        }
    }

    // ---------------- ConnectionManager ----------------

    private fun handleConnectionManager(action: String): SoapResult {
        when (action) {
            "GetProtocolInfo" -> {
                val sink = "http-get:*:*:*,http-get:*:video/*:*,http-get:*:audio/*:*,http-get:*:image/*:*"
                val out = outArg("Source", "") + outArg("Sink", sink)
                return SoapResult(true, UpnpXml.soapResponse(action, "ConnectionManager", out))
            }
            "GetCurrentConnectionIDs" -> {
                return SoapResult(
                    true,
                    UpnpXml.soapResponse(action, "ConnectionManager", outArg("ConnectionIDs", "0"))
                )
            }
            "GetCurrentConnectionInfo" -> {
                val out = outArg("RcsID", "0") +
                        outArg("AVTransportID", "0") +
                        outArg("ProtocolInfo", "") +
                        outArg("PeerConnectionManager", "") +
                        outArg("PeerConnectionID", "-1") +
                        outArg("Direction", "Input") +
                        outArg("Status", "OK")
                return SoapResult(true, UpnpXml.soapResponse(action, "ConnectionManager", out))
            }
            else -> return SoapResult(false, UpnpXml.soapFault(401, "Invalid Action"))
        }
    }

    // ---------------- helpers ----------------

    /** 判断是否为图片推送：DIDL 协议信息含 image 类型，或 URL 扩展名为图片。 */
    private fun isImageUrl(uri: String?, metadata: String?): Boolean {
        if (metadata != null && metadata.lowercase().contains("image/")) return true
        if (uri == null) return false
        val lower = uri.lowercase()
        val q = lower.indexOf('?')
        val path = if (q >= 0) lower.substring(0, q) else lower
        return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png")
                || path.endsWith(".gif") || path.endsWith(".bmp") || path.endsWith(".webp")
                || path.endsWith(".heic")
    }

    /** 从 SOAP 请求体提取单个参数值（参数值整体被 XML 转义，可安全用正则）。 */
    private fun arg(body: String?, name: String): String? {
        if (body == null) return null
        // 兼容 <CurrentURI> 与 <u:CurrentURI> 两种写法
        val p = Pattern.compile(
            "<(?:\\w+:)?" + name + "(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?" + name + ">",
            Pattern.DOTALL
        )
        val m = p.matcher(body)
        if (m.find()) {
            val v = m.group(1)
            // 兼容无值的自闭合/空标签
            return if (v == null) "" else UpnpXml.unescape(v)
        }
        return null
    }

    private fun outArg(name: String, value: String?): String =
        "      <" + name + ">" + UpnpXml.escape(value ?: "") + "</" + name + ">\n"
}
