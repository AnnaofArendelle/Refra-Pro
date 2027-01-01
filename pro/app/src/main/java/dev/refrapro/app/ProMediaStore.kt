/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Col
import java.io.File

data class LocalMediaRecord(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val mime: String,
    val size: Long,
    val dateModified: Long,
    val dateTaken: Long?,
    val relativePath: String?,
    val isVideo: Boolean,
)

internal object ProMediaStore {
    const val IMAGE_ALBUM = "Pictures/Refra Pro/"
    const val VIDEO_ALBUM = "Movies/Refra Pro/"

    private fun collection(video: Boolean, volume: String): Uri = if (video)
        MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)

    fun queryAll(context: Context, limit: Int = Int.MAX_VALUE): List<LocalMediaRecord> =
        (queryCollection(context, false, limit) + queryCollection(context, true, limit))
            .sortedByDescending { it.dateModified }.take(limit)

    /** Ambiguous IDs must not select the wrong removable volume. */
    fun queryById(context: Context, id: Long): LocalMediaRecord? =
        (queryCollection(context, false, 2, id) + queryCollection(context, true, 2, id)).singleOrNull()

    /** A single indexed lookup. Resolve the synthetic external volume only for a unique row. */
    fun badgeRow(context: Context, mediaId: Long, uri: Uri): Pair<LocalMediaRecord, Long?>? {
        if (badgeId(uri) != mediaId) return null
        val volume = uri.pathSegments.first()
        if (volume == MediaStore.VOLUME_INTERNAL) return null
        val columns = mutableListOf(Col._ID, Col.DISPLAY_NAME, Col.MIME_TYPE, Col.SIZE, Col.DATE_MODIFIED,
            Col.RELATIVE_PATH, Col.DATE_TAKEN, Col.VOLUME_NAME, MediaStore.Files.FileColumns.MEDIA_TYPE)
        if (Build.VERSION.SDK_INT >= 30) columns += Col.GENERATION_MODIFIED
        val selection = "${Col._ID}=? AND ${Col.IS_PENDING}=0" +
            if (Build.VERSION.SDK_INT >= 30) " AND ${Col.IS_TRASHED}=0" else ""
        return context.contentResolver.query(MediaStore.Files.getContentUri(volume), columns.toTypedArray(),
            selection, arrayOf(mediaId.toString()), null)?.use { c ->
            if (c.count != 1 || !c.moveToFirst() || c.getLong(0) != mediaId) return null
            val actual = c.getString(7) ?: return null
            if (actual == MediaStore.VOLUME_INTERNAL || (volume != MediaStore.VOLUME_EXTERNAL && volume != actual)) return null
            val video = when (c.getInt(8)) {
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> false
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> true
                else -> return null
            }
            val mime = c.getString(2) ?: return null
            if (!mime.startsWith(if (video) "video/" else "image/")) return null
            if (uri != ContentUris.withAppendedId(collection(video, volume), mediaId) &&
                uri != MediaStore.Files.getContentUri(volume, mediaId)) return null
            val canonical = ContentUris.withAppendedId(collection(video, actual), mediaId)
            LocalMediaRecord(mediaId, canonical, c.getString(1) ?: "media", mime, c.getLong(3),
                c.getLong(4) * 1000L, c.getLong(6).takeIf { it > 0 }, c.getString(5), video) to
                if (Build.VERSION.SDK_INT >= 30) c.getLong(9) else null
        }
    }

    fun badgeId(uri: Uri?): Long? {
        if (uri == null || uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY ||
            uri.query != null || uri.fragment != null) return null
        val path = uri.pathSegments
        if (!(path.size == 3 && path[1] == "file") &&
            !(path.size == 4 && (path[1] == "images" || path[1] == "video") && path[2] == "media")) return null
        return path.last().toLongOrNull()?.takeIf { it > 0 }
    }

    private fun queryCollection(context: Context, video: Boolean, limit: Int, id: Long? = null): List<LocalMediaRecord> {
        val columns = arrayOf(Col._ID, Col.DISPLAY_NAME, Col.MIME_TYPE, Col.SIZE, Col.DATE_MODIFIED,
            Col.RELATIVE_PATH, Col.DATE_TAKEN, Col.VOLUME_NAME)
        val selection = buildString {
            append("${Col.IS_PENDING}=0")
            if (Build.VERSION.SDK_INT >= 30) append(" AND ${Col.IS_TRASHED}=0")
            if (id != null) append(" AND ${Col._ID}=?")
        }
        return try {
            context.contentResolver.query(collection(video, MediaStore.VOLUME_EXTERNAL), columns,
                selection, id?.let { arrayOf(it.toString()) }, "${Col.DATE_MODIFIED} DESC")?.use { rows ->
                buildList {
                    while (size < limit && rows.moveToNext()) {
                        val volume = rows.getString(7) ?: continue
                        val mediaId = rows.getLong(0)
                        val mime = rows.getString(2) ?: continue
                        if (!mime.startsWith(if (video) "video/" else "image/")) continue
                        add(LocalMediaRecord(mediaId, ContentUris.withAppendedId(collection(video, volume), mediaId),
                            rows.getString(1) ?: "media", mime, rows.getLong(3), rows.getLong(4) * 1000L,
                            rows.getLong(6).takeIf { it > 0 }, rows.getString(5), video))
                    }
                }
            }.orEmpty()
        } catch (_: SecurityException) { emptyList() }
        catch (_: IllegalArgumentException) { emptyList() }
    }

    fun dateTaken(context: Context, uri: Uri): Long? = try {
        context.contentResolver.query(uri, arrayOf(Col.DATE_TAKEN), null, null, null)?.use {
            if (it.moveToFirst()) it.getLong(0).takeIf { value -> value > 0 } else null
        }
    } catch (_: Exception) { null }

    private data class Row(val uri: Uri, val pending: Boolean, val size: Long, val mtime: Long, val taken: Long)

    private val Publication.album get() = if (video) VIDEO_ALBUM else IMAGE_ALBUM
    private val Publication.target get() = collection(video, MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private const val IDENTITY = "${Col.DISPLAY_NAME}=? AND ${Col.RELATIVE_PATH}=? AND ${Col.OWNER_PACKAGE_NAME}=?"
    private fun Publication.identity(context: Context) = arrayOf(name, album, context.packageName)

    /** Resolve even the crash window between insert() and bindDestination(). Never trust an ID alone. */
    @Suppress("DEPRECATION")
    private fun find(context: Context, p: Publication): Row? {
        val columns = arrayOf(Col._ID, Col.IS_PENDING, Col.SIZE, Col.DATE_MODIFIED, Col.DATE_TAKEN, Col.MIME_TYPE)
        val rows = checkNotNull(context.contentResolver.query(MediaStore.setIncludePending(p.target),
            columns, IDENTITY, p.identity(context), null)) { "MediaStore lookup failed" }
        return rows.use {
            if (!it.moveToFirst()) return@use null
            check(it.count == 1 && it.getString(5) == p.mime) { "Unexpected output identity" }
            val uri = ContentUris.withAppendedId(p.target, it.getLong(0))
            check(p.uri == null || p.uri == uri.toString()) { "Output identity changed" }
            Row(uri, it.getInt(1) == 1, it.getLong(2), it.getLong(3) * 1000L, it.getLong(4))
        }
    }

    /**
     * A new insert is allowed only on the original attempt, never after a receipt was recovered.
     * Recovered pending rows are promoted only when they already match the verified encoder bytes.
     * No source URI or previously public row is ever opened for writing.
     */
    internal fun publish(context: Context, db: ProDatabase, item: ProBatchItem, p: Publication,
                         output: File?, checkEnabled: () -> Unit): ProArtifact {
        val resolver = context.contentResolver
        fun matches(uri: Uri) = checkNotNull(resolver.openInputStream(uri)).use { p.matches(sha256Hex(it)) }
        val existing = find(context, p)
        val action = KeepPolicy.recovery(p.uri, existing?.uri?.toString(), existing != null,
            existing?.pending == true, existing != null && matches(existing.uri))
        checkEnabled()
        val uri = when (action) {
            KeepPolicy.Recovery.INSERT -> {
                val file = checkNotNull(output) { "Publication interrupted; output unavailable" }
                val values = ContentValues().apply {
                    put(Col.DISPLAY_NAME, p.name)
                    put(Col.MIME_TYPE, p.mime)
                    put(Col.RELATIVE_PATH, p.album)
                    put(Col.IS_PENDING, 1)
                    p.dateTaken?.let { put(Col.DATE_TAKEN, it) }
                }
                val inserted = checkNotNull(resolver.insert(p.target, values)) { "Cannot create pending copy" }
                db.bindDestination(item, inserted.toString())
                val pending = checkNotNull(find(context, p)) { "Cannot verify pending copy identity" }
                check(pending.pending && pending.uri == inserted && item.uri != inserted.toString())
                checkNotNull(resolver.openOutputStream(inserted, "w")).use { out ->
                    file.inputStream().use { input -> check(input.copyTo(out, 128 * 1024) == p.size) }
                }
                check(matches(inserted)) { "Pending copy verification failed" }
                inserted
            }
            KeepPolicy.Recovery.ABORT -> error("Output changed or incomplete; cannot adopt it")
            else -> checkNotNull(existing).uri.also {
                if (p.uri == null) db.bindDestination(item, it.toString())
            }
        }
        if (action != KeepPolicy.Recovery.ADOPT_VERIFIED) {
            checkEnabled()
            val publish = ContentValues().apply {
                put(Col.IS_PENDING, 0)
                p.dateTaken?.let { put(Col.DATE_TAKEN, it) }
            }
            check(resolver.update(uri, publish, "$IDENTITY AND ${Col.IS_PENDING}=1", p.identity(context)) == 1)
        }
        val row = checkNotNull(find(context, p)) { "Cannot read back published copy" }
        check(!row.pending && row.uri == uri && row.mtime > 0 && row.size == p.size && matches(uri)) {
            "Published copy verification failed"
        }
        check(p.dateTaken == null || row.taken == p.dateTaken) { "MediaStore changed the capture time" }
        return ProArtifact(ContentUris.parseId(uri), uri.toString(), p.hash, p.size, row.mtime,
            p.mime, p.name, System.currentTimeMillis())
    }

    /** Only remove an app-owned *pending* row with a persisted receipt; never remove visible copies. */
    internal fun discardPending(context: Context, p: Publication) {
        val row = find(context, p) ?: return
        if (row.pending && p.uri == row.uri.toString()) {
            context.contentResolver.delete(row.uri, "$IDENTITY AND ${Col.IS_PENDING}=1", p.identity(context))
        }
    }
}
