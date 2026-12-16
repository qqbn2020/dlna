package com.tvcast.airplay

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import com.tvcast.util.Bplist
import com.tvcast.util.BplistWriter
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import com.tvcast.util.TvLog

/**
 * AirPlay 镜像配对（实验性）：
 *  - pair-setup：返回接收端 Ed25519 公钥
 *  - pair-verify：X25519 临时密钥交换 + 双向 Ed25519 签名验证，派生 Control 通道会话密钥
 *
 * 说明：不支持 HomeKit SRP 配对与 FairPlay 加密流，见 README 限制说明。
 */
class AirplayPairing {

    private val serverXPriv = X25519.generatePrivateKey()
    private val serverXPub = X25519.publicFromPrivate(serverXPriv)
    private val edPair: Ed25519Sign.KeyPair?
    private val serverEdVerifier: Ed25519Verify?

    // pair-verify 会话状态
    private var clientXPub: ByteArray? = null
    private var clientEdPub: ByteArray? = null

    // 派生的 Control 通道密钥（当前仅用于日志/完整性，反馈流数据不处理）
    private var controlReadKey: ByteArray? = null
    private var controlWriteKey: ByteArray? = null

    init {
        val p = try {
            Ed25519Sign.KeyPair.newKeyPair()
        } catch (e: Exception) {
            TvLog.e(TAG, "Ed25519 密钥生成失败", e)
            null
        }
        edPair = p
        serverEdVerifier = if (p == null) null else Ed25519Verify(p.publicKey)
    }

    fun edPublicKey(): ByteArray = edPair?.publicKey ?: ByteArray(32)

    fun isReady(): Boolean = edPair != null

    /** pair-setup：返回响应 bplist（RS）。 */
    fun handlePairSetup(): ByteArray? {
        if (!isReady()) return null
        val resp = HashMap<String, Any?>()
        resp["request"] = "RS"
        resp["response"] = "RS"
        resp["pk"] = edPublicKey()
        TvLog.i(TAG, "pair-setup 完成")
        return BplistWriter.write(resp)
    }

    /**
     * pair-verify：自动识别消息 1（含 pk/ed）与消息 3（含 signature）。
     * 消息 1 → 返回响应 bplist；消息 3 → 校验客户端签名，合法返回 null（无需响应体）。
     */
    fun handlePairVerify(reqBody: ByteArray?): ByteArray? {
        if (!isReady()) return null
        val req = Bplist.parse(reqBody)
        if (req == null) {
            TvLog.w(TAG, "pair-verify 请求不是合法 bplist")
            return null
        }
        val sig = asBytes(req["signature"])
        if (sig != null) {
            verifyClientSignature(sig)
            return null // 校验失败也让流程继续（镜像能否建立由客户端决定）
        }

        val pk = asBytes(req["pk"])
        val ed = asBytes(req["ed"])
        if (pk == null || pk.size != 32) {
            TvLog.w(TAG, "pair-verify 缺少 pk")
            return null
        }
        clientXPub = pk
        clientEdPub = ed
        try {
            // 服务器签名：Ed25519(serverXPub || clientXPub)
            val msg = ByteArray(serverXPub.size + pk.size)
            System.arraycopy(serverXPub, 0, msg, 0, serverXPub.size)
            System.arraycopy(pk, 0, msg, serverXPub.size, pk.size)
            val signer = Ed25519Sign(edPair!!.privateKey)
            val edSig = signer.sign(msg)

            val resp = HashMap<String, Any?>()
            resp["request"] = "PV"
            resp["response"] = "PV"
            resp["pk"] = serverXPub
            resp["ed_sig"] = edSig
            deriveSessionKeys()
            TvLog.i(TAG, "pair-verify 消息1已响应（" + (if (ed != null) "ed 模式" else "legacy 模式") + "）")
            return BplistWriter.write(resp)
        } catch (e: Exception) {
            TvLog.e(TAG, "pair-verify 处理失败", e)
            return null
        }
    }

    private fun verifyClientSignature(sig: ByteArray): Boolean {
        val edPub = clientEdPub ?: return false
        val xPub = clientXPub ?: return false
        return try {
            val msg = ByteArray(xPub.size + serverXPub.size)
            System.arraycopy(xPub, 0, msg, 0, xPub.size)
            System.arraycopy(serverXPub, 0, msg, xPub.size, serverXPub.size)
            Ed25519Verify(edPub).verify(sig, msg)
            TvLog.i(TAG, "pair-verify 客户端签名校验通过，配对成功")
            true
        } catch (e: Exception) {
            TvLog.w(TAG, "pair-verify 客户端签名校验失败（继续尝试）")
            false
        }
    }

    /** X25519 共享密钥 + HKDF-SHA256("Control-Salt") 派生读写密钥。 */
    private fun deriveSessionKeys() {
        try {
            val pub = clientXPub ?: return
            val shared = X25519.computeSharedSecret(serverXPriv, pub)
            controlWriteKey = hkdf(shared, "Control-Salt", "Control-Write-IV", 32)
            controlReadKey = hkdf(shared, "Control-Salt", "Control-Read-IV", 32)
            TvLog.d(TAG, "Control 会话密钥已派生")
        } catch (e: Exception) {
            TvLog.w(TAG, "会话密钥派生失败", e)
        }
    }

    companion object {
        private const val TAG = "AirplayPairing"

        fun hkdf(ikm: ByteArray, salt: String, info: String, len: Int): ByteArray {
            return try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(salt.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
                val prk = mac.doFinal(ikm)
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(info.toByteArray(StandardCharsets.UTF_8))
                val okm = mac.doFinal(byteArrayOf(1))
                if (okm.size >= len) okm.copyOf(len) else okm
            } catch (e: Exception) {
                throw RuntimeException(e)
            }
        }

        fun asBytes(o: Any?): ByteArray? {
            if (o is ByteArray) return o
            if (o is String) return o.toByteArray(StandardCharsets.UTF_8)
            return null
        }
    }
}
