/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.UUID

/** Parse only. No provider queries, bytes read or jobs started on receipt of an external intent. */
internal fun sharedUris(intent: Intent): List<Uri> {
    val fromExtras = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return emptyList()
    }
    val clip = intent.clipData
    val inputs = if (fromExtras.isNotEmpty() || clip == null) fromExtras else {
        List(clip.itemCount) { requireNotNull(clip.getItemAt(it).uri) }
    }
    require(inputs.all { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() })
    return inputs.distinct()
}

/** Only called after the user presses Compress. The DB takes ownership on successful insertion. */
internal suspend fun enqueueShared(context: Context, uris: List<Uri>): String {
    require(uris.isNotEmpty())
    val staged = mutableListOf<File>()
    val root = File(context.noBackupFilesDir, "refrapro-share")
    check(root.isDirectory || root.mkdirs())
    var committed = false
    try {
        val items = uris.map { uri ->
            currentCoroutineContext().ensureActive()
            // Never use the app's own general library permissions to read on another app's behalf.
            check(uri.scheme == ContentResolver.SCHEME_CONTENT)
            check(context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
            @Suppress("DEPRECATION")
            val owner = context.packageManager.resolveContentProvider(requireNotNull(uri.authority).substringAfterLast('@'), 0)
            check(owner?.applicationInfo?.uid != Process.myUid())
            val resolver = context.contentResolver
            val mime = requireNotNull(resolver.getType(uri)).substringBefore(';').lowercase()
            require(mime.startsWith("image/") || mime.startsWith("video/"))
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                ?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) } ?: "bin"
            // The provider's name is presentation data only. Never use it as part of a local path.
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()?.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")?.take(60)?.trim(' ', '.')
                ?.takeIf { it.isNotBlank() } ?: "shared.$extension"
            val target = File(root, "${UUID.randomUUID()}.$extension")
            check(target.createNewFile())
            staged += target
            val coroutine = currentCoroutineContext()
            resolver.openInputStream(uri)?.use { source ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var remaining = 0L
                    while (true) {
                        coroutine.ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) throw IOException("Empty read")
                        if (remaining < read) remaining = minOf(8L shl 20, root.usableSpace - (32L shl 20))
                        if (remaining < read) throw IOException("Insufficient staging space")
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    output.fd.sync()
                }
            } ?: throw IOException("Cannot read shared media")
            check(target.length() > 0)
            ProBatchItem(
                batchId = "", uri = Uri.fromFile(target).toString(), displayName = name,
                mime = mime, mediaId = 0L, originalSize = target.length(), status = "QUEUED",
                outputUri = null, reason = null, dateTaken = ProMediaStore.dateTaken(context, uri),
            )
        }
        currentCoroutineContext().ensureActive()
        check(ProRuntime.settingsStore.load().anyCompressionEntry)
        return ProRuntime.db.createBatch(items, "KEEP").also { committed = true }
    } finally {
        if (!committed) staged.forEach { it.delete() }
    }
}
