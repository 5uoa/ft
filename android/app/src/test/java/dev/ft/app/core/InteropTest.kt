package dev.ft.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * 与 Rust 端真实进程互通测试。
 * 仅在仓库根目录已构建 target/release/ft(.exe) 时运行，否则跳过。
 */
class InteropTest {

    @Test
    fun senderTalksToRustReceiver() = runBlocking {
        val ft = ftBinary()
        assumeTrue("未找到 target/release/ft，跳过互通测试", ft != null)

        val root = Files.createTempDirectory("ft-interop-send").toFile()
        val out = File(root, "out").apply { mkdirs() }
        val source = File(root, "sample.bin")
        val data = ByteArray(2 * 1024 * 1024 + 12345).also { java.util.Random(7).nextBytes(it) }
        source.writeBytes(data)

        val port = freePort()
        val process = ProcessBuilder(
            ft!!.absolutePath,
            "recv",
            "--listen",
            "127.0.0.1:$port",
            "-o",
            out.absolutePath,
            "--once",
        ).redirectErrorStream(true)
            .redirectOutput(File(root, "rust-recv.log"))
            .start()

        try {
            Thread.sleep(1200)
            val events = Collections.synchronizedList(mutableListOf<Event>())
            val sender = Sender(listOf(FileSource(source)), "127.0.0.1", port, 1) { events.add(it) }
            sender.run()

            assertTrue("Rust 接收端未按预期退出", process.waitFor(30, TimeUnit.SECONDS))
            val received = File(out, source.name)
            assertTrue("接收端未生成文件", received.isFile)
            assertArrayEquals(data, received.readBytes())

            val sent = events.filterIsInstance<Event.Finished>()
                .any { it.outcome is Outcome.Sent }
            assertTrue("Kotlin 发送端未标记成功", sent)
            val end = events.filterIsInstance<Event.SessionEnd>().lastOrNull()
            assertNull(end?.error)
        } finally {
            process.destroyForcibly()
            root.deleteRecursively()
        }
    }

    @Test
    fun rustSenderTalksToReceiver() = runBlocking {
        val ft = ftBinary()
        assumeTrue("未找到 target/release/ft，跳过互通测试", ft != null)

        val root = Files.createTempDirectory("ft-interop-recv").toFile()
        val incoming = File(root, "incoming")
        val out = File(root, "out").apply { mkdirs() }
        val source = File(root, "sample.bin")
        val data = ByteArray(3 * 1024 * 1024 + 777).also { java.util.Random(11).nextBytes(it) }
        source.writeBytes(data)

        val port = freePort()
        val events = Collections.synchronizedList(mutableListOf<Event>())
        val receiver = Receiver(
            bindHost = "127.0.0.1",
            port = port,
            destination = LocalDestination(out),
            tempRoot = incoming,
            emit = { events.add(it) },
        )
        val job = launch(Dispatchers.IO) { receiver.run() }

        try {
            delay(500)
            val process = ProcessBuilder(
                ft!!.absolutePath,
                "send",
                source.absolutePath,
                "--to",
                "127.0.0.1:$port",
            ).redirectErrorStream(true)
                .redirectOutput(File(root, "rust-send.log"))
                .start()

            assertTrue("Rust 发送端超时", process.waitFor(30, TimeUnit.SECONDS))
            assertEquals("Rust 发送端退出码异常", 0, process.exitValue())

            val received = File(out, source.name)
            var waited = 0
            while (!received.isFile && waited < 5000) {
                delay(100)
                waited += 100
            }
            assertTrue("Kotlin 接收端未落盘", received.isFile)
            assertArrayEquals(data, received.readBytes())

            val got = events.filterIsInstance<Event.Finished>()
                .any { it.outcome is Outcome.Received }
            assertTrue("Kotlin 接收端未标记成功", got)
        } finally {
            receiver.cancel()
            job.join()
            root.deleteRecursively()
        }
    }

    private fun ftBinary(): File? {
        val candidates = listOf(
            File("../../target/release/ft.exe"),
            File("../../target/release/ft"),
            File("../target/release/ft.exe"),
            File("../target/release/ft"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }
}
