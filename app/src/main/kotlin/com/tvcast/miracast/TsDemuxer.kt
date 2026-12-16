package com.tvcast.miracast

import java.io.ByteArrayOutputStream

/**
 * MPEG2-TS 解复用器：从 RTP 载荷（188 字节 TS 包流）中提取 H264 Annex-B 访问单元。
 * 逐 TS 包处理：PAT/PMT 解析 → PES 重组 → NAL 扫描 → 按 first_slice/AUD 切分访问单元。
 */
class TsDemuxer(private val callback: FrameCallback) {

    fun interface FrameCallback {
        /** 收到一帧（Annex-B，可含多个 NAL，通常以 SPS/PPS/IDR 开头）。 */
        fun onFrame(annexb: ByteArray)
    }

    private var pmtPid = -1
    private var videoPid = -1
    private var sawPmt = false

    private val pesAccum = ByteArrayOutputStream()
    private var pesStarted = false

    private val au = ByteArrayOutputStream()
    private var auHasData = false

    // NAL 扫描 + 访问单元切分
    private var carry = ByteArray(0)

    /** 喂入 RTP 载荷（可能包含一个或多个 TS 包）。 */
    fun feed(data: ByteArray, offset: Int, length: Int) {
        var pos = offset
        val end = offset + length
        while (pos + TS_PACKET <= end) {
            if ((data[pos].toInt() and 0xFF) == 0x47) {
                handleTsPacket(data, pos)
                pos += TS_PACKET
            } else {
                pos++
            }
        }
    }

    private fun handleTsPacket(d: ByteArray, p: Int) {
        val pid = ((d[p + 1].toInt() and 0x1F) shl 8) or (d[p + 2].toInt() and 0xFF)
        val pusi = (d[p + 1].toInt() and 0x40) != 0
        val afc = (d[p + 3].toInt() shr 4) and 0x3

        if (afc == 0 || afc == 2) return // 无载荷
        var payloadStart = p + 4
        if (afc == 3) {
            val afLen = d[p + 4].toInt() and 0xFF
            payloadStart = p + 5 + afLen
        }
        if (payloadStart >= p + TS_PACKET) return

        if (pid == 0) {
            if (pusi) parsePat(d, payloadStart, p + TS_PACKET)
        } else if (pid == pmtPid) {
            if (pusi) parsePmt(d, payloadStart, p + TS_PACKET)
        } else if (pid == videoPid && videoPid > 0) {
            handleVideoTs(d, payloadStart, p + TS_PACKET, pusi)
        }
    }

    private fun parsePat(d: ByteArray, s: Int, e: Int) {
        try {
            val pointer = d[s].toInt() and 0xFF
            val pos = s + 1 + pointer
            if (pos + 8 > e) return
            val sectionLen = (((d[pos + 1].toInt() and 0x0F) shl 8) or (d[pos + 2].toInt() and 0xFF)) and 0x0FFF
            val tableEnd = pos + 3 + sectionLen - 4
            var cur = pos + 8
            while (cur + 4 <= tableEnd && cur + 4 <= e) {
                val programNum = ((d[cur].toInt() and 0xFF) shl 8) or (d[cur + 1].toInt() and 0xFF)
                val p = ((d[cur + 2].toInt() and 0x1F) shl 8) or (d[cur + 3].toInt() and 0xFF)
                if (programNum != 0 && pmtPid < 0) {
                    pmtPid = p
                    break
                }
                cur += 4
            }
        } catch (ignored: Exception) {
        }
    }

    private fun parsePmt(d: ByteArray, s: Int, e: Int) {
        try {
            val pointer = d[s].toInt() and 0xFF
            val pos = s + 1 + pointer
            if (pos + 12 > e) return
            val sectionLen = (((d[pos + 1].toInt() and 0x0F) shl 8) or (d[pos + 2].toInt() and 0xFF)) and 0x0FFF
            val tableEnd = pos + 3 + sectionLen - 4
            val programInfoLen = (((d[pos + 10].toInt() and 0x0F) shl 8) or (d[pos + 11].toInt() and 0xFF)) and 0x03FF
            var cur = pos + 12 + programInfoLen
            while (cur + 5 <= tableEnd && cur + 5 <= e) {
                val streamType = d[cur].toInt() and 0xFF
                val elemPid = ((d[cur + 1].toInt() and 0x1F) shl 8) or (d[cur + 2].toInt() and 0xFF)
                if (streamType == 0x1B) { // H264
                    videoPid = elemPid
                    sawPmt = true
                    return
                }
                val esLen = ((d[cur + 3].toInt() and 0x0F) shl 8) or (d[cur + 4].toInt() and 0xFF)
                cur += 5 + esLen
            }
        } catch (ignored: Exception) {
        }
    }

    private fun handleVideoTs(d: ByteArray, s: Int, e: Int, pusi: Boolean) {
        if (pusi) {
            // 结束上一个 PES，开始新 PES
            flushPes()
            pesAccum.reset()
            var pos = s
            if (pos + 9 <= e && (d[pos].toInt() and 0xFF) == 0 && (d[pos + 1].toInt() and 0xFF) == 0
                && (d[pos + 2].toInt() and 0xFF) == 1
            ) {
                val headerLen = d[pos + 8].toInt() and 0xFF
                pos += 9 + headerLen
                pesStarted = true
            }
            if (pesStarted && pos < e) {
                pesAccum.write(d, pos, e - pos)
            }
        } else if (pesStarted) {
            pesAccum.write(d, s, e - s)
        }
    }

    /** 把累积的 PES 载荷交给 NAL 扫描。 */
    private fun flushPes() {
        if (!pesStarted) return
        val payload = pesAccum.toByteArray()
        pesAccum.reset()
        pesStarted = false
        if (payload.isNotEmpty()) scanNals(payload)
    }

    private fun scanNals(data: ByteArray) {
        val all = if (carry.isEmpty()) data else concat(carry, data)
        val starts = ArrayList<Int>()
        val ends = ArrayList<Int>()
        var i = 0
        var lastStart = -1
        while (i < all.size) {
            var sc = -1
            var scLen = 0
            if (i + 3 <= all.size && all[i].toInt() == 0 && all[i + 1].toInt() == 0 && all[i + 2].toInt() == 1) {
                sc = i
                scLen = 3
            } else if (i + 4 <= all.size && all[i].toInt() == 0 && all[i + 1].toInt() == 0
                && all[i + 2].toInt() == 0 && all[i + 3].toInt() == 1
            ) {
                sc = i
                scLen = 4
            }
            if (sc >= 0) {
                if (lastStart >= 0) {
                    starts.add(lastStart)
                    ends.add(sc)
                }
                lastStart = sc
                i += scLen
            } else {
                i++
            }
        }

        if (starts.isEmpty()) {
            carry = if (all.size > 1024 * 1024) ByteArray(0) else all
            return
        }
        // 最后一个起始码开始的 NAL 可能未完整，留下次拼接
        carry = all.copyOfRange(starts[starts.size - 1], all.size)
        for (k in starts.indices) {
            handleNal(all.copyOfRange(starts[k], ends[k]))
        }
    }

    private fun handleNal(nalWithSc: ByteArray) {
        var hdr = 0
        while (hdr < nalWithSc.size && nalWithSc[hdr].toInt() == 0) hdr++
        hdr += 1
        if (hdr >= nalWithSc.size) return
        val type = nalWithSc[hdr].toInt() and 0x1F

        var boundary = false
        if (type == 9) {
            boundary = auHasData
        } else if ((type == 1 || type == 5) && hdr + 2 < nalWithSc.size) {
            // first_slice_in_pic_flag：slice NAL 第 3 字节最高位
            boundary = (nalWithSc[hdr + 2].toInt() and 0x80) != 0 && auHasData
        }

        if (boundary && auHasData) {
            val frame = au.toByteArray()
            au.reset()
            auHasData = false
            if (frame.size > 4) callback.onFrame(frame)
        }
        try {
            au.write(nalWithSc)
            auHasData = true
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TS_PACKET = 188

        private fun concat(a: ByteArray, b: ByteArray): ByteArray {
            val r = ByteArray(a.size + b.size)
            System.arraycopy(a, 0, r, 0, a.size)
            System.arraycopy(b, 0, r, a.size, b.size)
            return r
        }
    }
}
