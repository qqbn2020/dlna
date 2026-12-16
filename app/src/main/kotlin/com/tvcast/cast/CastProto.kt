package com.tvcast.cast

import java.io.ByteArrayOutputStream

/**
 * 极简 CASTV2 protobuf 编解码（CastMessage）。
 * 字段：1 protocol_version(uint) / 2 source_id(string) / 3 destination_id(string)
 *      / 4 namespace(string) / 5 payload_type(uint) / 6 payload_utf8(string) / 7 payload_binary(bytes)
 */
class CastProto {

    var protocolVersion = "CASTV2_1_0"
    var sourceId = ""
    var destinationId = ""
    var namespace = ""
    var payloadUtf8 = ""

    /** 编码为 protobuf 字节。 */
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, 0) // protocol_version = CASTV2_1_0
        writeStringField(out, 2, sourceId)
        writeStringField(out, 3, destinationId)
        writeStringField(out, 4, namespace)
        writeVarintField(out, 5, 0) // payload_type = STRING
        writeStringField(out, 6, payloadUtf8)
        return out.toByteArray()
    }

    companion object {
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

        /** 解析 protobuf 字节，失败返回 null。 */
        fun parse(data: ByteArray): CastProto? {
            return try {
                val m = CastProto()
                var i = 0
                while (i < data.size) {
                    // tag
                    var tag = 0
                    var shift = 0
                    while (true) {
                        val b = data[i++].toInt() and 0xFF
                        tag = tag or ((b and 0x7F) shl shift)
                        if ((b and 0x80) == 0) break
                        shift += 7
                    }
                    val field = tag ushr 3
                    val wire = tag and 7
                    if (wire == 0) {
                        var v = 0L
                        var s = 0
                        while (true) {
                            val b = data[i++].toInt() and 0xFF
                            v = v or ((b and 0x7F).toLong() shl s)
                            if ((b and 0x80) == 0) break
                            s += 7
                        }
                    } else if (wire == 2) {
                        var len = 0
                        var sh = 0
                        while (true) {
                            val b = data[i++].toInt() and 0xFF
                            len = len or ((b and 0x7F) shl sh)
                            if ((b and 0x80) == 0) break
                            sh += 7
                        }
                        val value = ByteArray(len)
                        System.arraycopy(data, i, value, 0, len)
                        i += len
                        when (field) {
                            2 -> m.sourceId = String(value, Charsets.UTF_8)
                            3 -> m.destinationId = String(value, Charsets.UTF_8)
                            4 -> m.namespace = String(value, Charsets.UTF_8)
                            6 -> m.payloadUtf8 = String(value, Charsets.UTF_8)
                            else -> {}
                        }
                    } else {
                        break // 未知 wire 类型，停止
                    }
                }
                m
            } catch (e: Exception) {
                null
            }
        }

        private fun writeVarintField(out: ByteArrayOutputStream, field: Int, value: Long) {
            writeVarint(out, ((field shl 3) or 0).toLong())
            writeVarint(out, value)
        }

        private fun writeStringField(out: ByteArrayOutputStream, field: Int, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            writeVarint(out, ((field shl 3) or 2).toLong())
            writeVarint(out, b.size.toLong())
            out.write(b, 0, b.size)
        }

        private fun writeVarint(out: ByteArrayOutputStream, v: Long) {
            var value = v
            while ((value and 0x7FL.inv()) != 0L) {
                out.write(((value and 0x7F) or 0x80).toInt())
                value = value ushr 7
            }
            out.write(value.toInt())
        }
    }
}
