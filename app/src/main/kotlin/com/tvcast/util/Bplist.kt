package com.tvcast.util

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

/**
 * 极简二进制 plist（bplist00）解析器。
 * 仅支持 AirPlay /play 请求中出现的类型：dict / array / string / integer / real / data / bool。
 * 用于从 iPhone 推送的 AirPlay 请求体中提取视频 URL（键 "Content-Location" 或 "url"）。
 */
object Bplist {

    private lateinit var data: ByteArray
    private var offsetSize = 0
    private var refSize = 0
    private var offsetTableOffset = 0L

    @Throws(IOException::class)
    fun parse(bytes: ByteArray?): Map<String, Any?>? {
        if (bytes == null || bytes.size < 40) return null
        val magic = String(bytes, 0, 8)
        if (!magic.startsWith("bplist0")) return null
        data = bytes

        val t = DataInputStream(ByteArrayInputStream(bytes, bytes.size - 32, 32))
        t.skipBytes(5)          // unused
        t.skipBytes(1)          // sort version
        offsetSize = t.readUnsignedByte()
        refSize = t.readUnsignedByte()
        t.readLong()            // numObjects
        t.readLong()            // top object index
        offsetTableOffset = t.readLong()

        val t2 = DataInputStream(ByteArrayInputStream(bytes, bytes.size - 32, 32))
        t2.skipBytes(8)
        val topIndex = t2.readLong()
        t2.readLong()
        val top = objectAt(topIndex.toInt())
        @Suppress("UNCHECKED_CAST")
        return top as? Map<String, Any?>
    }

    @Throws(IOException::class)
    private fun offsetOf(index: Int): Long {
        val o = DataInputStream(
            ByteArrayInputStream(
                data, (offsetTableOffset + index.toLong() * offsetSize).toInt(), offsetSize
            )
        )
        var v = 0L
        for (i in 0 until offsetSize) v = (v shl 8) or (o.readUnsignedByte().toLong() and 0xFFL)
        return v
    }

    /** 解析索引指向的对象。 */
    @Throws(IOException::class)
    private fun objectAt(index: Int): Any? {
        val off = offsetOf(index).toInt()
        val d = DataInputStream(ByteArrayInputStream(data, off, data.size - off))
        return readObject(d)
    }

    @Throws(IOException::class)
    private fun readObject(d: DataInputStream): Any? {
        val marker = d.readUnsignedByte()
        val type = marker shr 4
        val info = marker and 0x0F

        when (type) {
            0x0 -> {
                if (info == 0x0) return null         // null
                if (info == 0x8) return false
                if (info == 0x9) return true
                if (info == 0xF) return null         // fill
                return null
            }
            0x1 -> { // 整数：2^info 字节
                val n = 1 shl info
                var v = 0L
                for (i in 0 until n) v = (v shl 8) or (d.readUnsignedByte().toLong() and 0xFFL)
                return v
            }
            0x2 -> { // 浮点
                val n = 1 shl info
                if (n == 4) return d.readFloat()
                if (n == 8) return d.readDouble()
                d.skipBytes(n)
                return 0L
            }
            0x3 -> { // 日期
                d.skipBytes(8)
                return null
            }
            0x4 -> { // data
                val len = if (info == 0xF) readIntObject(d).toInt() else info
                val buf = ByteArray(len)
                d.readFully(buf)
                return buf
            }
            0x5 -> { // ASCII 字符串
                val len = if (info == 0xF) readIntObject(d).toInt() else info
                val buf = ByteArray(len)
                d.readFully(buf)
                return String(buf, Charsets.UTF_8)
            }
            0x6 -> { // UTF-16BE 字符串
                val chars = if (info == 0xF) readIntObject(d).toInt() else info
                val buf = ByteArray(chars * 2)
                d.readFully(buf)
                return String(buf, Charsets.UTF_16BE)
            }
            0x8 -> { // UID
                val n = info + 1
                var v = 0L
                for (i in 0 until n) v = (v shl 8) or (d.readUnsignedByte().toLong() and 0xFFL)
                return v
            }
            0xA -> { // 数组
                val count = if (info == 0xF) readIntObject(d).toInt() else info
                val refs = readRefs(d, count)
                val list = ArrayList<Any?>(count)
                for (r in refs) list.add(objectAt(r))
                return list
            }
            0xD -> { // 字典
                val count = if (info == 0xF) readIntObject(d).toInt() else info
                val keyRefs = readRefs(d, count)
                val valRefs = readRefs(d, count)
                val map = LinkedHashMap<String, Any?>(count * 2)
                for (i in 0 until count) {
                    val k = objectAt(keyRefs[i])
                    val v = objectAt(valRefs[i])
                    if (k is String) map[k] = v
                }
                return map
            }
            else -> throw IOException("不支持的 plist 对象类型: 0x" + Integer.toHexString(marker))
        }
    }

    @Throws(IOException::class)
    private fun readIntObject(d: DataInputStream): Long {
        val marker = d.readUnsignedByte()
        if ((marker shr 4) != 0x1) throw IOException("期望整数对象")
        val n = 1 shl (marker and 0x0F)
        var v = 0L
        for (i in 0 until n) v = (v shl 8) or (d.readUnsignedByte().toLong() and 0xFFL)
        return v
    }

    @Throws(IOException::class)
    private fun readRefs(d: DataInputStream, count: Int): IntArray {
        val refs = IntArray(count)
        for (i in 0 until count) {
            var v = 0L
            for (j in 0 until refSize) v = (v shl 8) or (d.readUnsignedByte().toLong() and 0xFFL)
            refs[i] = v.toInt()
        }
        return refs
    }
}
