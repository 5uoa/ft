package dev.ft.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 接收端：监听端口，每个连接一个协程。
 * 支持重复文件跳过、.ftpart 断点续传、整文件 SHA-256 校验；
 * 校验通过后再写入用户选择的目录（SAF 或应用目录）。
 */
class Receiver(
    private val bindHost: String,
    private val port: Int,
    private val destination: Destination,
    private val tempRoot: File,
    private val emit: (Event) -> Unit,
) {
    private val cancelled = AtomicBoolean(false)
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val failures = AtomicInteger()
    private var nextId = 0L

    @Volatile
    private var server: ServerSocket? = null

    fun cancel() {
        cancelled.set(true)
        runCatching { server?.close() }
        for (socket in sockets) {
            runCatching { socket.close() }
        }
    }

    suspend fun run() = withContext(Dispatchers.IO) {
        var failure: String? = null
        try {
            coroutineScope {
                val socketServer = ServerSocket()
                socketServer.reuseAddress = true
                socketServer.bind(InetSocketAddress(bindHost, port))
                server = socketServer
                val addr = "${socketServer.inetAddress.hostAddress}:${socketServer.localPort}"
                emit(Event.Listening(addr))
                emit(Event.Log("监听 $addr，保存到 ${destination.label}"))
                if (bindHost == "0.0.0.0" || bindHost.isBlank()) {
                    for (item in localIpv4Addrs()) {
                        emit(Event.Log("[地址] ${item.ip}:${socketServer.localPort}（${item.label}）"))
                    }
                }

                while (!cancelled.get()) {
                    val socket = try {
                        socketServer.accept()
                    } catch (e: Throwable) {
                        if (cancelled.get()) break else throw e
                    }
                    socket.tcpNoDelay = true
                    sockets.add(socket)
                    val id = nextId++
                    launch {
                        try {
                            handle(socket, id)
                        } catch (e: Throwable) {
                            if (cancelled.get()) {
                                emit(Event.Log("[取消] ${messageOf(e)}"))
                                emit(Event.Finished(id, Outcome.Cancelled))
                            } else {
                                failures.incrementAndGet()
                                val message = messageOf(e)
                                emit(Event.Log("[失败] $message"))
                                emit(Event.Finished(id, Outcome.Failed(message)))
                            }
                        } finally {
                            sockets.remove(socket)
                            runCatching { socket.close() }
                        }
                    }
                }
                runCatching { socketServer.close() }
            }
        } catch (e: Throwable) {
            if (!cancelled.get()) failure = messageOf(e)
        }

        val wasCancelled = cancelled.get()
        if (wasCancelled) emit(Event.Log("已停止监听"))
        if (failure == null && failures.get() > 0) {
            failure = "${failures.get()} 个连接处理失败"
        }
        emit(Event.SessionEnd(if (wasCancelled) "已取消" else failure))
    }

    private fun handle(socket: Socket, id: Long) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        val hello = when (val msg = readMsg(input)) {
            is Msg.Hello -> msg
            else -> throw ProtocolException("客户端协议错误，期望 Hello")
        }
        if (hello.v != PROTOCOL_VERSION) {
            writeMsg(output, Msg.Ack(false, "协议版本不匹配：客户端 ${hello.v}，服务端 $PROTOCOL_VERSION"))
            throw ProtocolException("协议版本不匹配")
        }
        emit(Event.Queued(id, hello.path, hello.size))

        // v1 暂不引入 zstd 依赖，收到压缩传输时明确拒绝，避免写入损坏数据
        if (hello.compress) {
            val message = "Android 端暂不支持 zstd 压缩传输，请在发送端关闭压缩"
            runCatching { writeMsg(output, Msg.Ack(false, message)) }
            throw IOException(message)
        }

        val segments = try {
            sanitizeRelPath(hello.path)
        } catch (e: IllegalArgumentException) {
            runCatching { writeMsg(output, Msg.Ack(false, e.message ?: "非法路径")) }
            throw e
        }

        val temp = File(tempRoot, segments.joinToString(File.separator) + ".ftpart")
        temp.parentFile?.mkdirs()

        // 目标已存在且哈希一致：直接跳过
        val existing = destination.find(segments)
        if (existing != null && existing.size == hello.size) {
            emit(Event.StageChanged(id, Stage.Hashing))
            var hashed = 0L
            val digest = existing.open().use {
                sha256Stream(
                    it,
                    onProgress = { done ->
                        hashed = done
                        emit(Event.Progress(id, done, hello.size))
                    },
                    isCancelled = { cancelled.get() },
                )
            }.first
            if (digest.equals(hello.sha256, ignoreCase = true)) {
                temp.delete()
                writeMsg(output, Msg.Plan(0, true))
                emit(Event.Log("[跳过] ${hello.path} 已存在相同文件"))
                emit(Event.Finished(id, Outcome.Skipped))
                return
            }
        }

        // 断点续传：以 .ftpart 现有长度作为偏移
        var offset = if (temp.isFile) temp.length() else 0L
        if (offset > hello.size) {
            temp.delete()
            offset = 0
        }
        if (offset > 0) {
            emit(Event.Log("[续传] ${hello.path} 从 ${human(offset)} 继续"))
        }

        writeMsg(output, Msg.Plan(offset, false))
        emit(Event.StageChanged(id, Stage.Transferring))
        emit(Event.Progress(id, offset, hello.size))

        FileOutputStream(temp, true).use { file ->
            var position = offset
            while (true) {
                checkCancelled()
                when (val msg = readMsg(input)) {
                    is Msg.Chunk -> {
                        if (msg.compressed) throw ProtocolException("收到压缩数据块，但 Android 端未启用压缩支持")
                        if (msg.offset != position) {
                            throw ProtocolException("数据块偏移不连续：期望 $position，收到 ${msg.offset}")
                        }
                        if (msg.rawLen < 0 || msg.compLen < 0 ||
                            msg.rawLen > CHUNK_SIZE || msg.compLen > CHUNK_SIZE * 2
                        ) {
                            throw ProtocolException("非法数据块长度：raw ${msg.rawLen}，comp ${msg.compLen}")
                        }
                        if (msg.rawLen != msg.compLen) {
                            throw ProtocolException("数据块长度不一致：raw ${msg.rawLen}，comp ${msg.compLen}")
                        }
                        val payload = ByteArray(msg.compLen)
                        readFully(input, payload, 0, msg.compLen, "连接中断，数据未收完")
                        file.write(payload)
                        position += msg.rawLen
                        if (position > hello.size) {
                            throw ProtocolException("收到超出声明大小 ${hello.size} 的数据")
                        }
                        emit(Event.Progress(id, position, hello.size))
                    }

                    Msg.Done -> break

                    else -> throw ProtocolException("协议错误，期望 Chunk/Done")
                }
            }
            file.flush()
            if (position != hello.size) {
                throw IOException("数据不完整：收到 $position / ${hello.size} 字节（已保留分片，可续传）")
            }
        }

        emit(Event.StageChanged(id, Stage.Verifying))
        var verified = 0L
        val actual = temp.inputStream().use {
            sha256Stream(
                it,
                onProgress = { done ->
                    verified = done
                    emit(Event.Progress(id, done, hello.size))
                },
                isCancelled = { cancelled.get() },
            )
        }.first

        if (!actual.equals(hello.sha256, ignoreCase = true)) {
            temp.delete()
            runCatching {
                writeMsg(output, Msg.Ack(false, "SHA-256 不匹配（期望 ${hello.sha256}，实际 $actual）"))
            }
            throw IOException("${hello.path} SHA-256 校验失败，已删除损坏的分片")
        }

        try {
            destination.save(segments, temp)
        } catch (e: Throwable) {
            runCatching { writeMsg(output, Msg.Ack(false, "保存失败: ${messageOf(e)}")) }
            throw e
        }

        writeMsg(output, Msg.Ack(true, "ok"))
        emit(Event.Log("[完成] ${hello.path}（${human(hello.size)}）"))
        emit(Event.Finished(id, Outcome.Received))
    }

    private fun checkCancelled() {
        if (cancelled.get()) throw CancelledException()
    }
}
