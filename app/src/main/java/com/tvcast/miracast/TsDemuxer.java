package com.tvcast.miracast;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * MPEG2-TS 解复用器：从 RTP 载荷（188 字节 TS 包流）中提取 H264 Annex-B 访问单元。
 * 逐 TS 包处理：PAT/PMT 解析 → PES 重组 → NAL 扫描 → 按 first_slice/AUD 切分访问单元。
 */
public final class TsDemuxer {

    public interface FrameCallback {
        /** 收到一帧（Annex-B，可含多个 NAL，通常以 SPS/PPS/IDR 开头）。 */
        void onFrame(byte[] annexb);
    }

    private static final int TS_PACKET = 188;

    private int pmtPid = -1;
    private int videoPid = -1;
    private boolean sawPmt = false;

    private final ByteArrayOutputStream pesAccum = new ByteArrayOutputStream();
    private boolean pesStarted = false;

    private final ByteArrayOutputStream au = new ByteArrayOutputStream();
    private boolean auHasData = false;

    private final FrameCallback callback;

    public TsDemuxer(FrameCallback callback) {
        this.callback = callback;
    }

    /** 喂入 RTP 载荷（可能包含一个或多个 TS 包）。 */
    public void feed(byte[] data, int offset, int length) {
        int pos = offset;
        int end = offset + length;
        while (pos + TS_PACKET <= end) {
            if ((data[pos] & 0xFF) == 0x47) {
                handleTsPacket(data, pos);
                pos += TS_PACKET;
            } else {
                pos++;
            }
        }
    }

    private void handleTsPacket(byte[] d, int p) {
        int pid = ((d[p + 1] & 0x1F) << 8) | (d[p + 2] & 0xFF);
        boolean pusi = (d[p + 1] & 0x40) != 0;
        int afc = (d[p + 3] >> 4) & 0x3;

        if (afc == 0 || afc == 2) return; // 无载荷
        int payloadStart = p + 4;
        if (afc == 3) {
            int afLen = d[p + 4] & 0xFF;
            payloadStart = p + 5 + afLen;
        }
        if (payloadStart >= p + TS_PACKET) return;

        if (pid == 0) {
            if (pusi) parsePat(d, payloadStart, p + TS_PACKET);
        } else if (pid == pmtPid) {
            if (pusi) parsePmt(d, payloadStart, p + TS_PACKET);
        } else if (pid == videoPid && videoPid > 0) {
            handleVideoTs(d, payloadStart, p + TS_PACKET, pusi);
        }
    }

    private void parsePat(byte[] d, int s, int e) {
        try {
            int pointer = d[s] & 0xFF;
            int pos = s + 1 + pointer;
            if (pos + 8 > e) return;
            int sectionLen = (((d[pos + 1] & 0x0F) << 8) | (d[pos + 2] & 0xFF)) & 0x0FFF;
            int tableEnd = pos + 3 + sectionLen - 4;
            int cur = pos + 8;
            while (cur + 4 <= tableEnd && cur + 4 <= e) {
                int programNum = ((d[cur] & 0xFF) << 8) | (d[cur + 1] & 0xFF);
                int p = ((d[cur + 2] & 0x1F) << 8) | (d[cur + 3] & 0xFF);
                if (programNum != 0 && pmtPid < 0) {
                    pmtPid = p;
                    break;
                }
                cur += 4;
            }
        } catch (Exception ignored) {}
    }

    private void parsePmt(byte[] d, int s, int e) {
        try {
            int pointer = d[s] & 0xFF;
            int pos = s + 1 + pointer;
            if (pos + 12 > e) return;
            int sectionLen = (((d[pos + 1] & 0x0F) << 8) | (d[pos + 2] & 0xFF)) & 0x0FFF;
            int tableEnd = pos + 3 + sectionLen - 4;
            int programInfoLen = (((d[pos + 10] & 0x0F) << 8) | (d[pos + 11] & 0xFF)) & 0x03FF;
            int cur = pos + 12 + programInfoLen;
            while (cur + 5 <= tableEnd && cur + 5 <= e) {
                int streamType = d[cur] & 0xFF;
                int elemPid = ((d[cur + 1] & 0x1F) << 8) | (d[cur + 2] & 0xFF);
                if (streamType == 0x1B) { // H264
                    videoPid = elemPid;
                    sawPmt = true;
                    return;
                }
                int esLen = ((d[cur + 3] & 0x0F) << 8) | (d[cur + 4] & 0xFF);
                cur += 5 + esLen;
            }
        } catch (Exception ignored) {}
    }

    private void handleVideoTs(byte[] d, int s, int e, boolean pusi) {
        if (pusi) {
            // 结束上一个 PES，开始新 PES
            flushPes();
            pesAccum.reset();
            int pos = s;
            if (pos + 9 <= e && (d[pos] & 0xFF) == 0 && (d[pos + 1] & 0xFF) == 0 && (d[pos + 2] & 0xFF) == 1) {
                int headerLen = d[pos + 8] & 0xFF;
                pos += 9 + headerLen;
                pesStarted = true;
            }
            if (pesStarted && pos < e) {
                pesAccum.write(d, pos, e - pos);
            }
        } else if (pesStarted) {
            pesAccum.write(d, s, e - s);
        }
    }

    /** 把累积的 PES 载荷交给 NAL 扫描。 */
    private void flushPes() {
        if (!pesStarted) return;
        byte[] payload = pesAccum.toByteArray();
        pesAccum.reset();
        pesStarted = false;
        if (payload.length > 0) scanNals(payload);
    }

    // NAL 扫描 + 访问单元切分
    private byte[] carry = new byte[0];

    private void scanNals(byte[] data) {
        byte[] all = carry.length == 0 ? data : concat(carry, data);
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        int i = 0;
        int lastStart = -1;
        while (i < all.length) {
            int sc = -1, scLen = 0;
            if (i + 3 <= all.length && all[i] == 0 && all[i + 1] == 0 && all[i + 2] == 1) {
                sc = i; scLen = 3;
            } else if (i + 4 <= all.length && all[i] == 0 && all[i + 1] == 0 && all[i + 2] == 0 && all[i + 3] == 1) {
                sc = i; scLen = 4;
            }
            if (sc >= 0) {
                if (lastStart >= 0) {
                    starts.add(lastStart);
                    ends.add(sc);
                }
                lastStart = sc;
                i += scLen;
            } else {
                i++;
            }
        }

        if (starts.isEmpty()) {
            carry = all.length > 1024 * 1024 ? new byte[0] : all;
            return;
        }
        // 最后一个起始码开始的 NAL 可能未完整，留下次拼接
        carry = Arrays.copyOfRange(all, starts.get(starts.size() - 1), all.length);
        for (int k = 0; k < starts.size(); k++) {
            handleNal(Arrays.copyOfRange(all, starts.get(k), ends.get(k)));
        }
    }

    private void handleNal(byte[] nalWithSc) {
        int hdr = 0;
        while (hdr < nalWithSc.length && nalWithSc[hdr] == 0) hdr++;
        hdr += 1;
        if (hdr >= nalWithSc.length) return;
        int type = nalWithSc[hdr] & 0x1F;

        boolean boundary = false;
        if (type == 9) {
            boundary = auHasData;
        } else if ((type == 1 || type == 5) && hdr + 2 < nalWithSc.length) {
            // first_slice_in_pic_flag：slice NAL 第 3 字节最高位
            boundary = (nalWithSc[hdr + 2] & 0x80) != 0 && auHasData;
        }

        if (boundary && auHasData) {
            byte[] frame = au.toByteArray();
            au.reset();
            auHasData = false;
            if (frame.length > 4) callback.onFrame(frame);
        }
        try {
            au.write(nalWithSc);
            auHasData = true;
        } catch (Exception ignored) {}
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
