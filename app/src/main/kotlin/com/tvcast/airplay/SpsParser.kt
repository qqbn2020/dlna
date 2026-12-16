package com.tvcast.airplay

import java.io.ByteArrayOutputStream

/**
 * 极简 H264 SPS 解析：从 SPS NAL 中提取分辨率（宽/高）。
 * 支持 emulation prevention 剥离、高位深 profile 的 scaling matrix 跳过、crop 计算。
 */
object SpsParser {

    /** 返回 [width, height]，解析失败返回 null。传入 SPS NAL 负载（不含起始码，可含 1 字节 NAL 头）。 */
    fun parse(sps: ByteArray): IntArray? {
        return try {
            val r = BitReader(stripEmulation(sps))
            val profileIdc = r.readBits(8)
            r.skip(8)  // constraints + reserved
            r.skip(8)  // level_idc
            r.readUe() // sps_id

            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
                || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                || profileIdc == 135
            ) {
                val chromaFormatIdc = r.readUe()
                if (chromaFormatIdc == 3) r.skip(1) // separate_colour_plane_flag
                r.readUe() // bit_depth_luma
                r.readUe() // bit_depth_chroma
                r.skip(1)  // qpprime_y_zero_transform_bypass
                if (r.readBit() == 1) { // seq_scaling_matrix_present_flag
                    val limit = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until limit) {
                        if (r.readBit() == 1) skipScalingList(r, if (i < 6) 16 else 64)
                    }
                }
            }
            r.readUe() // log2_max_frame_num_minus4
            val pocType = r.readUe()
            if (pocType == 0) {
                r.readUe()
            } else if (pocType == 1) {
                r.skip(1)
                r.readSe()
                r.readSe()
                val n = r.readUe()
                for (i in 0 until n) r.readSe()
            }
            r.readUe() // max_num_ref_frames
            r.skip(1)  // gaps_in_frame_num
            val picWidthMbs = r.readUe() + 1
            val picHeightMapUnits = r.readUe() + 1
            val frameMbsOnly = r.readBit()
            var height = picHeightMapUnits * 16 * (2 - frameMbsOnly)
            if (frameMbsOnly == 0) r.skip(1)
            r.skip(1)  // direct_8x8_inference
            var width = picWidthMbs * 16

            if (r.readBit() == 1) { // frame_cropping_flag
                val cl = r.readUe()
                val cr = r.readUe()
                val ct = r.readUe()
                val cb = r.readUe()
                val chromaIdc = 1 // 近似处理：4:2:0
                val cropUnitX = 2 - (if (chromaIdc == 0) 1 else 0) * 2 // 4:4:4->1 else 2
                val cropUnitY = if (chromaIdc == 0) 2 else if (chromaIdc == 1) 2 * (2 - frameMbsOnly) else 1
                width -= (cl + cr) * cropUnitX
                height -= (ct + cb) * cropUnitY
            }
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null
            intArrayOf(width, height)
        } catch (e: Exception) {
            null
        }
    }

    private fun skipScalingList(r: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val delta = r.readSe()
                nextScale = (lastScale + delta + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    /** 剥离 emulation prevention (00 00 03)。 */
    private fun stripEmulation(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var zeros = 0
        for (b0 in input) {
            val b = b0.toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                continue
            }
            zeros = if (b == 0) zeros + 1 else 0
            out.write(b)
        }
        return out.toByteArray()
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos: Int
        private val totalBits = data.size * 8

        init {
            // 跳过 NAL 头（1 字节）如果像 NAL 头（forbidden_zero_bit=0）
            val start = if (data.size > 1 && (data[0].toInt() and 0x80) == 0) 1 else 0
            bitPos = start * 8
        }

        fun readBit(): Int {
            if (bitPos >= totalBits) throw IllegalStateException("SPS 数据不足")
            val b = (data[bitPos shr 3].toInt() shr (7 - (bitPos and 7))) and 1
            bitPos++
            return b
        }

        fun skip(n: Int) {
            for (i in 0 until n) readBit()
        }

        fun readBits(n: Int): Int {
            var v = 0
            for (i in 0 until n) v = (v shl 1) or readBit()
            return v
        }

        fun readUe(): Int {
            var zeros = 0
            while (readBit() == 0) {
                zeros++
                if (zeros > 32) throw IllegalStateException("非法 exp-golomb")
            }
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + readBits(zeros)
        }

        fun readSe(): Int {
            val k = readUe()
            return if ((k and 1) == 1) (k + 1) / 2 else -(k / 2)
        }
    }
}
