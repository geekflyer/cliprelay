package org.cliprelay.ui

// Opens shared/picked files while the calling activity still holds the URI grant,
// then hands the open descriptors to ClipRelayService for transfer to the Mac.

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.cliprelay.protocol.Session
import org.cliprelay.service.ClipRelayService
import org.cliprelay.service.PendingFileRegistry
import org.cliprelay.service.SharedFileSource

object FileShareForwarder {
    private const val TAG = "FileShareForwarder"

    /**
     * Opens [uris] on a background thread and forwards them to the service.
     * [onDone] runs on the main thread with the number of files queued; the activity
     * should finish only after it fires, so the URI grant outlives the open() calls.
     */
    fun forward(activity: Activity, uris: List<Uri>, onDone: (Int) -> Unit) {
        val appContext = activity.applicationContext
        val resolver = activity.contentResolver
        Thread({
            val sources = uris.distinct().mapNotNull { uri ->
                try {
                    val (name, _) = queryNameAndSize(activity, uri)
                    val mime = resolver.getType(uri) ?: "application/octet-stream"
                    val pfd = resolver.openFileDescriptor(uri, "r") ?: return@mapNotNull null
                    SharedFileSource.from(pfd, displayName(name ?: uri.lastPathSegment, mime), mime, appContext.cacheDir)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not open $uri: ${e.message}")
                    null
                }
            }
            Handler(Looper.getMainLooper()).post {
                if (sources.isEmpty()) {
                    Toast.makeText(appContext, "Could not read the selected file", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return@post
                }
                val token = PendingFileRegistry.put(sources)
                val intent = Intent(appContext, ClipRelayService::class.java).apply {
                    action = ClipRelayService.ACTION_PUSH_FILES
                    putExtra(ClipRelayService.EXTRA_FILE_TOKEN, token)
                }
                val started = runCatching { ContextCompat.startForegroundService(appContext, intent) }.isSuccess
                if (!started) {
                    PendingFileRegistry.take(token)?.forEach { it.release() }
                    Toast.makeText(appContext, "Could not start ClipRelay service", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return@post
                }
                val label = if (sources.size == 1) sources[0].name else "${sources.size} files"
                Toast.makeText(appContext, "Sending $label to Mac\u2026", Toast.LENGTH_SHORT).show()
                onDone(sources.size)
            }
        }, "file-share-open").start()
    }

    /** Sanitized name; appends an extension from the MIME type when the provider omitted one. */
    private fun displayName(raw: String?, mime: String): String {
        val base = Session.sanitizeFileName(raw ?: "file")
        if (base.substringAfterLast('.', "").isNotEmpty()) return base
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        return if (ext.isNullOrEmpty()) base else "$base.$ext"
    }

    private fun queryNameAndSize(activity: Activity, uri: Uri): Pair<String?, Long?> {
        return try {
            activity.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                if (!c.moveToFirst()) return null to null
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                val name = if (ni >= 0 && !c.isNull(ni)) c.getString(ni) else null
                val size = if (si >= 0 && !c.isNull(si)) c.getLong(si) else null
                name to size
            } ?: (null to null)
        } catch (_: Exception) {
            null to null
        }
    }
}
