package dev.ft.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 发送端：与桌面端一致的流程。
 * 先算整文件 SHA-256 → Hello → Plan（支持对端续传/跳过）→ 分块发送 → Done → Ack。
 * Android 端暂不启用 zstd 压缩。
 */
class Sender(
    private val sources: List<ReadSource>,
    private val host: String,
    private val port: Int,
    private val jobs: Int,
    private val emit: (Event) -> Unit,
) {
    private data class Entry(val id: Long, val source: ReadSource)

    private val cancelled = AtomicBoolean(false)
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val sent = AtomicInteger()
    private val skipped = AtomicInteger()
    private val failed = AtomicInteger()
    private val cancelledCount = AtomicInteger()

    fun cancel() {
        cancelled.set(true)
        for (socket in sockets) {
            runCatching { socket.close() }
        }
    }

    suspend fun run() = withContext(Dispatchers.IO) {
        if (sources.isEmpty()) {
            emit(Event.SessionEnd("没有找到可发送的文件"))
            return@withContext
        }
        val entries = sources.mapIndexed { index, source -> Entry(index.toLong(), source) }
        val workerCount = jobs.coerceIn(1, entries.size)
        emit(Event.Log("目标 $host:$port，共 ${entries.size} 个文件，并发 $workerCount"))
        for (entry in entries) {
            emit(Event.Queued(entry.id, entry.source.wire, entry.source.sizeHint))
        }

        val queue = ConcurrentLinkedQueue(entries)
        coroutineScope {
            repeat(workerCount) {
                launch {
                    while (!cancelled.get()) {
                        val entry = queue.poll() ?: break
                        sendOne(entry)
                    }
                }
            }
        }

        val ok = sent.get()
        val skip = skipped.get()
        val fail = failed.get()
        val cancelCount = cancelledCount.get()
        val summary = buildString {
            append("完成：成功 $ok，跳过 $skip，失败 $fail")
            if (cancelCount > 0) append("，取消 $cancelCount")
        }
        emit(Event.Log(summary))
        val error = when {
            cancelled.get() -> "已取消"
            fail > 0 -> "$fail 个文件发送失败"
            else -> null
        }
        emit(Event.SessionEnd(error))
    }

    private fun sendOne(entry: Entry) {
        var socket: Socket? = null
        try {
            emit(Event.StageChanged(entry.id, Stage.Hashing))
            var hashed = 0L
            val hint = entry.source.sizeHint.coerceAtLeast(0)
            val (digest, size) = entry.source.open().use { input ->
                sha256Stream(
                    input,
                    onProgress = { done ->
                        hashed = done
                        emit(Event.Progress(entry.id, done, hint))
                    },
                    isCancelled = { cancelled.get() },
                )
            }
            checkCancelled()
            emit(Event.Progress(entry.id, size, size))

            // 注意：不能在 Socket().apply 里用 port，否则会解析成 Socket.port（连接前为 0）
            val remote = InetSocketAddress(host, port)
            socket = Socket().apply {
                connect(remote, 15_000)
                tcpNoDelay = true
            }
            sockets.add(socket)
            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            writeMsg(output, Msg.Hello(entry.source.wire, size, digest, compress = false))
            val plan = when (val msg = readMsg(input)) {
                is Msg.Plan -> msg
                is Msg.Ack -> {
                    if (!msg.ok) throw IOException("接收端拒绝接收: ${msg.msg}")
                    throw ProtocolException("协议错误，期望 Plan")
                }

                else -> throw ProtocolException("协议错误，期望 Plan")
            }
            if (plan.skip) {
                skipped.incrementAndGet()
                emit(Event.Log("[跳过] ${entry.source.wire}（接收端已有相同文件）"))
                emit(Event.Finished(entry.id, Outcome.Skipped))
                return
            }
            if (plan.offset > size) {
                throw ProtocolException("接收端返回的续传偏移 ${plan.offset} 超出文件大小 $size")
            }
            if (plan.offset > 0) {
                emit(Event.Log("[续传] ${entry.source.wire} 从 ${human(plan.offset)} 继续"))
            }

            emit(Event.StageChanged(entry.id, Stage.Transferring))
            emit(Event.Progress(entry.id, plan.offset, size))

            entry.source.open().use { sourceInput ->
                skipFully(sourceInput, plan.offset, { cancelled.get() })
                val buffer = ByteArray(CHUNK_SIZE)
                var position = plan.offset
                while (position < size) {
                    checkCancelled()
                    val want = minOf(CHUNK_SIZE.toLong(), size - position).toInt()
                    readFully(sourceInput, buffer, 0, want, "文件长度不足，可能已被修改")
                    writeMsg(
                        output,
                        Msg.Chunk(
                            offset = position,
                            rawLen = want,
                            compLen = want,
                            compressed = false,
                        ),
                    )
                    output.write(buffer, 0, want)
                    position += want
                    emit(Event.Progress(entry.id, position, size))
                }
            }

            writeMsg(output, Msg.Done)
            output.flush()

            val ack = when (val msg = readMsg(input)) {
                is Msg.Ack -> msg
                else -> throw ProtocolException("协议错误，期望 Ack")
            }
            if (!ack.ok) throw IOException("接收端校验未通过: ${ack.msg}")

            sent.incrementAndGet()
            emit(Event.Log("[完成] ${entry.source.wire}（${human(size)}）"))
            emit(Event.Finished(entry.id, Outcome.Sent))
        } catch (e: Throwable) {
            if (cancelled.get()) {
                cancelledCount.incrementAndGet()
                emit(Event.Log("[取消] ${entry.source.wire}"))
                emit(Event.Finished(entry.id, Outcome.Cancelled))
            } else {
                failed.incrementAndGet()
                val message = messageOf(e)
                emit(Event.Log("[失败] ${entry.source.wire}: $message"))
                emit(Event.Finished(entry.id, Outcome.Failed(message)))
            }
        } finally {
            socket?.let {
                sockets.remove(it)
                runCatching { it.close() }
            }
        }
    }

    private fun checkCancelled() {
        if (cancelled.get()) throw CancelledException()
    }
}

internal fun messageOf(error: Throwable): String =
    error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
