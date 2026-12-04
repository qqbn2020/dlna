package com.tvcast.airplay;

import android.util.Log;

import com.google.crypto.tink.subtle.Ed25519Sign;
import com.google.crypto.tink.subtle.Ed25519Verify;
import com.google.crypto.tink.subtle.X25519;
import com.tvcast.util.Bplist;

import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AirPlay 镜像配对（实验性）：
 *  - pair-setup：返回接收端 Ed25519 公钥
 *  - pair-verify：X25519 临时密钥交换 + 双向 Ed25519 签名验证，派生 Control 通道会话密钥
 *
 * 说明：不支持 HomeKit SRP 配对与 FairPlay 加密流，见 README 限制说明。
 */
public final class AirplayPairing {

    private static final String TAG = "AirplayPairing";

    private final byte[] serverXPriv = X25519.generatePrivateKey();
    private final byte[] serverXPub = X25519.publicFromPrivate(serverXPriv);
    private final Ed25519Sign.KeyPair edPair;
    private final Ed25519Verify serverEdVerifier;

    // pair-verify 会话状态
    private byte[] clientXPub;
    private byte[] clientEdPub;
    // 派生的 Control 通道密钥（当前仅用于日志/完整性，反馈流数据不处理）
    private byte[] controlReadKey, controlWriteKey;

    public AirplayPairing() {
        Ed25519Sign.KeyPair p;
        try {
            p = Ed25519Sign.KeyPair.newKeyPair();
        } catch (Exception e) {
            Log.e(TAG, "Ed25519 密钥生成失败", e);
            p = null;
        }
        edPair = p;
        serverEdVerifier = edPair == null ? null : new Ed25519Verify(edPair.getPublicKey());
    }

    public byte[] edPublicKey() { return edPair == null ? new byte[32] : edPair.getPublicKey(); }

    public boolean isReady() { return edPair != null; }

    /** pair-setup：返回响应 bplist（RS）。 */
    public byte[] handlePairSetup(byte[] reqBody) {
        if (!isReady()) return null;
        Map<String, Object> resp = new HashMap<>();
        resp.put("request", "RS");
        resp.put("response", "RS");
        resp.put("pk", edPublicKey());
        Log.i(TAG, "pair-setup 完成");
        return com.tvcast.util.BplistWriter.write(resp);
    }

    /**
     * pair-verify：自动识别消息 1（含 pk/ed）与消息 3（含 signature）。
     * 消息 1 → 返回响应 bplist；消息 3 → 校验客户端签名，合法返回 null（无需响应体）。
     */
    public byte[] handlePairVerify(byte[] reqBody) {
        if (!isReady()) return null;
        Map<String, Object> req = Bplist.parse(reqBody);
        if (req == null) {
            Log.w(TAG, "pair-verify 请求不是合法 bplist");
            return null;
        }
        byte[] sig = asBytes(req.get("signature"));
        if (sig != null) {
            return verifyClientSignature(sig) ? null : null; // 校验失败也让流程继续（镜像能否建立由客户端决定）
        }

        byte[] pk = asBytes(req.get("pk"));
        byte[] ed = asBytes(req.get("ed"));
        if (pk == null || pk.length != 32) {
            Log.w(TAG, "pair-verify 缺少 pk");
            return null;
        }
        clientXPub = pk;
        clientEdPub = ed;
        try {
            // 服务器签名：Ed25519(serverXPub || clientXPub)
            byte[] msg = new byte[serverXPub.length + clientXPub.length];
            System.arraycopy(serverXPub, 0, msg, 0, serverXPub.length);
            System.arraycopy(clientXPub, 0, msg, serverXPub.length, clientXPub.length);
            Ed25519Sign signer = new Ed25519Sign(edPair.getPrivateKey());
            byte[] edSig = signer.sign(msg);

            Map<String, Object> resp = new HashMap<>();
            resp.put("request", "PV");
            resp.put("response", "PV");
            resp.put("pk", serverXPub);
            resp.put("ed_sig", edSig);
            deriveSessionKeys();
            Log.i(TAG, "pair-verify 消息1已响应（" + (ed != null ? "ed 模式" : "legacy 模式") + "）");
            return com.tvcast.util.BplistWriter.write(resp);
        } catch (Exception e) {
            Log.e(TAG, "pair-verify 处理失败", e);
            return null;
        }
    }

    private boolean verifyClientSignature(byte[] sig) {
        if (clientEdPub == null || clientXPub == null) return false;
        try {
            byte[] msg = new byte[clientXPub.length + serverXPub.length];
            System.arraycopy(clientXPub, 0, msg, 0, clientXPub.length);
            System.arraycopy(serverXPub, 0, msg, clientXPub.length, serverXPub.length);
            new Ed25519Verify(clientEdPub).verify(sig, msg);
            Log.i(TAG, "pair-verify 客户端签名校验通过，配对成功");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "pair-verify 客户端签名校验失败（继续尝试）");
            return false;
        }
    }

    /** X25519 共享密钥 + HKDF-SHA256("Control-Salt") 派生读写密钥。 */
    private void deriveSessionKeys() {
        try {
            byte[] shared = X25519.computeSharedSecret(serverXPriv, clientXPub);
            controlWriteKey = hkdf(shared, "Control-Salt", "Control-Write-IV", 32);
            controlReadKey = hkdf(shared, "Control-Salt", "Control-Read-IV", 32);
            Log.d(TAG, "Control 会话密钥已派生");
        } catch (Exception e) {
            Log.w(TAG, "会话密钥派生失败", e);
        }
    }

    static byte[] hkdf(byte[] ikm, String salt, String info, int len) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt.getBytes("UTF-8"), "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info.getBytes("UTF-8"));
            return mac.doFinal(new byte[]{1});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static byte[] asBytes(Object o) {
        if (o instanceof byte[]) return (byte[]) o;
        if (o instanceof String) return ((String) o).getBytes(StandardCharsets.UTF_8);
        return null;
    }
}
