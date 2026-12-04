package com.tvcast.cast;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 极简 CASTV2 protobuf 编解码（CastMessage）。
 * 字段：1 protocol_version(uint) / 2 source_id(string) / 3 destination_id(string)
 *      / 4 namespace(string) / 5 payload_type(uint) / 6 payload_utf8(string) / 7 payload_binary(bytes)
 */
public final class CastProto {

    public static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    public static final String NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    public static final String NS_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    public static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    public String protocolVersion = "CASTV2_1_0";
    public String sourceId = "";
    public String destinationId = "";
    public String namespace = "";
    public String payloadUtf8 = "";

    /** 编码为 protobuf 字节。 */
    public byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, 0); // protocol_version = CASTV2_1_0
        writeStringField(out, 2, sourceId);
        writeStringField(out, 3, destinationId);
        writeStringField(out, 4, namespace);
        writeVarintField(out, 5, 0); // payload_type = STRING
        writeStringField(out, 6, payloadUtf8);
        return out.toByteArray();
    }

    /** 解析 protobuf 字节，失败返回 null。 */
    public static CastProto parse(byte[] data) {
        try {
            CastProto m = new CastProto();
            int i = 0;
            while (i < data.length) {
                // tag
                int tag = 0, shift = 0;
                while (true) {
                    int b = data[i++] & 0xFF;
                    tag |= (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                }
                int field = tag >>> 3;
                int wire = tag & 7;
                if (wire == 0) {
                    long v = 0;
                    int s = 0;
                    while (true) {
                        int b = data[i++] & 0xFF;
                        v |= (long) (b & 0x7F) << s;
                        if ((b & 0x80) == 0) break;
                        s += 7;
                    }
                } else if (wire == 2) {
                    int len = 0, sh = 0;
                    while (true) {
                        int b = data[i++] & 0xFF;
                        len |= (b & 0x7F) << sh;
                        if ((b & 0x80) == 0) break;
                        sh += 7;
                    }
                    byte[] val = new byte[len];
                    System.arraycopy(data, i, val, 0, len);
                    i += len;
                    switch (field) {
                        case 2: m.sourceId = new String(val, StandardCharsets.UTF_8); break;
                        case 3: m.destinationId = new String(val, StandardCharsets.UTF_8); break;
                        case 4: m.namespace = new String(val, StandardCharsets.UTF_8); break;
                        case 6: m.payloadUtf8 = new String(val, StandardCharsets.UTF_8); break;
                        default: break;
                    }
                } else {
                    break; // 未知 wire 类型，停止
                }
            }
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, (field << 3) | 0);
        writeVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7F) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }
}
