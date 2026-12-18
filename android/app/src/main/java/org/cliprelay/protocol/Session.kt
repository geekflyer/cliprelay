package org.cliprelay.protocol

// Manages a single L2CAP protocol session: handshake, clipboard offer/accept, and payload transfer.

import org.cliprelay.crypto.E2ECrypto
import org.cliprelay.tcp.FileStreamCodec
import org.cliprelay.tcp.NetworkUtil
import org.cliprelay.tcp.TcpImageReceiver
import org.cliprelay.tcp.TcpImageSender
import org.cliprelay.tcp.TcpTransferException
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.security.PrivateKey
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log
import javax.crypto.SecretKey

// ── Settings Provider ───────────────────────────────────────────────

/** Abstraction so Session can read/write rich-media settings without depending on PairingStore. */
interface SettingsProvider {
    fun isRichMediaEnabled(): Boolean
    fun getRichMediaEnabledChangedAt(): Long
    fun setRichMediaEnabled(enabled: Boolean, changedAt: Long)
}

// ── File transfer ───────────────────────────────────────────────────

/** A file queued for sending. [open] is called on a background thread when streaming starts. */
class OutboundFile(
    val transferId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val open: () -> InputStream,
)

/** Destination for an inbound file, provided by the platform layer. */
interface InboundFileSink {
    val output: java.io.OutputStream
    /** Finalize the file (close + publish). Returns a user-facing location (e.g. content URI) or null. */
    fun commit(): String?
    /** Discard the partial file. Must be safe to call after a failed commit. */
    fun abort()
}

// ── Session Mode ──────────────────────────────────────────────────────

sealed class SessionMode {
    object Normal : SessionMode()
    class Pairing(
        val ownPrivateKey: PrivateKey,
        val ownPublicKeyRaw: ByteArray,
        val remotePublicKeyRaw: ByteArray,
        /** Stable phone identity tag (hex) to share with the Mac; null on first pairing. */
        val identityTagHex: String? = null
    ) : SessionMode()
}

/**
 * Session manages the L2CAP protocol conversation over a pair of streams.
 *
 * It handles:
 *   - Handshake (HELLO / WELCOME)
 *   - Outbound clipboard transfer (OFFER → ACCEPT → PAYLOAD → DONE)
 *   - Inbound clipboard transfer (OFFER → ACCEPT → PAYLOAD → DONE, with dedup)
 *   - Continuous message listening
 *
 * Session is single-use: once closed or errored, it cannot be reused.
 * Threading: call [listenForMessages] on a background thread. Use [sendClipboard]
 * from any thread — it queues the transfer for the listen loop to pick up.
 */
class Session(
    private val input: InputStream,
    private val output: OutputStream,
    private val isInitiator: Boolean,
    private val callback: SessionCallback,
    val mode: SessionMode = SessionMode.Normal,
    private var sharedSecretHex: String? = null,
    internal var handshakeTimeoutMs: Long = 5_000L,
    internal var transferTimeoutMs: Long = 30_000L,
    internal var pairingTimeoutMs: Long = 60_000L,
    private val settingsProvider: SettingsProvider? = null,
    /**
     * Candidate shared secrets for responder mode with multiple paired Macs.
     * The HELLO's HMAC identifies which Mac is connecting; the matching secret
     * becomes this session's shared secret (see [matchedSecretHex]).
     */
    private val candidateSecretsHex: List<String> = emptyList()
) {
    private val tag = "Session"
    private val closed = AtomicBoolean(false)

    /** Local device name sent during handshake. Set before calling performHandshake(). */
    var localName: String? = null

    /** Remote device name received during handshake. Available after onSessionReady. */
    var remoteName: String? = null
        private set

    /**
     * The shared secret this session ended up using. With [candidateSecretsHex]
     * this identifies which Mac connected. Available after onSessionReady.
     */
    val matchedSecretHex: String? get() = sharedSecretHex

    /** Auth key derived from the shared secret, used for HMAC authentication during handshake. */
    private var authKey: SecretKey? = sharedSecretHex?.let {
        E2ECrypto.deriveAuthKey(E2ECrypto.hexToBytes(it))
    }

    /** Session key derived during v2 handshake. Used for encrypting/decrypting clipboard payloads. */
    private var sessionKey: SecretKey? = null

    /** Ephemeral key pair, generated at handshake start and dropped after session key derivation. */
    private var ephemeralKeyPair: KeyPair? = null

    /** Queue of outbound clipboard transfers (plaintext). */
    private val outboundQueue = LinkedBlockingQueue<ByteArray>()

    /** Queue of outbound image transfers: (imageData, contentType). */
    private val imageQueue = LinkedBlockingQueue<Pair<ByteArray, String>>()

    /** Queue of outbound CONFIG_UPDATE messages. */
    private val configUpdateQueue = LinkedBlockingQueue<Message>()

    /** Queue of outbound file transfers (sent one at a time). */
    private val fileQueue = LinkedBlockingQueue<OutboundFile>()

    /** True while an outbound file is streaming over TCP (gates the next file OFFER). */
    private val outboundFileBusy = AtomicBoolean(false)

    /** True once the peer's HELLO/WELCOME advertised the "file" feature. */
    @Volatile
    var remoteSupportsFiles: Boolean = false
        private set

    /** Active TCP image receiver, if any (for cancellation on new inbound offer). */
    private var activeReceiver: TcpImageReceiver? = null

    /**
     * Queue of inbound messages, populated by the reader thread.
     * A null sentinel value signals that the stream was closed.
     */
    private val inboundQueue = LinkedBlockingQueue<Any>()

    /** Reader thread that blocks on stream reads. */
    private var readerThread: Thread? = null

    // Sentinel to signal stream closure in the inbound queue
    private object StreamClosed

    // ── Handshake ────────────────────────────────────────────────────

    /**
     * Perform the handshake. Blocks until complete or timeout.
     * Must be called before [listenForMessages].
     */
    fun performHandshake() {
        try {
            when (val m = mode) {
                is SessionMode.Normal -> {
                    if (sharedSecretHex == null && candidateSecretsHex.isEmpty()) {
                        throw ProtocolException("Shared secret required for Normal mode")
                    }
                    if (isInitiator) {
                        initiatorHandshake()
                    } else {
                        responderHandshake()
                    }
                }
                is SessionMode.Pairing -> {
                    if (isInitiator) {
                        throw ProtocolException("Android cannot be pairing initiator")
                    } else {
                        pairingResponderHandshake(m)
                    }
                }
            }
            callback.onSessionReady()
        } catch (e: Exception) {
            if (closed.compareAndSet(false, true)) {
                try { input.close() } catch (_: Exception) {}
                try { output.close() } catch (_: Exception) {}
                callback.onSessionError(e)
            }
        }
    }

    private fun initiatorHandshake() {
        // Generate ephemeral key pair
        ephemeralKeyPair = E2ECrypto.generateX25519KeyPair()

        // Send HELLO with ephemeral key and auth
        val hello = Message(MessageType.HELLO, helloPayload())
        MessageCodec.write(output, hello)

        // Wait for WELCOME
        val welcome = readWithTimeout(handshakeTimeoutMs)
        if (welcome.type != MessageType.WELCOME) {
            throw ProtocolException("Expected WELCOME, got ${welcome.type}")
        }
        val remoteEkBytes = validateVersion(welcome.payload)

        // Compute ECDH and derive session key
        deriveSessionKeyAndCleanup(remoteEkBytes)
    }

    private fun responderHandshake() {
        // Wait for HELLO
        val hello = readWithTimeout(handshakeTimeoutMs)
        if (hello.type != MessageType.HELLO) {
            throw ProtocolException("Expected HELLO, got ${hello.type}")
        }
        val remoteEkBytes = validateVersion(hello.payload)

        // Generate ephemeral key pair
        ephemeralKeyPair = E2ECrypto.generateX25519KeyPair()

        // Send WELCOME with ephemeral key and auth
        val welcome = Message(MessageType.WELCOME, helloPayload())
        MessageCodec.write(output, welcome)

        // Compute ECDH and derive session key
        deriveSessionKeyAndCleanup(remoteEkBytes)
    }

    /**
     * Compute ECDH shared secret and derive session key, then drop ephemeral private key.
     */
    private fun deriveSessionKeyAndCleanup(remoteEkBytes: ByteArray) {
        val ephPriv = ephemeralKeyPair?.private
            ?: throw ProtocolException("No ephemeral key pair available")
        val secretHex = sharedSecretHex
            ?: throw ProtocolException("No shared secret available for session key derivation")
        val ecdhResult = E2ECrypto.rawX25519(ephPriv, remoteEkBytes)
        val sharedSecretBytes = E2ECrypto.hexToBytes(secretHex)
        sessionKey = E2ECrypto.deriveSessionKey(sharedSecretBytes, ecdhResult)
        // Drop ephemeral private key
        ephemeralKeyPair = null
    }

    // ── Pairing handshake ────────────────────────────────────────────

    private fun pairingResponderHandshake(pairing: SessionMode.Pairing) {
        // Send KEY_EXCHANGE with our public key (and optional name)
        val pubkeyHex = pairing.ownPublicKeyRaw.joinToString("") { "%02x".format(it) }
        val exchangeJson = JSONObject().apply {
            put("pubkey", pubkeyHex)
            localName?.let { put("name", it) }
            // Stable phone identity tag: the Mac scans for this instead of the
            // secret-derived tag, so one advertisement serves all paired Macs.
            // Absent on first pairing — the Mac then falls back to the
            // secret-derived tag, which equals the identity tag the phone adopts.
            pairing.identityTagHex?.let { put("tag", it) }
        }
        val keyExchange = Message(MessageType.KEY_EXCHANGE, exchangeJson.toString().toByteArray())
        MessageCodec.write(output, keyExchange)

        // Compute ECDH shared secret
        val sharedSecret = E2ECrypto.ecdhSharedSecret(pairing.ownPrivateKey, pairing.remotePublicKeyRaw)

        // Wait for KEY_CONFIRM from Mac (60s pairing timeout)
        val confirm = readWithTimeout(pairingTimeoutMs)
        if (confirm.type != MessageType.KEY_CONFIRM) {
            throw ProtocolException("Expected KEY_CONFIRM, got ${confirm.type}")
        }

        // Derive encryption key and verify confirmation
        val encKey = E2ECrypto.deriveKey(sharedSecret)
        val decrypted = try {
            E2ECrypto.open(confirm.payload, encKey)
        } catch (e: Exception) {
            throw ProtocolException("KEY_CONFIRM decryption failed: ${e.message}")
        }

        val expected = "cliprelay-paired".toByteArray()
        if (!decrypted.contentEquals(expected)) {
            throw ProtocolException("KEY_CONFIRM verification failed: unexpected plaintext")
        }

        // Notify callback of completed pairing
        callback.onPairingComplete(sharedSecret, remoteName = null)

        // Update shared secret and auth key for the subsequent v2 handshake
        val secretHex = sharedSecret.joinToString("") { "%02x".format(it) }
        this.sharedSecretHex = secretHex
        this.authKey = E2ECrypto.deriveAuthKey(sharedSecret)

        // Continue with normal HELLO/WELCOME handshake
        responderHandshake()
    }

    // ── Message loop ─────────────────────────────────────────────────

    /**
     * Blocking read loop. Call on a dedicated background thread after handshake.
     * Returns when the session is closed (either normally or on error).
     */
    fun listenForMessages() {
        // Start a reader thread that does blocking reads and enqueues messages
        startReaderThread()

        try {
            while (!closed.get()) {
                // Drain any queued CONFIG_UPDATE messages first
                val configMsg = configUpdateQueue.poll()
                if (configMsg != null) {
                    MessageCodec.write(output, configMsg)
                    continue
                }

                // Check for queued file transfers (one in flight at a time)
                if (!outboundFileBusy.get()) {
                    val file = fileQueue.poll()
                    if (file != null) {
                        doSendFileOffer(file)
                        continue
                    }
                }

                // Check for queued image transfers
                val imageItem = imageQueue.poll()
                if (imageItem != null) {
                    doSendImage(imageItem.first, imageItem.second)
                    continue
                }

                // Check for queued outbound transfers (short poll)
                val outbound = outboundQueue.poll(50, TimeUnit.MILLISECONDS)
                if (outbound != null) {
                    doSendClipboard(outbound)
                    continue
                }

                // Check for inbound messages (non-blocking)
                val item = inboundQueue.poll()
                if (item != null) {
                    when (item) {
                        is Message -> handleInbound(item)
                        is StreamClosed -> throw ProtocolException("Stream closed")
                        is Exception -> throw item
                    }
                }
            }
        } catch (e: Exception) {
            if (closed.compareAndSet(false, true)) {
                try { input.close() } catch (_: Exception) {}
                try { output.close() } catch (_: Exception) {}
                failQueuedFiles("Disconnected")
                callback.onSessionError(e)
            }
        }
    }

    /** Start a background thread that blocks on stream reads. */
    private fun startReaderThread() {
        readerThread = Thread({
            try {
                while (!closed.get()) {
                    val msg = MessageCodec.decode(input)
                    inboundQueue.put(msg)
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    inboundQueue.put(e)
                }
            }
        }, "session-reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleInbound(msg: Message) {
        when (msg.type) {
            MessageType.OFFER -> {
                val json = JSONObject(String(msg.payload))
                val type = json.optString("type", "text/plain")
                if (json.optString("kind") == "file") {
                    handleInboundFileOffer(json)
                } else if (type.startsWith("image/")) {
                    handleInboundImageOffer(msg)
                } else {
                    handleInboundOffer(msg)
                }
            }
            MessageType.CONFIG_UPDATE -> handleConfigUpdate(msg)
            MessageType.REJECT -> { /* handled in later task */ }
            MessageType.ERROR -> { /* handled in later task */ }
            else -> Log.w(tag, "Ignoring unexpected message type: ${msg.type}")
        }
    }

    // ── Outbound transfer ────────────────────────────────────────────

    /**
     * Queue plaintext clipboard data for sending. Thread-safe.
     * The actual transfer happens in the listen loop.
     * Session encrypts the data internally using the session key.
     */
    fun sendClipboard(plaintext: ByteArray) {
        if (closed.get()) return
        outboundQueue.put(plaintext)
    }

    private fun doSendClipboard(plaintext: ByteArray) {
        // Hash is computed over plaintext (for dedup across sessions)
        val key = sessionKey ?: throw ProtocolException("No session key available")
        val hash = sha256Hex(plaintext)
        val encryptedBlob = E2ECrypto.seal(plaintext, key)
        val offerJson = JSONObject().apply {
            put("hash", hash)
            put("size", encryptedBlob.size)
            put("type", "text/plain")
        }
        val offer = Message(MessageType.OFFER, offerJson.toString().toByteArray())
        MessageCodec.write(output, offer)

        // Wait for ACCEPT or DONE
        val response = readWithConfigUpdates(transferTimeoutMs)
        when (response.type) {
            MessageType.ACCEPT -> {
                // Send PAYLOAD
                val payload = Message(MessageType.PAYLOAD, encryptedBlob)
                MessageCodec.write(output, payload)

                // Wait for DONE
                val done = readWithConfigUpdates(transferTimeoutMs)
                if (done.type != MessageType.DONE) {
                    throw ProtocolException("Expected DONE, got ${done.type}")
                }
                callback.onTransferComplete(hash)
            }
            MessageType.DONE -> {
                // Receiver already had this hash — transfer complete (dedup)
                callback.onTransferComplete(hash)
            }
            else -> throw ProtocolException("Expected ACCEPT or DONE, got ${response.type}")
        }
    }

    // ── Outbound image transfer ─────────────────────────────────────

    /**
     * Queue an image for sending. Thread-safe.
     * The actual transfer happens in the listen loop via TCP.
     */
    fun sendImage(imageData: ByteArray, contentType: String) {
        if (closed.get()) return
        imageQueue.put(Pair(imageData, contentType))
    }

    private fun doSendImage(imageData: ByteArray, contentType: String) {
        val key = sessionKey ?: throw ProtocolException("No session key available")
        val hash = sha256Hex(imageData)
        val senderIp = NetworkUtil.getLocalIpAddress()
            ?: throw ProtocolException("No local IP address available")

        // Send OFFER over BLE
        val offerJson = JSONObject().apply {
            put("hash", hash)
            put("size", imageData.size)
            put("type", contentType)
            put("senderIp", senderIp)
            put("supportsNonce", true)
        }
        val offer = Message(MessageType.OFFER, offerJson.toString().toByteArray())
        MessageCodec.write(output, offer)

        // Read response: ACCEPT, REJECT, or ERROR
        val response = readWithConfigUpdates(transferTimeoutMs)
        when (response.type) {
            MessageType.ACCEPT -> {
                val acceptJson = JSONObject(String(response.payload))
                val tcpHost = acceptJson.getString("tcpHost")
                val tcpPort = acceptJson.getInt("tcpPort")
                // Parse optional tcpNonce (new receivers include this)
                // TODO(2026-05-01): Remove IP validation fallback — all clients should support tcpNonce by now
                val tcpNonce = acceptJson.optString("tcpNonce").takeIf { it.isNotEmpty() }?.let { hex ->
                    ByteArray(hex.length / 2) { i ->
                        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                    }
                }

                // Encrypt image
                val encrypted = E2ECrypto.seal(imageData, key)

                // Push via TCP with retry (2 attempts, 500ms pause)
                var lastError: Exception? = null
                for (attempt in 1..2) {
                    try {
                        TcpImageSender.send(
                            tcpHost,
                            tcpPort,
                            encrypted,
                            nonce = tcpNonce,
                            sourceIp = NetworkUtil.getLocalIpAddress(),
                        )
                        lastError = null
                        break
                    } catch (e: Exception) {
                        lastError = e
                        if (attempt < 2) Thread.sleep(500)
                    }
                }

                if (lastError != null) {
                    // Send ERROR over BLE
                    val errorJson = JSONObject().apply {
                        put("code", "connection_failed")
                    }
                    MessageCodec.write(output, Message(MessageType.ERROR, errorJson.toString().toByteArray()))
                    callback.onImageSendFailed(lastError.message ?: "TCP connection failed")
                    return
                }

                // Wait for DONE or ERROR
                val done = readWithConfigUpdates(transferTimeoutMs)
                when (done.type) {
                    MessageType.DONE -> {
                        callback.onTransferComplete(hash)
                    }
                    MessageType.ERROR -> {
                        val code = JSONObject(String(done.payload)).optString("code", "unknown")
                        Log.w(tag, "Receiver reported error after image transfer: $code")
                        callback.onImageSendFailed("Receiver error: $code")
                        return
                    }
                    else -> {
                        Log.w(tag, "Expected DONE or ERROR after image send, got ${done.type}")
                        callback.onImageSendFailed("Unexpected response: ${done.type}")
                        return
                    }
                }
            }
            MessageType.REJECT -> {
                val rejectJson = JSONObject(String(response.payload))
                val reason = rejectJson.optString("reason", "unknown")
                Log.i(tag, "Image rejected: $reason")
                callback.onImageRejected(reason)
            }
            MessageType.ERROR -> {
                val errorJson = JSONObject(String(response.payload))
                val code = errorJson.optString("code", "unknown")
                Log.w(tag, "Image error from receiver: $code")
            }
            else -> throw ProtocolException("Expected ACCEPT, REJECT, or ERROR, got ${response.type}")
        }
    }

    // ── Outbound file transfer ───────────────────────────────────────

    /**
     * Queue a file for sending. Thread-safe. Returns false when the session is closed
     * or the peer does not support file transfer (older app version).
     */
    fun sendFile(file: OutboundFile): Boolean {
        if (closed.get() || !remoteSupportsFiles) return false
        fileQueue.put(file)
        return true
    }

    private fun failQueuedFiles(reason: String) {
        while (true) {
            val f = fileQueue.poll() ?: break
            callback.onFileSendFailed(f.transferId, f.name, reason)
        }
    }

    /**
     * Send the OFFER and wait for ACCEPT over BLE, then stream the file over TCP on a
     * background thread so the BLE session stays responsive during long transfers.
     */
    private fun doSendFileOffer(file: OutboundFile) {
        val key = sessionKey ?: throw ProtocolException("No session key available")
        val senderIp = NetworkUtil.getLocalIpAddress()
        if (senderIp == null) {
            callback.onFileSendFailed(file.transferId, file.name, "Not connected to Wi-Fi")
            return
        }

        val offerJson = JSONObject().apply {
            put("kind", "file")
            put("transferId", file.transferId)
            put("name", file.name)
            put("type", file.mimeType)
            put("size", file.size)
            put("senderIp", senderIp)
            put("supportsNonce", true)
        }
        MessageCodec.write(output, Message(MessageType.OFFER, offerJson.toString().toByteArray()))

        val response = readWithConfigUpdates(transferTimeoutMs)
        when (response.type) {
            MessageType.ACCEPT -> {
                val acceptJson = JSONObject(String(response.payload))
                val tcpHost = acceptJson.getString("tcpHost")
                val tcpPort = acceptJson.getInt("tcpPort")
                val tcpNonce = acceptJson.optString("tcpNonce").takeIf { it.isNotEmpty() }
                    ?.let { E2ECrypto.hexToBytes(it) }
                outboundFileBusy.set(true)
                Thread({
                    try {
                        streamFile(file, key, tcpHost, tcpPort, tcpNonce)
                    } finally {
                        outboundFileBusy.set(false)
                    }
                }, "file-send").apply {
                    isDaemon = true
                    start()
                }
            }
            MessageType.REJECT -> {
                val reason = JSONObject(String(response.payload)).optString("reason", "unknown")
                Log.i(tag, "File rejected: $reason")
                callback.onFileSendFailed(file.transferId, file.name, rejectReasonText(reason))
            }
            MessageType.ERROR -> {
                val code = JSONObject(String(response.payload)).optString("code", "unknown")
                callback.onFileSendFailed(file.transferId, file.name, "Receiver error: $code")
            }
            else -> throw ProtocolException("Expected ACCEPT, REJECT, or ERROR, got ${response.type}")
        }
    }

    private fun streamFile(file: OutboundFile, key: SecretKey, host: String, port: Int, nonce: ByteArray?) {
        var socket: java.net.Socket? = null
        try {
            var lastError: Exception? = null
            for (attempt in 1..2) {
                try {
                    socket = TcpImageSender.connect(host, port, NetworkUtil.getLocalIpAddress())
                    lastError = null
                    break
                } catch (e: Exception) {
                    lastError = e
                    if (attempt < 2) Thread.sleep(500)
                }
            }
            val s = socket ?: throw TcpTransferException(
                "Could not reach the other device. Make sure both are on the same Wi-Fi network.",
                lastError
            )
            s.soTimeout = 60_000
            val out = java.io.BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            if (nonce != null) out.write(nonce)
            file.open().use { source ->
                FileStreamCodec.send(source, file.size, key, out) { sent ->
                    callback.onFileProgress(file.transferId, file.name, sent, file.size, outbound = true)
                }
            }
            out.flush()
            // Receiver answers once the file is verified and saved.
            s.soTimeout = 120_000
            val ack = s.getInputStream().read()
            if (ack == FileStreamCodec.ACK_OK) {
                callback.onFileSent(file.transferId, file.name)
            } else {
                callback.onFileSendFailed(file.transferId, file.name, "The other device could not save the file")
            }
        } catch (e: Exception) {
            Log.w(tag, "File send failed: ${e.message}")
            callback.onFileSendFailed(file.transferId, file.name, e.message ?: "Transfer failed")
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun rejectReasonText(reason: String): String = when (reason) {
        "size_exceeded" -> "File is too large"
        "storage_unavailable" -> "The other device could not store the file"
        else -> "Rejected by the other device ($reason)"
    }

    // ── Inbound file transfer ────────────────────────────────────────

    private fun handleInboundFileOffer(json: JSONObject) {
        val transferId = json.optString("transferId", "")
        val name = sanitizeFileName(json.optString("name", ""))
        val mimeType = json.optString("type", "application/octet-stream")
            .ifEmpty { "application/octet-stream" }
        val size = json.optLong("size", -1)

        fun reply(type: MessageType, vararg fields: Pair<String, Any>) {
            val obj = JSONObject().apply {
                put("transferId", transferId)
                fields.forEach { (k, v) -> put(k, v) }
            }
            MessageCodec.write(output, Message(type, obj.toString().toByteArray()))
        }

        if (size < 0 || size > FileStreamCodec.MAX_FILE_SIZE) {
            reply(MessageType.REJECT, "reason" to "size_exceeded")
            return
        }
        val key = sessionKey ?: throw ProtocolException("No session key available")

        val sink = try {
            callback.openFileSink(transferId, name, mimeType, size)
        } catch (e: Exception) {
            Log.w(tag, "openFileSink failed: ${e.message}")
            null
        }
        if (sink == null) {
            reply(MessageType.REJECT, "reason" to "storage_unavailable")
            return
        }

        val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val receiver = TcpImageReceiver(
            expectedSize = 0,
            allowedSenderIp = null,
            tcpNonce = nonce,
            noConnectionTimeoutMs = 30_000,
            transferTimeoutMs = 60_000,
        )
        val serverInfo = try {
            receiver.start()
        } catch (e: Exception) {
            sink.abort()
            reply(MessageType.ERROR, "code" to "server_start_failed")
            return
        }
        reply(
            MessageType.ACCEPT,
            "tcpHost" to serverInfo.host,
            "tcpPort" to serverInfo.port,
            "tcpNonce" to nonce.joinToString("") { "%02x".format(it) },
        )

        Thread({
            var socket: java.net.Socket? = null
            try {
                socket = receiver.acceptClient()
                receiver.close()
                val input = java.io.BufferedInputStream(socket.getInputStream(), 64 * 1024)
                FileStreamCodec.receive(input, size, key, sink.output) { received ->
                    callback.onFileProgress(transferId, name, received, size, outbound = false)
                }
                val location = sink.commit()
                try {
                    socket.getOutputStream().write(FileStreamCodec.ACK_OK)
                    socket.getOutputStream().flush()
                } catch (_: Exception) {}
                callback.onFileReceived(transferId, name, mimeType, location)
            } catch (e: Exception) {
                Log.w(tag, "File receive failed: ${e.message}")
                sink.abort()
                try {
                    socket?.getOutputStream()?.write(FileStreamCodec.ACK_FAIL)
                    socket?.getOutputStream()?.flush()
                } catch (_: Exception) {}
                callback.onFileReceiveFailed(transferId, name, e.message ?: "Transfer failed")
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                receiver.close()
            }
        }, "file-receive").apply {
            isDaemon = true
            start()
        }
    }

    // ── Inbound image transfer ──────────────────────────────────────

    private fun handleInboundImageOffer(msg: Message) {
        val json = JSONObject(String(msg.payload))
        val contentType = json.getString("type")
        val size = json.getInt("size")
        val hash = json.getString("hash")
        val senderIp = json.optString("senderIp").takeIf { it.isNotEmpty() }

        // Check richMediaEnabled
        val sp = settingsProvider
        if (sp == null || !sp.isRichMediaEnabled()) {
            val rejectJson = JSONObject().apply {
                put("reason", "feature_disabled")
            }
            MessageCodec.write(output, Message(MessageType.REJECT, rejectJson.toString().toByteArray()))
            return
        }

        // Check size <= 10MB
        val maxSize = 10 * 1024 * 1024
        if (size > maxSize) {
            val rejectJson = JSONObject().apply {
                put("reason", "size_exceeded")
            }
            MessageCodec.write(output, Message(MessageType.REJECT, rejectJson.toString().toByteArray()))
            return
        }

        // Check device awake state (Android only)
        if (!callback.isDeviceAwake()) {
            val rejectJson = JSONObject().apply {
                put("reason", "device_locked")
            }
            MessageCodec.write(output, Message(MessageType.REJECT, rejectJson.toString().toByteArray()))
            return
        }

        // Cancel any in-flight transfer
        activeReceiver?.cancel()

        // GCM overhead is 28 bytes (12 nonce + 16 tag)
        val expectedSize = size + 28
        // Only use nonce validation when the sender advertises support;
        // old senders without supportsNonce fall back to IP validation.
        val supportsNonce = json.optBoolean("supportsNonce", false)
        val tcpNonce = if (supportsNonce) {
            ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        } else null

        val receiver = TcpImageReceiver(
            expectedSize = expectedSize,
            allowedSenderIp = senderIp,
            tcpNonce = tcpNonce,
        )
        activeReceiver = receiver

        try {
            val serverInfo = receiver.start()

            // Send ACCEPT with TCP server info (and nonce when sender supports it)
            val acceptJson = JSONObject().apply {
                put("tcpHost", serverInfo.host)
                put("tcpPort", serverInfo.port)
                if (tcpNonce != null) {
                    put("tcpNonce", tcpNonce.joinToString("") { "%02x".format(it) })
                }
            }
            MessageCodec.write(output, Message(MessageType.ACCEPT, acceptJson.toString().toByteArray()))

            // Await TCP data
            val encrypted = receiver.receive()

            // Decrypt
            val key = sessionKey ?: throw ProtocolException("No session key available")
            val plaintext = E2ECrypto.open(encrypted, key)

            // Verify SHA-256 hash
            val actualHash = sha256Hex(plaintext)
            if (actualHash != hash) {
                val errorJson = JSONObject().apply {
                    put("code", "hash_mismatch")
                }
                MessageCodec.write(output, Message(MessageType.ERROR, errorJson.toString().toByteArray()))
                return
            }

            // Send DONE
            val doneJson = JSONObject().apply {
                put("hash", hash)
                put("ok", true)
            }
            MessageCodec.write(output, Message(MessageType.DONE, doneJson.toString().toByteArray()))

            // Notify callback
            callback.onImageReceived(plaintext, contentType, hash)
        } catch (e: TcpTransferException) {
            val errorJson = JSONObject().apply {
                put("code", "transfer_failed")
            }
            MessageCodec.write(output, Message(MessageType.ERROR, errorJson.toString().toByteArray()))
        } catch (e: Exception) {
            Log.w(tag, "Image receive failed: ${e.message}")
            val errorJson = JSONObject().apply {
                put("code", "transfer_failed")
                put("message", e.message ?: "unknown")
            }
            MessageCodec.write(output, Message(MessageType.ERROR, errorJson.toString().toByteArray()))
        } finally {
            receiver.close()
            activeReceiver = null
        }
    }

    // ── Inbound transfer ─────────────────────────────────────────────

    private fun handleInboundOffer(msg: Message) {
        val json = JSONObject(String(msg.payload))
        val hash = json.getString("hash")

        if (callback.hasHash(hash)) {
            // Already have this — skip PAYLOAD, send DONE immediately
            val doneJson = JSONObject().apply {
                put("hash", hash)
                put("ok", true)
            }
            val done = Message(MessageType.DONE, doneJson.toString().toByteArray())
            MessageCodec.write(output, done)
            return
        }

        // Send ACCEPT
        val accept = Message(MessageType.ACCEPT, ByteArray(0))
        MessageCodec.write(output, accept)

        // Wait for PAYLOAD
        val payload = readWithConfigUpdates(transferTimeoutMs)
        if (payload.type != MessageType.PAYLOAD) {
            throw ProtocolException("Expected PAYLOAD, got ${payload.type}")
        }

        // Decrypt payload
        val key = sessionKey ?: throw ProtocolException("No session key available")
        val plaintext = E2ECrypto.open(payload.payload, key)

        // Verify hash against plaintext
        val actualHash = sha256Hex(plaintext)
        if (actualHash != hash) {
            throw ProtocolException("Hash mismatch: expected $hash, got $actualHash")
        }

        // Notify callback with plaintext
        callback.onClipboardReceived(plaintext, hash)

        // Send DONE
        val doneJson = JSONObject().apply {
            put("hash", hash)
            put("ok", true)
        }
        val done = Message(MessageType.DONE, doneJson.toString().toByteArray())
        MessageCodec.write(output, done)
    }

    // ── Lifecycle ────────────────────────────────────────────────────

    /**
     * Close the session. Can be called from any thread.
     * Interrupts any blocking reads.
     */
    fun close() {
        if (closed.compareAndSet(false, true)) {
            // Clear any ephemeral key material
            ephemeralKeyPair = null
            sessionKey = null
            try { input.close() } catch (_: Exception) {}
            try { output.close() } catch (_: Exception) {}
            failQueuedFiles("Disconnected")
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────

    /**
     * Read a message with timeout. Used during handshake and within transfer flows.
     * During the listen loop, messages come from the inbound queue instead.
     */
    private fun readWithTimeout(timeoutMs: Long): Message {
        // If the reader thread is running, read from the inbound queue
        if (readerThread != null) {
            return readFromQueueWithTimeout(timeoutMs)
        }
        // Otherwise (during handshake), read directly from the stream
        return readDirectWithTimeout(timeoutMs)
    }

    /**
     * Read the next transfer-related message while allowing CONFIG_UPDATE to
     * arrive out of band. Settings changes should not poison an active
     * transfer's request/response flow.
     */
    private fun readWithConfigUpdates(timeoutMs: Long): Message {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed.get()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw ProtocolException("Timeout waiting for message (${timeoutMs}ms)")
            }

            val msg = readWithTimeout(remaining)
            if (msg.type == MessageType.CONFIG_UPDATE) {
                handleConfigUpdate(msg)
                continue
            }
            return msg
        }
        throw ProtocolException("Session closed while waiting for message")
    }

    private fun readDirectWithTimeout(timeoutMs: Long): Message {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed.get()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw ProtocolException("Timeout waiting for message (${timeoutMs}ms)")
            }
            if (input.available() > 0) {
                return MessageCodec.decode(input)
            }
            Thread.sleep(10.coerceAtMost(remaining.toInt()).toLong())
        }
        throw ProtocolException("Session closed while waiting for message")
    }

    private fun readFromQueueWithTimeout(timeoutMs: Long): Message {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed.get()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw ProtocolException("Timeout waiting for message (${timeoutMs}ms)")
            }
            val waitMs = remaining.coerceAtMost(50)
            val item = inboundQueue.poll(waitMs, TimeUnit.MILLISECONDS)
            if (item != null) {
                return when (item) {
                    is Message -> item
                    is Exception -> throw item
                    else -> throw ProtocolException("Stream closed")
                }
            }
        }
        throw ProtocolException("Session closed while waiting for message")
    }

    private fun helloPayload(): ByteArray {
        val json = JSONObject()
        json.put("version", 2)
        localName?.let { json.put("name", it) }

        // Include ephemeral key and auth for v2 handshake (Normal mode only)
        val ak = authKey
        val ekp = ephemeralKeyPair
        if (ak != null && ekp != null) {
            val ekBytes = E2ECrypto.x25519PublicKeyToRaw(ekp.public)
            val ekHex = ekBytes.joinToString("") { "%02x".format(it) }
            json.put("ek", ekHex)
            val authBytes = E2ECrypto.hmacAuth(ekBytes, ak)
            val authHex = authBytes.joinToString("") { "%02x".format(it) }
            json.put("auth", authHex)
        }

        // Optional capabilities understood by this client (ignored by older peers)
        json.put("features", JSONArray().put("file"))

        // Include settings if available
        settingsProvider?.let { sp ->
            val settings = JSONObject()
            settings.put("richMediaEnabled", sp.isRichMediaEnabled())
            settings.put("richMediaEnabledChangedAt", sp.getRichMediaEnabledChangedAt())
            json.put("settings", settings)
        }

        return json.toString().toByteArray()
    }

    /**
     * Validate handshake payload: version must be 2, ek must be valid, auth must verify.
     * Returns the remote ephemeral public key bytes.
     */
    private fun validateVersion(payload: ByteArray): ByteArray {
        val json = JSONObject(String(payload))
        val version = json.optInt("version", 0)
        if (version != 2) {
            throw VersionMismatchException(version)
        }
        remoteName = if (json.has("name")) json.getString("name") else null
        val features = json.optJSONArray("features")
        remoteSupportsFiles = features != null &&
            (0 until features.length()).any { features.optString(it) == "file" }

        // Validate ephemeral key
        val ekHex = json.optString("ek", "")
        if (ekHex.length != 64 || !ekHex.matches(Regex("[0-9a-fA-F]{64}"))) {
            throw ProtocolException("Invalid ephemeral key")
        }
        val remoteEkBytes = E2ECrypto.hexToBytes(ekHex)

        // Validate auth HMAC
        val authHex = json.optString("auth", "")
        if (authHex.isEmpty()) {
            throw ProtocolException("Authentication failed")
        }
        val authBytes = E2ECrypto.hexToBytes(authHex)
        val ak = authKey
        if (ak != null) {
            if (!E2ECrypto.verifyAuth(remoteEkBytes, ak, authBytes)) {
                throw ProtocolException("Authentication failed")
            }
        } else {
            // Multiple paired Macs: the HMAC identifies which one is connecting.
            val matched = candidateSecretsHex.firstOrNull { secretHex ->
                val candidateKey = E2ECrypto.deriveAuthKey(E2ECrypto.hexToBytes(secretHex))
                E2ECrypto.verifyAuth(remoteEkBytes, candidateKey, authBytes)
            } ?: throw ProtocolException("Authentication failed")
            sharedSecretHex = matched
            authKey = E2ECrypto.deriveAuthKey(E2ECrypto.hexToBytes(matched))
        }

        // Resolve settings with last-write-wins
        resolveSettings(json)

        return remoteEkBytes
    }

    /**
     * Resolve remote settings using last-write-wins. If the remote has a newer
     * `richMediaEnabledChangedAt`, persist the remote value locally.
     */
    private fun resolveSettings(json: JSONObject) {
        val sp = settingsProvider ?: return
        val remoteSettings = json.optJSONObject("settings") ?: return
        val remoteEnabled = remoteSettings.optBoolean("richMediaEnabled", false)
        val remoteChangedAt = remoteSettings.optLong("richMediaEnabledChangedAt", 0)
        val localChangedAt = sp.getRichMediaEnabledChangedAt()
        if (remoteChangedAt > localChangedAt) {
            sp.setRichMediaEnabled(remoteEnabled, remoteChangedAt)
            callback.onRichMediaSettingChanged(remoteEnabled)
        }
    }

    // ── CONFIG_UPDATE ────────────────────────────────────────────────

    /**
     * Handle an inbound CONFIG_UPDATE message. Applies last-write-wins to the
     * rich-media setting.
     */
    private fun handleConfigUpdate(msg: Message) {
        val sp = settingsProvider ?: return
        val json = JSONObject(String(msg.payload))
        val remoteEnabled = json.optBoolean("richMediaEnabled", false)
        val remoteChangedAt = json.optLong("richMediaEnabledChangedAt", 0)
        val localChangedAt = sp.getRichMediaEnabledChangedAt()
        if (remoteChangedAt > localChangedAt) {
            sp.setRichMediaEnabled(remoteEnabled, remoteChangedAt)
            callback.onRichMediaSettingChanged(remoteEnabled)
        }
    }

    /**
     * Send a CONFIG_UPDATE message with the current rich-media settings.
     * Can be called from any thread; the message is enqueued for the listen loop.
     */
    fun sendConfigUpdate() {
        if (closed.get()) return
        val sp = settingsProvider ?: return
        val json = JSONObject()
        json.put("richMediaEnabled", sp.isRichMediaEnabled())
        json.put("richMediaEnabledChangedAt", sp.getRichMediaEnabledChangedAt())
        val msg = Message(MessageType.CONFIG_UPDATE, json.toString().toByteArray())
        configUpdateQueue.put(msg)
    }

    companion object {
        /** Strip path components and control characters so a peer can't escape the download folder. */
        fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\')
            val cleaned = base.filter { it >= ' ' && it != ':' && it != '\u007f' }.trim().trimStart('.')
            val limited = if (cleaned.length > 180) {
                val ext = cleaned.substringAfterLast('.', "")
                if (ext.isNotEmpty() && ext.length <= 10) cleaned.take(170) + "." + ext else cleaned.take(180)
            } else cleaned
            return limited.ifEmpty { "file" }
        }

        internal fun sha256Hex(data: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            return digest.digest(data).joinToString("") { "%02x".format(it) }
        }
    }
}

interface SessionCallback {
    fun onSessionReady()
    fun onClipboardReceived(plaintext: ByteArray, hash: String)
    fun onTransferComplete(hash: String)
    fun onSessionError(error: Exception)
    fun hasHash(hash: String): Boolean
    fun onPairingComplete(sharedSecret: ByteArray, remoteName: String?) {}
    fun onRichMediaSettingChanged(enabled: Boolean) {}
    fun onImageReceived(data: ByteArray, contentType: String, hash: String) {}
    fun onImageRejected(reason: String) {}
    fun onImageSendFailed(reason: String) {}
    fun isDeviceAwake(): Boolean = true

    // File transfer (all may be called from background threads)
    fun openFileSink(transferId: String, name: String, mimeType: String, size: Long): InboundFileSink? = null
    fun onFileProgress(transferId: String, name: String, bytes: Long, total: Long, outbound: Boolean) {}
    fun onFileSent(transferId: String, name: String) {}
    fun onFileSendFailed(transferId: String, name: String, reason: String) {}
    fun onFileReceived(transferId: String, name: String, mimeType: String, location: String?) {}
    fun onFileReceiveFailed(transferId: String, name: String, reason: String) {}
}
