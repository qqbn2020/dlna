package com.tvcast.airplay;

import java.nio.charset.StandardCharsets;

/**
 * 极简 H264 SPS 解析：从 SPS NAL 中提取分辨率（宽/高）。
 * 支持 emulation prevention 剥离、高位深 profile 的 scaling matrix 跳过、crop 计算。
 */
public final class SpsParser {

    private SpsParser() {}

    /** 返回 {width, height}，解析失败返回 null。传入 SPS NAL 负载（不含起始码，可含 1 字节 NAL 头）。 */
    public static int[] parse(byte[] sps) {
        try {
            BitReader r = new BitReader(stripEmulation(sps));
            int profileIdc = r.readBits(8);
            r.skip(8);  // constraints + reserved
            r.skip(8);  // level_idc
            r.readUe(); // sps_id

            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                    || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
                    || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                    || profileIdc == 135) {
                int chromaFormatIdc = r.readUe();
                if (chromaFormatIdc == 3) r.skip(1); // separate_colour_plane_flag
                r.readUe(); // bit_depth_luma
                r.readUe(); // bit_depth_chroma
                r.skip(1);  // qpprime_y_zero_transform_bypass
                if (r.readBit() == 1) { // seq_scaling_matrix_present_flag
                    int limit = (chromaFormatIdc != 3) ? 8 : 12;
                    for (int i = 0; i < limit; i++) {
                        if (r.readBit() == 1) skipScalingList(r, i < 6 ? 16 : 64);
                    }
                }
            }
            r.readUe(); // log2_max_frame_num_minus4
            int pocType = r.readUe();
            if (pocType == 0) {
                r.readUe();
            } else if (pocType == 1) {
                r.skip(1);
                r.readSe();
                r.readSe();
                int n = r.readUe();
                for (int i = 0; i < n; i++) r.readSe();
            }
            r.readUe(); // max_num_ref_frames
            r.skip(1);  // gaps_in_frame_num
            int picWidthMbs = r.readUe() + 1;
            int picHeightMapUnits = r.readUe() + 1;
            int frameMbsOnly = r.readBit();
            int height = picHeightMapUnits * 16 * (2 - frameMbsOnly);
            if (frameMbsOnly == 0) r.skip(1);
            r.skip(1);  // direct_8x8_inference
            int width = picWidthMbs * 16;

            if (r.readBit() == 1) { // frame_cropping_flag
                int cl = r.readUe(), cr = r.readUe(), ct = r.readUe(), cb = r.readUe();
                int chromaIdc = 1; // 近似处理：4:2:0
                int cropUnitX = 2 - (chromaIdc == 0 ? 1 : 0) * 2; // 4:4:4->1 else 2
                int cropUnitY = (chromaIdc == 0 ? 2 : chromaIdc == 1 ? 2 * (2 - frameMbsOnly) : 1);
                width -= (cl + cr) * cropUnitX;
                height -= (ct + cb) * cropUnitY;
            }
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null;
            return new int[]{width, height};
        } catch (Exception e) {
            return null;
        }
    }

    private static void skipScalingList(BitReader r, int size) {
        int lastScale = 8, nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                int delta = r.readSe();
                nextScale = (lastScale + delta + 256) % 256;
            }
            lastScale = nextScale == 0 ? lastScale : nextScale;
        }
    }

    /** 剥离 emulation prevention (00 00 03)。 */
    private static byte[] stripEmulation(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int zeros = 0;
        for (int i = 0; i < in.length; i++) {
            int b = in[i] & 0xFF;
            if (zeros == 2 && b == 3) {
                zeros = 0;
                continue;
            }
            zeros = (b == 0) ? zeros + 1 : 0;
            out.write(b);
        }
        return out.toByteArray();
    }

    private static final class BitReader {
        final byte[] data;
        int bitPos;
        final int totalBits;

        BitReader(byte[] d) {
            // 跳过 NAL 头（1 字节）如果像 NAL 头（forbidden_zero_bit=0）
            int start = 0;
            if (d.length > 1 && (d[0] & 0x80) == 0) start = 1;
            this.data = d;
            this.bitPos = start * 8;
            this.totalBits = d.length * 8;
        }

        int readBit() {
            if (bitPos >= totalBits) throw new IllegalStateException("SPS 数据不足");
            int b = (data[bitPos >> 3] >> (7 - (bitPos & 7))) & 1;
            bitPos++;
            return b;
        }

        void skip(int n) {
            for (int i = 0; i < n; i++) readBit();
        }

        int readBits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | readBit();
            return v;
        }

        int readUe() {
            int zeros = 0;
            while (readBit() == 0) {
                zeros++;
                if (zeros > 32) throw new IllegalStateException("非法 exp-golomb");
            }
            return zeros == 0 ? 0 : (1 << zeros) - 1 + readBits(zeros);
        }

        int readSe() {
            int k = readUe();
            return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2);
        }
    }
}
