package com.tvcast.util;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简二进制 plist（bplist00）解析器。
 * 仅支持 AirPlay /play 请求中出现的类型：dict / array / string / integer / real / data / bool。
 * 用于从 iPhone 推送的 AirPlay 请求体中提取视频 URL（键 "Content-Location" 或 "url"）。
 */
public final class Bplist {

    private Bplist() {}

    private DataInputStream in;
    private int offsetSize;
    private int refSize;
    private long numObjects;
    private long offsetTableOffset;
    private byte[] data;

    public static Map<String, Object> parse(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 40) return null;
        String magic = new String(bytes, 0, 8);
        if (!magic.startsWith("bplist0")) return null;
        Bplist p = new Bplist();
        p.data = bytes;
        p.in = new DataInputStream(new ByteArrayInputStream(bytes));
        DataInputStream t = new DataInputStream(new ByteArrayInputStream(
                bytes, bytes.length - 32, 32));
        t.skipBytes(5);          // unused
        t.skipBytes(1);          // sort version
        p.offsetSize = t.readUnsignedByte();
        p.refSize = t.readUnsignedByte();
        p.numObjects = t.readLong();
        t.readLong();            // top object index
        p.offsetTopTableOffset = t.readLong();

        DataInputStream t2 = new DataInputStream(new ByteArrayInputStream(
                bytes, bytes.length - 32, 32));
        t2.skipBytes(8);
        long topIndex = t2.readLong();
        t2.readLong();
        Object top = p.object((int) topIndex);
        if (top instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) top;
            return map;
        }
        return null;
    }

    private long offsetOf(int index) throws IOException {
        DataInputStream o = new DataInputStream(new ByteArrayInputStream(
                data, (int) (offsetTableOffset + (long) index * offsetSize), offsetSize));
        long v = 0;
        for (int i = 0; i < offsetSize; i++) v = (v << 8) | (o.readUnsignedByte() & 0xFF);
        return v;
    }

    /** 解析索引指向的对象。 */
    private Object object(int index) throws IOException {
        long off = offsetOf(index);
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(
                data, (int) off, data.length - (int) off));
        return readObject(d);
    }

    private Object readObject(DataInputStream d) throws IOException {
        int marker = d.readUnsignedByte();
        int type = marker >> 4;
        int info = marker & 0x0F;

        switch (type) {
            case 0x0:
                if (info == 0x0) return null;         // null
                if (info == 0x8) return Boolean.FALSE;
                if (info == 0x9) return Boolean.TRUE;
                if (info == 0xF) return null;         // fill
                return null;
            case 0x1: { // 整数：2^info 字节
                int n = 1 << info;
                long v = 0;
                for (int i = 0; i < n; i++) v = (v << 8) | (d.readUnsignedByte() & 0xFF);
                return v;
            }
            case 0x2: { // 浮点
                int n = 1 << info;
                if (n == 4) return d.readFloat();
                if (n == 8) return d.readDouble();
                d.skipBytes(n);
                return 0L;
            }
            case 0x3: { // 日期
                d.skipBytes(8);
                return null;
            }
            case 0x4: { // data
                int len = info == 0xF ? (int) readIntObject(d) : info;
                byte[] buf = new byte[len];
                d.readFully(buf);
                return buf;
            }
            case 0x5: { // ASCII 字符串
                int len = info == 0xF ? (int) readIntObject(d) : info;
                byte[] buf = new byte[len];
                d.readFully(buf);
                return new String(buf, "UTF-8");
            }
            case 0x6: { // UTF-16BE 字符串
                int chars = info == 0xF ? (int) readIntObject(d) : info;
                byte[] buf = new byte[chars * 2];
                d.readFully(buf);
                return new String(buf, "UTF-16BE");
            }
            case 0x8: { // UID
                int n = info + 1;
                long v = 0;
                for (int i = 0; i < n; i++) v = (v << 8) | (d.readUnsignedByte() & 0xFF);
                return v;
            }
            case 0xA: { // 数组
                int count = info == 0xF ? (int) readIntObject(d) : info;
                int[] refs = readRefs(d, count);
                List<Object> list = new ArrayList<>(count);
                for (int r : refs) list.add(object(r));
                return list;
            }
            case 0xD: { // 字典
                int count = info == 0xF ? (int) readIntObject(d) : info;
                int[] keyRefs = readRefs(d, count);
                int[] valRefs = readRefs(d, count);
                Map<String, Object> map = new LinkedHashMap<>(count * 2);
                for (int i = 0; i < count; i++) {
                    Object k = object(keyRefs[i]);
                    Object v = object(valRefs[i]);
                    if (k instanceof String) map.put((String) k, v);
                }
                return map;
            }
            default:
                throw new IOException("不支持的 plist 对象类型: 0x" + Integer.toHexString(marker));
        }
    }

    private long readIntObject(DataInputStream d) throws IOException {
        int marker = d.readUnsignedByte();
        if ((marker >> 4) != 0x1) throw new IOException("期望整数对象");
        int n = 1 << (marker & 0x0F);
        long v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (d.readUnsignedByte() & 0xFF);
        return v;
    }

    private int[] readRefs(DataInputStream d, int count) throws IOException {
        int[] refs = new int[count];
        for (int i = 0; i < count; i++) {
            long v = 0;
            for (int j = 0; j < refSize; j++) v = (v << 8) | (d.readUnsignedByte() & 0xFF);
            refs[i] = (int) v;
        }
        return refs;
    }
}
