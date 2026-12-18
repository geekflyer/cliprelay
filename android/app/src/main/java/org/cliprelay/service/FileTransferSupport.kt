package org.cliprelay.service

// File-transfer plumbing for the Android side: outbound file sources handed over from
// share/picker activities, the MediaStore Downloads sink for inbound files, and
// progress/result notifications.

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import org.cliprelay.protocol.InboundFileSink
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A file chosen for sending. Backed either by a seekable file descriptor (opened by the
 * activity while it still held the URI grant) or by a private cache copy. Supports
 * several concurrent readers (one per connected Mac) via positional reads.
 * Reference-counted: the descriptor/cache copy is released when the last user is done.
 */
class SharedFileSource private constructor(
    val name: String,
    val mimeType: String,
    val size: Long,
    private var pfd: ParcelFileDescriptor?,
    private var cacheFile: File?,
) {
    private val refs = AtomicInteger(1)
    private val channel: FileChannel? = pfd?.let { FileInputStream(it.fileDescriptor).channel }

    fun openStream(): InputStream {
        cacheFile?.let { return FileInputStream(it) }
        val ch = channel ?: throw IllegalStateException("Source released")
        return PositionalInputStream(ch)
    }

    fun retain() { refs.incrementAndGet() }

    fun release() {
        if (refs.decrementAndGet() == 0) {
            runCatching { channel?.close() }
            runCatching { pfd?.close() }
            pfd = null
            cacheFile?.delete()
            cacheFile = null
        }
    }

    companion object {
        /**
         * Wrap an already-open descriptor. Non-seekable descriptors (pipes from some
         * providers) or unknown sizes are copied into [cacheDir] first.
         */
        fun from(
            pfd: ParcelFileDescriptor,
            name: String,
            mimeType: String,
            cacheDir: File,
        ): SharedFileSource {
            val statSize = pfd.statSize
            if (statSize >= 0) {
                return SharedFileSource(name, mimeType, statSize, pfd, null)
            }
            val dir = File(cacheDir, "outbound_files").apply { mkdirs() }
            val copy = File(dir, UUID.randomUUID().toString())
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                copy.outputStream().use { input.copyTo(it, 64 * 1024) }
            }
            return SharedFileSource(name, mimeType, copy.length(), null, copy)
        }
    }

    /** InputStream over a FileChannel using positional reads, so readers don't share an offset. */
    private class PositionalInputStream(private val ch: FileChannel) : InputStream() {
        private var pos = 0L
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = ch.read(ByteBuffer.wrap(b, off, len), pos)
            if (n > 0) pos += n
            return n
        }
        // The channel is owned by SharedFileSource; closing a reader must not close it.
        override fun close() {}
    }
}

/** In-process hand-off of opened files from an activity to ClipRelayService. */
object PendingFileRegistry {
    private val pending = ConcurrentHashMap<String, List<SharedFileSource>>()

    fun put(sources: List<SharedFileSource>): String {
        val token = UUID.randomUUID().toString()
        pending[token] = sources
        return token
    }

    fun take(token: String): List<SharedFileSource>? = pending.remove(token)
}

/** Writes an inbound file into the public Downloads/ClipRelay folder via MediaStore. */
class DownloadsFileSink(context: Context, name: String, mimeType: String) : InboundFileSink {
    private val resolver = context.contentResolver
    private val uri: Uri
    override val output: OutputStream

    init {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, resolveMimeType(name, mimeType))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ClipRelay")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        val raw = try {
            resolver.openOutputStream(uri, "w") ?: throw IllegalStateException("No output stream")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        output = BufferedOutputStream(raw, 256 * 1024)
    }

    override fun commit(): String {
        output.close()
        val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        resolver.update(uri, values, null, null)
        return uri.toString()
    }

    override fun abort() {
        runCatching { output.close() }
        runCatching { resolver.delete(uri, null, null) }
    }

    companion object {
        /** Prefer the type implied by the extension so MediaStore doesn't append a second one. */
        fun resolveMimeType(name: String, fallback: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            val byExt = if (ext.isNotEmpty()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
            return byExt ?: fallback.ifEmpty { "application/octet-stream" }
        }
    }
}

/** Progress and result notifications for file transfers. */
class FileTransferNotifier(private val context: Context) {
    companion object {
        private const val CHANNEL_PROGRESS = "file_transfer_progress"
        private const val CHANNEL_RESULT = "file_transfer_result"
        private const val PROGRESS_INTERVAL_MS = 500L
    }

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val lastUpdate = ConcurrentHashMap<String, Long>()

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "File transfers in progress", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, "Files sent and received", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun idFor(transferId: String) = 0x5000_0000 or (transferId.hashCode() and 0x0fff_ffff)

    fun progress(transferId: String, name: String, bytes: Long, total: Long, outbound: Boolean, peer: String?) {
        val now = SystemClock.elapsedRealtime()
        val last = lastUpdate[transferId]
        if (last != null && now - last < PROGRESS_INTERVAL_MS && bytes < total) return
        lastUpdate[transferId] = now
        val pct = if (total > 0) ((bytes * 100) / total).toInt() else 100
        val title = if (outbound) "Sending $name" else "Receiving $name"
        val detail = "${Formatter.formatShortFileSize(context, bytes)} of ${Formatter.formatShortFileSize(context, total)}" +
            (peer?.let { if (outbound) " \u2192 $it" else " from $it" } ?: "")
        val n = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(if (outbound) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(detail)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { manager.notify(idFor(transferId), n) }
    }

    fun sent(transferId: String, name: String, peer: String?) {
        lastUpdate.remove(transferId)
        val n = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Sent to ${peer ?: "Mac"}")
            .setContentText(name)
            .setAutoCancel(true)
            .setSilent(true)
            .build()
        runCatching { manager.notify(idFor(transferId), n) }
    }

    fun received(transferId: String, name: String, mimeType: String, location: String?, peer: String?) {
        lastUpdate.remove(transferId)
        val builder = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Received from ${peer ?: "Mac"}")
            .setContentText("$name \u2022 saved to Downloads/ClipRelay")
            .setAutoCancel(true)
        if (location != null) {
            val uri = Uri.parse(location)
            val resolvedType = DownloadsFileSink.resolveMimeType(name, mimeType)
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, resolvedType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val open = Intent.createChooser(view, name).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            builder.setContentIntent(
                PendingIntent.getActivity(
                    context, idFor(transferId), open,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            val share = Intent(Intent.ACTION_SEND).apply {
                setType(resolvedType)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val shareChooser = Intent.createChooser(share, null).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            builder.addAction(
                0, "Share",
                PendingIntent.getActivity(
                    context, idFor(transferId) + 1, shareChooser,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        runCatching { manager.notify(idFor(transferId), builder.build()) }
    }

    fun failed(transferId: String, name: String, reason: String, outbound: Boolean) {
        lastUpdate.remove(transferId)
        val n = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(if (outbound) "Could not send $name" else "Could not receive $name")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(idFor(transferId), n) }
    }

    /** Simple one-off message (e.g. "Not connected"). */
    fun message(title: String, text: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(0x4fff_0001, n) }
    }
}
