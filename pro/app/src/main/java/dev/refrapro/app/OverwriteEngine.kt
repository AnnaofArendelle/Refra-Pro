// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Col
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Blocking API. Run on IO, never in a view callback. The app's default process owns this store. */
internal object OverwriteEngine {
    private fun root(context: Context) = File(context.noBackupFilesDir, "refra-overwrite-v1")
    private fun syncDir(dir: File) {
        val descriptor = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode))
            Os.fsync(descriptor)
        } finally { Os.close(descriptor) }
    }

    private fun journal(context: Context, id: String): OverwriteJournal {
        require(UUID.fromString(id).toString() == id)
        val dir = File(root(context), id)
        require(dir.canonicalFile == File(root(context).canonicalFile, id))
        return OverwriteJournal(dir, ::syncDir)
    }

    private var store: OverwriteIndex? = null

    private fun index(context: Context): OverwriteIndex {
        val root = root(context)
        store?.let { if (it.root == root) return it else it.close() }
        val app = context.applicationContext
        return OverwriteIndex(app, root) { journal(app, it) }.also { store = it }
    }

    fun hasJournal(context: Context): Boolean = try {
        !java.nio.file.Files.notExists(root(context).toPath())
    } catch (_: Exception) { true }

    @Synchronized fun isPending(context: Context, uri: String): Boolean = try {
        uri.isBlank() || index(context).pending(uri)
    } catch (_: Exception) { true }

    @Synchronized fun hasPendingBatch(context: Context, batchId: String): Boolean = try {
        batchId.isBlank() || index(context).pendingBatch(batchId)
    } catch (_: Exception) { true }

    @Synchronized fun history(context: Context, limit: Int = 100, before: OverwriteRecord? = null) =
        index(context).page(limit, before)

    /** A newly unreadable journal must also poison cached negative lookups. */
    private fun load(context: Context, j: OverwriteJournal): OverwriteReceipt = try {
        j.load()
    } catch (error: Exception) {
        index(context).markUnknown(j.dir.name)
        ProRuntime.invalidateBadge(null)
        throw error
    }

    private fun <T> mutate(context: Context, r: OverwriteReceipt, action: () -> T): T {
        val id = r.uri.substringAfterLast('/').toLongOrNull()
        ProRuntime.invalidateBadge(id)
        return try { index(context).mutate(r.id, action) }
        finally { ProRuntime.invalidateBadge(id) }
    }

    @Synchronized fun recover(context: Context) {
        if (!hasJournal(context)) return
        val index = index(context)
        var after = ""
        while (true) {
            val id = index.nextPending(after) ?: return
            after = id
            try {
                val j = journal(context, id)
                val r = load(context, j)
                if (r.state.pending && !index.pending(r.uri, id)) {
                    mutate(context, r) { OverwriteTransaction(j, MediaTarget(context, r.uri)).recover() }
                }
            } catch (_: Exception) {
                // Missing grants and corrupt receipts retain the backup and continue blocking use.
            }
        }
    }

    /** Never hold the engine lock across the whole maintenance page. Continue with the last
     * key even when a target is unavailable; the next periodic pass retries retained copies. */
    fun maintain(context: Context, limit: Int = 50, before: OverwriteRecord? = null): OverwriteRecord? {
        val page = synchronized(this) {
            index(context).page(limit, before, System.currentTimeMillis() - OverwriteTransaction.RETENTION)
        }
        for (entry in page) synchronized(this) {
            try {
                val j = journal(context, entry.id)
                val r = load(context, j)
                val index = index(context)
                OverwriteTransaction(j, MediaTarget(context, r.uri)).maintain({ index.pending(it) }) { discard ->
                    index.mutate(r.id, discard)
                }
            } catch (_: Exception) {
                // A changed identity, unavailable provider or failed unlink is not proof of expiry.
            }
        }
        return page.lastOrNull()?.takeIf { page.size == limit }
    }

    @Synchronized fun restore(context: Context, id: String) {
        val j = journal(context, id)
        val r = load(context, j)
        check(!index(context).pending(r.uri, id)) { "Unfinished replacement for this item" }
        mutate(context, r) { OverwriteTransaction(j, MediaTarget(context, r.uri)).restore() }
    }

    /** The UI owns the user-selected destination and closes its stream. Never delete the backup here. */
    @Synchronized fun exportOriginal(context: Context, id: String, output: OutputStream) {
        val j = journal(context, id)
        val r = load(context, j)
        check(r.state != OverwriteState.EXPIRED)
        j.export(r, output)
    }

    @Synchronized fun committed(context: Context, item: ProBatchItem): ProArtifact? {
        val id = index(context).existing(item.uri, item.batchId) ?: return null
        val r = load(context, journal(context, id))
        check(r.uri == item.uri && r.batchId == item.batchId)
        if (r.state != OverwriteState.COMMITTED) return null
        return MediaTarget(context, item.uri).artifact(r)
    }

    /** Caller has just run KeepVerifier, compared real containers and rejected keepOriginalReason.
     * Do not accept shared URIs, redacted source bytes, missing consent or a reused item receipt. */
    @Synchronized fun replace(context: Context, item: ProBatchItem, originalSha256: String,
                              output: File, expectedOutputSha256: String, checkConfirmed: () -> Unit): ProArtifact {
        require(item.mediaId > 0 && item.expectedSha256 == originalSha256 && item.originalSize > 0)
        require(output.isFile && output.canonicalFile.toPath().startsWith(context.cacheDir.canonicalFile.toPath()))
        val target = MediaTarget(context, item.uri)
        val row = target.row()
        check(row.id == item.mediaId && row.name == item.displayName && item.mime == row.mime &&
            item.expectedMtime == row.mtime && row.size == item.originalSize && item.dateTaken == row.taken) {
            "Confirmed source changed"
        }
        check(index(context).existing(item.uri, item.batchId) == null) { "Existing transaction; check recovery history" }
        checkConfirmed()
        val j = journal(context, UUID.randomUUID().toString())
        val receipt = OverwriteReceipt(j.dir.name, item.batchId, item.uri, item.displayName, item.mime,
            OverwriteDigest(item.originalSize, originalSha256), OverwriteDigest(output.length(), expectedOutputSha256),
            row.mtime, row.taken, row.added, row.relativePath, System.currentTimeMillis())
        check(root(context).isDirectory || root(context).mkdir())
        syncDir(context.noBackupFilesDir)
        check(root(context).usableSpace - (32L shl 20) - receipt.result.size >= item.originalSize) {
            "Not enough space to quarantine the original"
        }
        val result = mutate(context, receipt) {
            check(j.dir.mkdir())
            syncDir(root(context))
            OverwriteTransaction(j, target).replace(receipt, output, checkConfirmed)
        }
        return target.artifact(result)
    }
}

private data class OverwriteRow(val id: Long, val mime: String, val name: String, val relativePath: String,
                                val added: Long, val taken: Long?, val size: Long, val mtime: Long)

private class MediaTarget(context: Context, raw: String) : OverwriteTarget {
    private val resolver = context.contentResolver
    private val uri = Uri.parse(raw)
    private val original = MediaStore.setRequireOriginal(uri)

    init {
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY &&
            uri.query == null && uri.fragment == null && ContentUris.parseId(uri) > 0)
    }

    fun row(): OverwriteRow {
        val columns = mutableListOf(Col._ID, Col.MIME_TYPE, Col.DISPLAY_NAME, Col.RELATIVE_PATH, Col.DATE_ADDED,
            Col.DATE_TAKEN, Col.SIZE, Col.DATE_MODIFIED, Col.VOLUME_NAME, Col.IS_PENDING)
        if (Build.VERSION.SDK_INT >= 30) columns.add(Col.IS_TRASHED)
        return checkNotNull(resolver.query(uri, columns.toTypedArray(), null, null, null)).use { c ->
            check(c.count == 1 && c.moveToFirst() && c.getInt(9) == 0 && (Build.VERSION.SDK_INT < 30 || c.getInt(10) == 0))
            val volume = checkNotNull(c.getString(8))
            require(volume != MediaStore.VOLUME_INTERNAL && volume != MediaStore.VOLUME_EXTERNAL)
            val id = c.getLong(0)
            require(uri == ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), id) ||
                uri == ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(volume), id))
            OverwriteRow(id, c.getString(1), c.getString(2), c.getString(3).orEmpty(), c.getLong(4),
                c.getLong(5).takeIf { it > 0 }, c.getLong(6), c.getLong(7) * 1000L)
        }
    }

    private fun sameItem(r: OverwriteReceipt): OverwriteRow = row().also { actual ->
        check(r.uri == uri.toString() && r.added == actual.added && r.name == actual.name &&
            r.relativePath == actual.relativePath && actual.mime == r.mime) { "MediaStore item changed" }
    }

    override fun checkInitial(r: OverwriteReceipt) {
        val source = sameItem(r)
        check(source.size == r.original.size && source.mtime == r.mtime && source.taken == r.taken) { "Source changed" }
    }

    override fun checkResult(r: OverwriteReceipt) {
        val indexed = sameItem(r)
        check(indexed.size == r.result.size && indexed.mtime > 0 && (r.taken == null || indexed.taken == r.taken))
    }

    override fun open(): InputStream = checkNotNull(resolver.openInputStream(original))

    /** Do not use 'w', 'wt' or 'rwt': they may truncate before we can check the actual descriptor.
     * Reject providers which cannot supply a readable, lockable, seekable, non-redacted regular file. */
    override fun write(r: OverwriteReceipt, expected: OverwriteDigest, file: File, beforeWrite: () -> Unit) {
        sameItem(r)
        val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "rw"))
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            val fd = descriptor.fileDescriptor
            val first = Os.fstat(fd)
            check(OsConstants.S_ISREG(first.st_mode) && first.st_size == expected.size)
            checkNotNull(output.channel.tryLock()) { "File is busy" }.use {
                val source = object : InputStream() {
                    var position = 0L
                    override fun read(): Int = error("Buffered read required")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = Os.pread(fd, b, off, len, position)
                        if (n <= 0) return -1
                        position += n
                        return n
                    }
                }
                check(OverwriteDigest.read(source) == expected) { "File changed before writing" }
                if (expected == r.original) checkInitial(r) else sameItem(r)
                beforeWrite()
                val last = Os.fstat(fd)
                check(first.st_size == last.st_size && first.st_mtim == last.st_mtim && first.st_ctim == last.st_ctim)
                Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                Os.ftruncate(fd, 0L)
                file.inputStream().use { input -> check(input.copyTo(output, 128 * 1024) == file.length()) }
                output.flush()
                Os.fsync(fd)
            }
        }
    }

    override fun verify(r: OverwriteReceipt, original: Boolean) {
        val expected = if (original) r.original else r.result
        val actual = sameItem(r)
        if (r.taken != null && actual.taken != r.taken) {
            // Some OEMs derive DATE_TAKEN from the rescan. Never silently accept a lost capture time.
            val values = ContentValues().apply { put(Col.DATE_TAKEN, r.taken) }
            check(resolver.update(uri, values, null, null) == 1) { "Could not preserve capture time" }
        }
        val indexed = sameItem(r)
        check(indexed.size == expected.size && indexed.mtime > 0 && (r.taken == null || indexed.taken == r.taken)) {
            "MediaStore metadata verification failed"
        }
        // Read-back SHA binds these bytes to the pre-verified direction/EXIF, duration and audio.
        if (r.mime.startsWith("image/")) {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            checkNotNull(open().use { BitmapFactory.decodeStream(it, null, opts) }) { "Image unreadable" }.recycle()
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                checkNotNull(resolver.openFileDescriptor(this.original, "r")).use {
                    retriever.setDataSource(it.fileDescriptor)
                    checkNotNull(retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        96, 96)) { "Video unreadable" }.recycle()
                }
            } finally { retriever.release() }
        }
    }

    fun artifact(r: OverwriteReceipt): ProArtifact {
        val indexed = sameItem(r)
        check(indexed.size == r.result.size && OverwriteDigest.read(open()) == r.result)
        return ProArtifact(indexed.id, uri.toString(), r.result.sha, r.result.size, indexed.mtime,
            r.mime, indexed.name, r.committed)
    }
}
