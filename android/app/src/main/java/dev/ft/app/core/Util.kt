package dev.ft.app.core

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Collections

class CancelledException : IOException("已取消")

/** 计算整文件 SHA-256；回调为累计已读字节数 */
fun sha256Stream(
    input: InputStream,
    onProgress: (Long) -> Unit,
    isCancelled: () -> Boolean,
): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    var total = 0L
    while (true) {
        if (isCancelled()) throw CancelledException()
        val n = input.read(buffer)
        if (n < 0) break
        if (n == 0) continue
        digest.update(buffer, 0, n)
        total += n
        onProgress(total)
    }
    return toHex(digest.digest()) to total
}

fun toHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    val digits = "0123456789abcdef"
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        chars[i * 2] = digits[v ushr 4]
        chars[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(chars)
}

fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int, eofMessage: String) {
    var read = 0
    while (read < length) {
        val n = input.read(buffer, offset + read, length - read)
        if (n < 0) throw EOFException(eofMessage)
        read += n
    }
}

/** 跳过指定字节数（用于断点续传时从偏移继续） */
fun skipFully(input: InputStream, bytes: Long, isCancelled: () -> Boolean) {
    var remaining = bytes
    val buffer = ByteArray(64 * 1024)
    while (remaining > 0) {
        if (isCancelled()) throw CancelledException()
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (n < 0) throw EOFException("文件长度不足，无法从偏移继续")
        remaining -= n
    }
}

/** 校验接收到的相对路径，拒绝绝对路径、盘符与 .. 等越权写法 */
fun sanitizeRelPath(raw: String): List<String> {
    if (raw.isBlank()) throw IllegalArgumentException("客户端提供了空路径")
    val normalized = raw.replace('\\', '/')
    if (normalized.startsWith("/")) throw IllegalArgumentException("非法路径（绝对路径）: $raw")
    if (Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
        throw IllegalArgumentException("非法路径（包含盘符）: $raw")
    }
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) throw IllegalArgumentException("非法路径: $raw")
    for (segment in segments) {
        if (segment == "." || segment == "..") {
            throw IllegalArgumentException("非法路径（包含 . / ..）: $raw")
        }
        if (segment.indexOf('\u0000') >= 0) throw IllegalArgumentException("非法路径: $raw")
    }
    return segments
}

fun human(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) "$bytes ${units[0]}" else String.format("%.2f %s", value, units[unit])
}

data class LocalAddr(val ip: String, val label: String)

/**
 * 可供其他设备连接的 IPv4 地址。
 * 过滤回环、链路本地和未启用网卡；Tailscale 使用 100.64.0.0/10。
 */
fun localIpv4Addrs(): List<LocalAddr> {
    val out = mutableListOf<LocalAddr>()
    val interfaces = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
    } catch (_: Exception) {
        return emptyList()
    }
    for (iface in interfaces) {
        try {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in Collections.list(iface.inetAddresses)) {
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                val ip = addr.hostAddress ?: continue
                out.add(LocalAddr(ip, addrLabel(ip)))
            }
        } catch (_: Exception) {
            continue
        }
    }
    return out
        .distinctBy { it.ip }
        .sortedWith(compareBy({ addrRank(it.ip) }, { it.ip }))
}

private fun addrLabel(ip: String): String {
    val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size == 4 && parts[0] == 100 && parts[1] in 64..127) return "Tailscale"
    return if (isPrivate(parts)) "局域网/虚拟网络" else "公网"
}

private fun addrRank(ip: String): Int {
    val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size == 4 && parts[0] == 100 && parts[1] in 64..127) return 0
    return if (isPrivate(parts)) 1 else 2
}

private fun isPrivate(parts: List<Int>): Boolean {
    if (parts.size != 4) return false
    val a = parts[0]
    val b = parts[1]
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}
