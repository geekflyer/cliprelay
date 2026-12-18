package org.cliprelay.tcp

// Chunked, authenticated file streaming used by file transfers over TCP.
//
// Wire format (after the 16-byte TCP nonce preamble):
//   repeat: [u32 big-endian frame length][AES-256-GCM sealed chunk]   — plaintext chunks, ≤ CHUNK_SIZE each
//   then:   [u32 big-endian frame length][sealed 32-byte SHA-256 of the whole plaintext]  — trailer
// The receiver knows the exact plaintext size from the OFFER, so it knows when the
// trailer frame is due. Every chunk is individually authenticated (GCM), and the
// trailer hash binds chunk order/completeness. The receiver answers with one byte
// on the same socket: ACK_OK or ACK_FAIL.

import org.cliprelay.crypto.E2ECrypto
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import javax.crypto.SecretKey

object FileStreamCodec {
    const val CHUNK_SIZE = 256 * 1024
    const val GCM_OVERHEAD = 28
    const val MAX_FRAME_SIZE = CHUNK_SIZE + GCM_OVERHEAD
    const val ACK_OK: Int = 1
    const val ACK_FAIL: Int = 0

    /** Hard upper bound on a single file (plaintext bytes). */
    const val MAX_FILE_SIZE: Long = 4L * 1024 * 1024 * 1024

    /**
     * Encrypts and writes exactly [size] bytes from [input] to [out], followed by the hash trailer.
     * Returns the SHA-256 of the plaintext. Throws if [input] ends early.
     */
    fun send(
        input: InputStream,
        size: Long,
        key: SecretKey,
        out: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_SIZE)
        var sent = 0L
        while (sent < size) {
            val want = minOf(CHUNK_SIZE.toLong(), size - sent).toInt()
            var filled = 0
            while (filled < want) {
                val n = input.read(buffer, filled, want - filled)
                if (n < 0) throw EOFException("Source ended after ${sent + filled} of $size bytes")
                filled += n
            }
            val chunk = if (filled == buffer.size) buffer else buffer.copyOf(filled)
            digest.update(chunk, 0, filled)
            writeFrame(out, E2ECrypto.seal(chunk, key))
            sent += filled
            onProgress(sent)
        }
        val hash = digest.digest()
        writeFrame(out, E2ECrypto.seal(hash, key))
        out.flush()
        return hash
    }

    /**
     * Reads frames until [size] plaintext bytes plus the trailer have been received,
     * writing plaintext to [sink]. Returns the verified SHA-256. Throws on any
     * authentication failure, size overrun, or hash mismatch.
     */
    fun receive(
        input: InputStream,
        size: Long,
        key: SecretKey,
        sink: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): ByteArray {
        val data = DataInputStream(input)
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        while (received < size) {
            val plain = E2ECrypto.open(readFrame(data), key)
            if (plain.isEmpty() || received + plain.size > size) {
                throw TcpTransferException("Chunk overruns declared size")
            }
            digest.update(plain)
            sink.write(plain)
            received += plain.size
            onProgress(received)
        }
        sink.flush()
        val expected = digest.digest()
        val trailer = E2ECrypto.open(readFrame(data), key)
        if (!MessageDigest.isEqual(expected, trailer)) {
            throw TcpTransferException("File hash mismatch")
        }
        return expected
    }

    private fun writeFrame(out: OutputStream, frame: ByteArray) {
        val len = frame.size
        out.write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
        out.write(frame)
    }

    private fun readFrame(input: DataInputStream): ByteArray {
        val len = input.readInt()
        if (len <= GCM_OVERHEAD || len > MAX_FRAME_SIZE) {
            throw TcpTransferException("Invalid frame length: $len")
        }
        val frame = ByteArray(len)
        input.readFully(frame)
        return frame
    }
}
