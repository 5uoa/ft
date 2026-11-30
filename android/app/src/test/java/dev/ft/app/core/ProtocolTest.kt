package dev.ft.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class ProtocolTest {

    @Test
    fun helloRoundTrip() {
        val hello = Msg.Hello("dir/a.bin", 12345L, "abc123", compress = false)
        val decoded = decodeMsg(encodeMsg(hello))
        assertEquals(hello, decoded)
    }

    @Test
    fun frameRoundTrip() {
        val buffer = ByteArrayOutputStream()
        writeMsg(buffer, Msg.Plan(4096L, skip = false))
        writeMsg(buffer, Msg.Chunk(4096L, 1024, 1024, compressed = false))
        writeMsg(buffer, Msg.Done)
        writeMsg(buffer, Msg.Ack(true, "ok"))

        val input = ByteArrayInputStream(buffer.toByteArray())
        assertEquals(Msg.Plan(4096L, skip = false), readMsg(input))
        assertEquals(Msg.Chunk(4096L, 1024, 1024, compressed = false), readMsg(input))
        assertEquals(Msg.Done, readMsg(input))
        assertEquals(Msg.Ack(true, "ok"), readMsg(input))
    }

    @Test
    fun rejectsOverlongFrame() {
        val bytes = byteArrayOf(0x00, 0x01, 0x00, 0x01)
        assertThrows(ProtocolException::class.java) {
            readMsg(ByteArrayInputStream(bytes))
        }
    }

    @Test
    fun sanitizeKeepsRelativePaths() {
        assertEquals(listOf("logs", "a.txt"), sanitizeRelPath("logs/a.txt"))
        assertEquals(listOf("a.txt"), sanitizeRelPath("a.txt"))
    }

    @Test
    fun sanitizeRejectsTraversalAndAbsolutePaths() {
        assertThrows(IllegalArgumentException::class.java) { sanitizeRelPath("../a.txt") }
        assertThrows(IllegalArgumentException::class.java) { sanitizeRelPath("/etc/passwd") }
        assertThrows(IllegalArgumentException::class.java) { sanitizeRelPath("C:\\temp\\a.txt") }
        assertThrows(IllegalArgumentException::class.java) { sanitizeRelPath("a/../../b") }
    }

    @Test
    fun hashingMatchesMessageDigest() {
        val file = File.createTempFile("ft-hash", ".bin")
        try {
            val data = ByteArray(700_000).also { java.util.Random(1).nextBytes(it) }
            file.writeBytes(data)
            var progress = 0L
            val (digest, size) = file.inputStream().use {
                sha256Stream(it, onProgress = { done -> progress = done }, isCancelled = { false })
            }
            val expected = MessageDigest.getInstance("SHA-256").digest(data)
            assertEquals(toHex(expected), digest)
            assertEquals(data.size.toLong(), size)
            assertEquals(data.size.toLong(), progress)
        } finally {
            file.delete()
        }
    }

    @Test
    fun humanReadableSizes() {
        assertEquals("512 B", human(512))
        assertEquals("1.00 KB", human(1024))
        assertEquals("1.00 MB", human(1024 * 1024))
    }
}
