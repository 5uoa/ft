package dev.ft.app.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

const val PROTOCOL_VERSION = 1

/** 控制帧最大长度，防止恶意超大分配 */
const val MAX_FRAME = 64 * 1024

/** 单块明文大小，与桌面端一致 */
const val CHUNK_SIZE = 1024 * 1024

class ProtocolException(message: String) : IOException(message)

/** 与 Rust 端 serde(tag = "t") 对应的控制帧 */
sealed class Msg {
    data class Hello(
        val path: String,
        val size: Long,
        val sha256: String,
        val compress: Boolean,
        val v: Int = PROTOCOL_VERSION,
    ) : Msg()

    data class Plan(val offset: Long, val skip: Boolean) : Msg()

    data class Chunk(
        val offset: Long,
        val rawLen: Int,
        val compLen: Int,
        val compressed: Boolean,
    ) : Msg()

    data object Done : Msg()

    data class Ack(val ok: Boolean, val msg: String) : Msg()
}

fun encodeMsg(msg: Msg): ByteArray {
    val obj = when (msg) {
        is Msg.Hello -> buildJsonObject {
            put("t", "Hello")
            put("v", msg.v)
            put("path", msg.path)
            put("size", msg.size)
            put("sha256", msg.sha256)
            put("compress", msg.compress)
        }

        is Msg.Plan -> buildJsonObject {
            put("t", "Plan")
            put("offset", msg.offset)
            put("skip", msg.skip)
        }

        is Msg.Chunk -> buildJsonObject {
            put("t", "Chunk")
            put("offset", msg.offset)
            put("raw_len", msg.rawLen)
            put("comp_len", msg.compLen)
            put("compressed", msg.compressed)
        }

        Msg.Done -> buildJsonObject { put("t", "Done") }

        is Msg.Ack -> buildJsonObject {
            put("t", "Ack")
            put("ok", msg.ok)
            put("msg", msg.msg)
        }
    }
    return obj.toString().toByteArray(Charsets.UTF_8)
}

fun decodeMsg(bytes: ByteArray): Msg {
    val obj = try {
        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
    } catch (e: Exception) {
        throw ProtocolException("协议解析失败: ${e.message}")
    }
    return try {
        when (obj.str("t")) {
            "Hello" -> Msg.Hello(
                path = obj.str("path"),
                size = obj.lng("size"),
                sha256 = obj.str("sha256"),
                compress = obj.bool("compress"),
                v = obj.integer("v"),
            )

            "Plan" -> Msg.Plan(offset = obj.lng("offset"), skip = obj.bool("skip"))
            "Chunk" -> Msg.Chunk(
                offset = obj.lng("offset"),
                rawLen = obj.integer("raw_len"),
                compLen = obj.integer("comp_len"),
                compressed = obj.bool("compressed"),
            )

            "Done" -> Msg.Done
            "Ack" -> Msg.Ack(ok = obj.bool("ok"), msg = obj.str("msg"))
            else -> throw ProtocolException("未知控制帧: ${obj["t"]}")
        }
    } catch (e: ProtocolException) {
        throw e
    } catch (e: Exception) {
        throw ProtocolException("协议字段缺失或类型错误: ${e.message}")
    }
}

fun readMsg(input: InputStream): Msg {
    val header = ByteArray(4)
    readFully(input, header, 0, 4, "连接已断开")
    val len = ((header[0].toInt() and 0xFF) shl 24) or
        ((header[1].toInt() and 0xFF) shl 16) or
        ((header[2].toInt() and 0xFF) shl 8) or
        (header[3].toInt() and 0xFF)
    if (len <= 0 || len > MAX_FRAME) {
        throw ProtocolException("无效的控制帧长度: $len")
    }
    val payload = ByteArray(len)
    readFully(input, payload, 0, len, "连接已断开")
    return decodeMsg(payload)
}

fun writeMsg(output: OutputStream, msg: Msg) {
    val bytes = encodeMsg(msg)
    if (bytes.size > MAX_FRAME) {
        throw ProtocolException("控制帧过大: ${bytes.size} 字节")
    }
    output.write(
        byteArrayOf(
            (bytes.size ushr 24).toByte(),
            (bytes.size ushr 16).toByte(),
            (bytes.size ushr 8).toByte(),
            bytes.size.toByte(),
        ),
    )
    output.write(bytes)
    output.flush()
}

private fun JsonObject.str(key: String): String =
    (this[key] ?: throw ProtocolException("缺少字段 $key")).jsonPrimitive.content

private fun JsonObject.lng(key: String): Long =
    (this[key] ?: throw ProtocolException("缺少字段 $key")).jsonPrimitive.content.toLong()

private fun JsonObject.integer(key: String): Int =
    (this[key] ?: throw ProtocolException("缺少字段 $key")).jsonPrimitive.content.toInt()

private fun JsonObject.bool(key: String): Boolean =
    (this[key] ?: throw ProtocolException("缺少字段 $key")).jsonPrimitive.content.toBooleanStrict()
