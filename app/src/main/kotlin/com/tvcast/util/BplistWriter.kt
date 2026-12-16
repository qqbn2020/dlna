package com.tvcast.util

import java.io.ByteArrayOutputStream

/**
 * 极简二进制 plist（bplist00）序列化器：仅支持 String -> String / byte[] 的扁平 dict。
 * 用于 AirPlay pair-setup / pair-verify 响应。
 */
object BplistWriter {

    /** 序列化扁平 dict（值只允许 String 或 byte[]）。 */
    fun write(dict: Map<String, Any?>): ByteArray {
        // 对象表：先 key 后 value，按 dict 遍历顺序
        val objs = ArrayList<Any?>()
        val keyRefs = ArrayList<Int>()
        val valRefs = ArrayList<Int>()
        for (e in dict.entries) {
            keyRefs.add(objs.size)
            objs.add(e.key)
            valRefs.add(objs.size)
            objs.add(e.value)
        }
        val n = objs.size

        // 编码每个对象（引用大小未知，先用索引占位，最后统一编码）
        val refSize = if (n < 256) 1 else if (n < 65536) 2 else 4
        val encoded = ArrayList<ByteArray>(n)
        val offsets = LongArray(n)
        val objectTableOffset = 8L + 1 // header(8) 之后即对象表

        var offsetAcc = objectTableOffset
        for (i in 0 until n) {
            offsets[i] = offsetAcc
            val enc = encodeObject(objs[i])
            encoded.add(enc)
            offsetAcc += enc.size
        }

        val out = ByteArrayOutputStream()
        try {
            out.write("bplist00".toByteArray(Charsets.UTF_8))
            for (i in 0 until n) {
                out.write(encoded[i])
            }
            // offset 表
            val offsetSize = if (offsetAcc >= 0x1000000) 4
            else if (offsetAcc >= 0x10000) 3
            else if (offsetAcc >= 0x100) 2
            else 1
            for (i in 0 until n) {
                out.write(writeInt(offsets[i], offsetSize))
            }
            // trailer: 5 空字节 + offsetSize + refSize + numObjects(8) + topObject(8) + offsetTableOffset(8)
            val tr = ByteArray(8)
            tr[5] = offsetSize.toByte()
            tr[6] = refSize.toByte()
            out.write(tr)
            out.write(writeLong(n.toLong(), 8))
            out.write(writeLong(0, 8))
            out.write(writeLong(objectTableOffset, 8))
        } catch (e: Exception) {
            throw RuntimeException("bplist 序列化失败", e)
        }
        return out.toByteArray()
    }

    private fun encodeObject(o: Any?): ByteArray {
        val b = ByteArrayOutputStream()
        try {
            if (o is ByteArray) {
                if (o.size < 16) {
                    b.write(0x40 or o.size)
                } else {
                    b.write(0x4F)
                    b.write(writeInt(o.size.toLong(), intSize(o.size)))
                }
                b.write(o)
            } else {
                val s = o.toString().toByteArray(Charsets.UTF_8)
                if (s.size < 16) {
                    b.write(0x60 or s.size)
                } else {
                    b.write(0x5F)
                    b.write(writeInt(s.size.toLong(), intSize(s.size)))
                }
                b.write(s)
            }
        } catch (e: Exception) {
            throw RuntimeException(e)
        }
        return b.toByteArray()
    }

    private fun intSize(v: Int): Int = if (v < 256) 1 else if (v < 65536) 2 else 4

    /** 大端整数（Apple 的 int 编码：首字节高位 bit=1 表示长度，如 0x11 = 2 字节）。 */
    private fun writeInt(v: Long, size: Int): ByteArray {
        val r = ByteArray(size + 1)
        r[0] = (0x10 or size).toByte()
        for (i in 0 until size) {
            r[size - i] = ((v shr (8 * i)) and 0xFFL).toByte()
        }
        return r
    }

    private fun writeLong(v: Long, size: Int): ByteArray {
        val r = ByteArray(size)
        for (i in 0 until size) {
            r[size - 1 - i] = ((v shr (8 * i)) and 0xFFL).toByte()
        }
        return r
    }
}
