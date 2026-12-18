package org.cliprelay.tcp

import org.cliprelay.crypto.E2ECrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class FileStreamCodecTest {
    private val key = E2ECrypto.deriveKey(ByteArray(32) { it.toByte() })

    private fun encode(data: ByteArray, declared: Long = data.size.toLong()): ByteArray {
        val out = ByteArrayOutputStream()
        FileStreamCodec.send(ByteArrayInputStream(data), declared, key, out)
        return out.toByteArray()
    }

    @Test
    fun roundTripsMultiChunkFile() {
        val data = ByteArray(FileStreamCodec.CHUNK_SIZE * 2 + 7) { (it * 31).toByte() }
        val sink = ByteArrayOutputStream()
        var lastProgress = 0L
        val hash = FileStreamCodec.receive(ByteArrayInputStream(encode(data)), data.size.toLong(), key, sink) {
            lastProgress = it
        }
        assertArrayEquals(data, sink.toByteArray())
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(data), hash)
        assertEquals(data.size.toLong(), lastProgress)
    }

    @Test
    fun roundTripsEmptyFile() {
        val sink = ByteArrayOutputStream()
        FileStreamCodec.receive(ByteArrayInputStream(encode(ByteArray(0))), 0, key, sink)
        assertEquals(0, sink.size())
    }

    @Test
    fun rejectsTamperedChunk() {
        val wire = encode(ByteArray(1000) { 1 })
        wire[40] = (wire[40].toInt() xor 0x01).toByte()
        try {
            FileStreamCodec.receive(ByteArrayInputStream(wire), 1000, key, ByteArrayOutputStream())
            fail("expected failure")
        } catch (_: Exception) {}
    }

    @Test
    fun rejectsTruncatedStream() {
        val wire = encode(ByteArray(5000) { 2 })
        try {
            FileStreamCodec.receive(ByteArrayInputStream(wire.copyOf(wire.size - 10)), 5000, key, ByteArrayOutputStream())
            fail("expected failure")
        } catch (_: Exception) {}
    }

    @Test
    fun rejectsWrongKey() {
        val wire = encode(ByteArray(100) { 3 })
        val other = E2ECrypto.deriveKey(ByteArray(32) { 9 })
        try {
            FileStreamCodec.receive(ByteArrayInputStream(wire), 100, other, ByteArrayOutputStream())
            fail("expected failure")
        } catch (_: Exception) {}
    }

    @Test
    fun senderFailsWhenSourceShorterThanDeclared() {
        try {
            encode(ByteArray(10), declared = 20)
            fail("expected failure")
        } catch (_: java.io.EOFException) {}
    }

    /** Fixture produced by the Mac implementation (also decoded by FileTransferTests.swift). */
    @Test
    fun decodesCrossPlatformFixture() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var fixture: java.io.File? = null
        while (dir != null) {
            val candidate = java.io.File(dir, "test-fixtures/protocol/tcp/file_stream_fixture.json")
            if (candidate.exists()) { fixture = candidate; break }
            dir = dir.parentFile
        }
        val json = org.json.JSONObject(fixture!!.readText())
        val fixtureKey = javax.crypto.spec.SecretKeySpec(E2ECrypto.hexToBytes(json.getString("keyHex")), "AES")
        val size = json.getLong("size")
        val wire = java.util.Base64.getDecoder().decode(json.getString("wireBase64"))
        val sink = ByteArrayOutputStream()
        FileStreamCodec.receive(ByteArrayInputStream(wire), size, fixtureKey, sink)
        val expected = ByteArray(size.toInt()) { ((it * 7 + 3) % 251).toByte() }
        assertArrayEquals(expected, sink.toByteArray())
    }
}
