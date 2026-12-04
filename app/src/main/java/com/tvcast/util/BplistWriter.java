package com.tvcast.util;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 极简二进制 plist（bplist00）序列化器：仅支持 String -> String / byte[] 的扁平 dict。
 * 用于 AirPlay pair-setup / pair-verify 响应。
 */
public final class BplistWriter {

    /** 序列化扁平 dict（值只允许 String 或 byte[]）。 */
    public static byte[] write(Map<String, Object> dict) {
        // 对象表：先 key 后 value，按 dict 遍历顺序
        List<Object> objs = new ArrayList<>();
        List<Integer> keyRefs = new ArrayList<>();
        List<Integer> valRefs = new ArrayList<>();
        for (Map.Entry<String, Object> e : dict.entrySet()) {
            keyRefs.add(objs.size());
            objs.add(e.getKey());
            valRefs.add(objs.size());
            objs.add(e.getValue());
        }
        int n = objs.size();

        // 编码每个对象（引用大小未知，先用索引占位，最后统一编码）
        int refSize = n < 256 ? 1 : (n < 65536 ? 2 : 4);
        List<byte[]> encoded = new ArrayList<>(n);
        long[] offsets = new long[n];
        long objectTableOffset = 8 + 1; // header(8) 之后即对象表

        long offsetAcc = objectTableOffset;
        for (int i = 0; i < n; i++) {
            offsets[i] = offsetAcc;
            byte[] enc = encodeObject(objs.get(i), i, refSize, objs);
            encoded.add(enc);
            offsetAcc += enc.length;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write("bplist00".getBytes("UTF-8"));
            for (int i = 0; i < n; i++) {
                out.write(encoded.get(i));
            }
            // offset 表
            int offsetSize = (offsetAcc >= 0x1000000) ? 4 : (offsetAcc >= 0x10000 ? 3 : (offsetAcc >= 0x100 ? 2 : 1));
            for (int i = 0; i < n; i++) {
                out.write(writeInt(offsets[i], offsetSize));
            }
            // trailer: 5 空字节 + offsetSize + refSize + numObjects(8) + topObject(8) + offsetTableOffset(8)
            byte[] trailer = new byte[6];
            trailer[5] = (byte) offsetSize;
            // refSize 需要第 6 字节
            byte[] tr = new byte[8];
            tr[5] = (byte) offsetSize;
            tr[6] = (byte) refSize;
            out.write(tr);
            out.write(writeLong(n, 8));
            out.write(writeLong(0, 8));
            out.write(writeLong(objectTableOffset, 8));
        } catch (Exception e) {
            throw new RuntimeException("bplist 序列化失败", e);
        }
        return out.toByteArray();
    }

    private static byte[] encodeObject(Object o, int index, int refSize, List<Object> objs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try {
            if (o instanceof byte[]) {
                byte[] data = (byte[]) o;
                if (data.length < 16) {
                    b.write(0x40 | data.length);
                } else {
                    b.write(0x4F);
                    b.write(writeInt(data.length, intSize(data.length)));
                }
                b.write(data);
            } else {
                byte[] s = o.toString().getBytes("UTF-8");
                if (s.length < 16) {
                    b.write(0x60 | s.length);
                } else {
                    b.write(0x5F);
                    b.write(writeInt(s.length, intSize(s.length)));
                }
                b.write(s);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return b.toByteArray();
    }

    private static int intSize(int v) {
        return v < 256 ? 1 : (v < 65536 ? 2 : 4);
    }

    /** 大端整数（Apple 的 int 编码：首字节高位 bit=1 表示长度，如 0x11 = 2 字节）。 */
    private static byte[] writeInt(int v, int size) {
        byte[] r = new byte[size + 1];
        r[0] = (byte) (0x10 | size);
        for (int i = 0; i < size; i++) {
            r[size - i] = (byte) ((v >> (8 * i)) & 0xFF);
        }
        return r;
    }

    private static byte[] writeLong(long v, int size) {
        byte[] r = new byte[size];
        for (int i = 0; i < size; i++) {
            r[size - 1 - i] = (byte) ((v >> (8 * i)) & 0xFF);
        }
        return r;
    }
}
