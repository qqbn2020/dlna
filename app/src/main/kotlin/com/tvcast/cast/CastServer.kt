package com.tvcast.cast

import android.content.Context
import com.tvcast.player.PlayerManager
import com.tvcast.util.NetworkUtil
import com.tvcast.util.Settings
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.regex.Pattern
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import com.tvcast.util.TvLog

/**
 * Google Cast 基础接收（实验性）：
 *  - mDNS 广播 _googlecast._tcp.local. / _chromecast._tcp.local.
 *  - CASTV2 TLS 通道（8009）：心跳 / 连接管理 / 接收器状态 / 媒体控制（LOAD/PLAY/PAUSE/STOP/SEEK）
 *
 * ⚠️ 已知硬限制：官方发送端（Google Home、YouTube 等）会执行设备认证（factory device key 签名），
 *    非认证设备会被断开。本模块仅对不做设备认证的实验性发送端有效。
 */
class CastServer(context: Context) {

    private val context = context.applicationContext
    private var serverSocket: SSLServerSocket? = null
    private val pool: ExecutorService = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "CastHttp").apply { isDaemon = true }
    }

    @Volatile
    private var running = false
    private var jmdns: JmDNS? = null
    private var deviceName = "TVCast"

    @Throws(Exception::class)
    fun start() {
        if (running) return
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(buildKeyManagers().keyManagers, null, SecureRandom())
        serverSocket = ssl.serverSocketFactory
            .createServerSocket(PORT, 8, InetAddress.getByName("0.0.0.0")) as SSLServerSocket
        running = true

        advertise()
        pool.execute { acceptLoop() }
        TvLog.i(TAG, "Google Cast TLS 已启动, 端口 $PORT")
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val s = serverSocket!!.accept() as SSLSocket
                pool.execute { handleChannel(s) }
            } catch (e: Exception) {
                if (running) TvLog.w(TAG, "Cast accept 异常", e)
            }
        }
    }

    // ---------------- 单通道会话 ----------------

    private fun handleChannel(socket: SSLSocket) {
        try {
            socket.soTimeout = 600_000
            val input = socket.inputStream
            val out = socket.outputStream
            val senderId = "sender-" + UUID.randomUUID().toString().substring(0, 8)

            while (running) {
                val b0 = input.read()
                val b1 = input.read()
                val b2 = input.read()
                val b3 = input.read()
                if ((b0 or b1 or b2 or b3) < 0) break
                val len = ((b0 and 0xFF) shl 24) or ((b1 and 0xFF) shl 16) or
                        ((b2 and 0xFF) shl 8) or (b3 and 0xFF)
                if (len <= 0 || len > 1024 * 1024) break
                val data = ByteArray(len)
                var total = 0
                while (total < len) {
                    val r = input.read(data, total, len - total)
                    if (r < 0) throw java.io.EOFException("cast 通道关闭")
                    total += r
                }
                val msg = CastProto.parse(data) ?: continue
                handleMessage(socket, out, senderId, msg)
            }
        } catch (e: Exception) {
            TvLog.d(TAG, "Cast 通道结束: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {
            }
        }
    }

    @Throws(Exception::class)
    private fun handleMessage(socket: Socket, out: OutputStream, senderId: String, msg: CastProto) {
        val pm = PlayerManager.get()
        TvLog.d(TAG, "CAST [${msg.namespace}] ${abbreviate(msg.payloadUtf8)}")

        when (msg.namespace) {
            CastProto.NS_HEARTBEAT -> {
                if (msg.payloadUtf8.contains("PING")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_HEARTBEAT, "{\"type\":\"PONG\"}")
                }
            }
            CastProto.NS_CONNECTION -> {
                if (msg.payloadUtf8.contains("CLOSE")) {
                    socket.close()
                }
            }
            CastProto.NS_RECEIVER -> {
                if (msg.payloadUtf8.contains("GET_STATUS")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson())
                } else if (msg.payloadUtf8.contains("LAUNCH")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson())
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson("RUNNING"))
                } else if (msg.payloadUtf8.contains("STOP")) {
                    pm.stopByRemote()
                    send(out, senderId, msg.sourceId, CastProto.NS_RECEIVER, receiverStatusJson())
                }
            }
            CastProto.NS_MEDIA -> {
                if (msg.payloadUtf8.contains("\"LOAD\"")) {
                    val url = extractJsonString(msg.payloadUtf8, "contentId")
                    val title = extractJsonString(msg.payloadUtf8, "title")
                    if (!url.isNullOrEmpty()) {
                        pm.setUri(url, if (title.isNullOrEmpty()) "Cast 投屏" else title)
                        send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                    }
                } else if (msg.payloadUtf8.contains("\"PLAY\"")) {
                    pm.play()
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                } else if (msg.payloadUtf8.contains("\"PAUSE\"")) {
                    pm.pause()
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                } else if (msg.payloadUtf8.contains("\"STOP\"")) {
                    pm.stopByRemote()
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                } else if (msg.payloadUtf8.contains("\"SEEK\"")) {
                    val ct = extractJsonString(msg.payloadUtf8, "currentTime")
                    if (ct != null) {
                        try {
                            pm.seekTo((ct.toDouble() * 1000).toLong())
                        } catch (ignored: Exception) {
                        }
                    }
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                } else if (msg.payloadUtf8.contains("GET_STATUS")) {
                    send(out, senderId, msg.sourceId, CastProto.NS_MEDIA, mediaStatusJson(pm, 0))
                }
            }
            else -> TvLog.d(TAG, "未支持的 namespace: ${msg.namespace}")
        }
    }

    private fun receiverStatusJson(appState: String? = null): String {
        val app = "\"applications\":[{" +
                "\"appId\":\"$DEFAULT_RECEIVER_APP\"," +
                "\"displayName\":\"TVCast\"," +
                "\"sessionId\":\"tvcast-session-1\"," +
                "\"statusText\":\"$deviceName\"" +
                (if (appState != null) ",\"isIdleScreen\":false" else "") + "}],"
        return "{\"requestId\":1,\"type\":\"RECEIVER_STATUS\",\"volume\":{\"level\":1,\"muted\":false}," +
                app + "\"isActiveInput\":true,\"standBy\":false}"
    }

    // ---------------- mDNS ----------------

    private fun advertise() {
        try {
            val ip = NetworkUtil.getLocalIp() ?: return
            deviceName = Settings.getDeviceName(context)
            val uuid = UUID.nameUUIDFromBytes(
                ("tvcast-cast-" + deviceName).toByteArray(Charsets.UTF_8)
            ).toString()

            val dns = JmDNS.create(ip, "tvcast-cast")
            jmdns = dns
            val txt = HashMap<String, String>()
            txt["id"] = uuid
            txt["cd"] = UUID.nameUUIDFromBytes(uuid.toByteArray(Charsets.UTF_8)).toString()
            txt["ve"] = "02"
            txt["md"] = "Chromecast"
            txt["ic"] = ""
            txt["fn"] = deviceName
            txt["ca"] = "4125"
            txt["bs"] = ""
            txt["st"] = "0"
            txt["rs"] = ""
            val info = ServiceInfo.create("_googlecast._tcp.local.", deviceName, PORT, 0, 0, txt)
            dns.registerService(info)
            TvLog.i(TAG, "Google Cast 已广播: $deviceName")
        } catch (e: Exception) {
            TvLog.w(TAG, "Cast mDNS 广播失败", e)
        }
    }

    // ---------------- 证书 ----------------

    /** 生成/加载自签 TLS 证书（BC 实现，首次生成后持久化）。 */
    @Throws(Exception::class)
    private fun buildKeyManagers(): KeyManagerFactory {
        val p12 = File(context.filesDir, "cast.p12")
        if (!p12.exists()) generateCertificate(p12)

        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(p12).use { fis -> ks.load(fis, "tvcast".toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, "tvcast".toCharArray())
        return kmf
    }

    @Throws(Exception::class)
    private fun generateCertificate(p12: File) {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(1024)
        val kp: KeyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            X500Name("CN=TVCast,O=TVCast,C=CN"),
            BigInteger.valueOf(now),
            Date(now - 86400000L),
            Date(now + 3650L * 86400000L),
            X500Name("CN=TVCast"),
            kp.public
        )
        val holder: X509CertificateHolder = builder.build(
            JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        )
        val cert = JcaX509CertificateConverter().getCertificate(holder)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("tvcast", kp.private, "tvcast".toCharArray(), arrayOf<java.security.cert.Certificate>(cert))
        FileOutputStream(p12).use { fos -> ks.store(fos, "tvcast".toCharArray()) }
        TvLog.i(TAG, "Cast TLS 证书已生成")
    }

    fun shutdown() {
        running = false
        try {
            jmdns?.let {
                it.unregisterAllServices()
                it.close()
            }
        } catch (ignored: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (ignored: Exception) {
        }
        pool.shutdownNow()
        TvLog.i(TAG, "Google Cast 服务已停止")
    }

    companion object {
        private const val TAG = "CastServer"
        const val PORT = 8009
        private const val DEFAULT_RECEIVER_APP = "CC1AD845" // Default Media Receiver

        private fun abbreviate(s: String): String =
            if (s.length > 120) s.substring(0, 120) + "…" else s

        @Throws(Exception::class)
        private fun send(out: OutputStream, from: String, to: String, ns: String, payload: String) {
            val m = CastProto()
            m.sourceId = from
            m.destinationId = to
            m.namespace = ns
            m.payloadUtf8 = payload
            val body = m.encode()
            out.write(
                byteArrayOf(
                    ((body.size shr 24) and 0xFF).toByte(),
                    ((body.size shr 16) and 0xFF).toByte(),
                    ((body.size shr 8) and 0xFF).toByte(),
                    (body.size and 0xFF).toByte()
                )
            )
            out.write(body)
            out.flush()
        }

        private fun mediaStatusJson(pm: PlayerManager, requestId: Int): String {
            val playing = "PLAYING" == pm.transportState
            val state = if (playing) "\"PLAYING\""
            else if ("PAUSED_PLAYBACK" == pm.transportState) "\"PAUSED\"" else "\"IDLE\""
            return "{\"requestId\":" + requestId + ",\"type\":\"MEDIA_STATUS\",\"status\":[{" +
                    "\"mediaSessionId\":1,\"playerState\":" + state +
                    ",\"currentTime\":" + (pm.position / 1000.0) +
                    ",\"duration\":" + (pm.duration / 1000.0) +
                    ",\"volume\":{\"level\":1,\"muted\":false}}]}"
        }

        private fun extractJsonString(json: String?, key: String): String? {
            if (json == null) return null
            val m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json)
            if (m.find()) {
                return (m.group(1) ?: "").replace("\\\"", "\"").replace("\\\\", "\\").replace("\\/", "/")
            }
            return null
        }
    }
}
