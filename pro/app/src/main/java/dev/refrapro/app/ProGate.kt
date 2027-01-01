/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import dev.refrapro.api.ProGateDecision
import dev.refrapro.api.ProUploadDenial
import dev.refrapro.api.ProUploadGate
import dev.refrapro.api.ProUploadRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

class ProGate(
    private val context: Context,
    private val settings: ProSettingsStore,
    private val db: ProDatabase,
) : ProUploadGate {
    private val reports = MutableStateFlow<List<ProUploadDenial>>(emptyList())
    override val denials: StateFlow<List<ProUploadDenial>> = reports
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val reportUpdates = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    init {
        scope.launch {
            for (update in reportUpdates) {
                kotlinx.coroutines.delay(250)
                reportUpdates.tryReceive()
                synchronized(reports) {
                    reports.value = try {
                        if (settings.load().gateActive) recent() else emptyList()
                    } catch (_: Exception) { reports.value }
                }
            }
        }
    }

    fun refreshDenials() {
        if (!settings.load().gateActive) reports.value = emptyList()
        reportUpdates.trySend(Unit)
    }

    private fun recent() = db.denials().map {
        ProUploadDenial(it.configId, it.mediaId, it.stage, it.reason, it.createdAt)
    }

    private fun deny(request: ProUploadRequest, stage: String, reason: UploadBlock): ProGateDecision.Deny {
        synchronized(reports) {
            try {
                db.recordDenial(request.configId, request.mediaId, stage, reason.text)
                reportUpdates.trySend(Unit)
            } catch (_: Exception) {
                // A failed settings/database read is not equivalent to an explicit opt-out.
                val entry = ProUploadDenial(request.configId, request.mediaId, stage, reason.text, System.currentTimeMillis())
                reports.value = listOf(entry) + reports.value.take(199)
            }
        }
        return ProGateDecision.Deny(reason.text)
    }

    override suspend fun inspect(
        request: ProUploadRequest, stage: String, destination: File?, snapshot: File?, expectedSha1: String?,
    ): ProGateDecision = withContext(Dispatchers.IO) {
        try {
            if (OverwriteEngine.isPending(context, request.uri)) {
                return@withContext deny(request, stage, UploadBlock.PUBLISHING)
            }
            val policy = settings.load()
            if (!policy.gateActive) return@withContext ProGateDecision.Disabled
            val row = readRow(request)
            val limit = policy.limit(row.mime)
            if (pending(row.uri)) return@withContext deny(request, stage, UploadBlock.PUBLISHING)
            if (row.size > limit && db.artifact(row.id) == null) {
                return@withContext deny(request, stage, UploadBlock.ORIGINAL)
            }
            val verified = verify(request, row, limit, destination, snapshot, expectedSha1)
            if (verified is ProGateDecision.Deny) {
                return@withContext deny(request, stage, UploadBlock.entries.first { it.text == verified.reason })
            }
            // A changed policy during a long hash requires a fresh attempt, never a stale permit.
            val now = settings.load()
            if (!now.gateActive || now.limit(row.mime) != limit) deny(request, stage, UploadBlock.UNSTABLE)
            else verified
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            deny(request, stage, UploadBlock.UNREADABLE)
        }
    }

    /** The grid supplies a fresh MediaStore projection. Never grant on cached size/mtime alone. */
    internal suspend fun isEligibleForBadge(media: LocalMediaRecord, current: ProSettings): Boolean {
        if (!current.badgeActive || media.size <= 0 || media.id <= 0) return false
        return withContext(Dispatchers.IO) {
            try {
                val limit = current.limit(media.mime)
                val uri = media.uri.toString()
                if (pending(uri)) return@withContext false
                if (media.size <= limit) return@withContext true
                if (db.artifact(media.id) == null) return@withContext false
                val request = ProUploadRequest(media.id, uri, 0)
                val row = readRow(request)
                row.size == media.size && row.mtime == media.dateModified &&
                    verify(request, row, limit, null, null, null) is ProGateDecision.Verified
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun pending(uri: String): Boolean = db.isPublishing(uri) || OverwriteEngine.isPending(context, uri)

    private fun ProSettings.limit(mime: String) = when {
        mime.startsWith("video/") -> videoThresholdBytes
        mime.startsWith("image/") -> imageThresholdBytes
        else -> error("Unknown media type")
    }

    /** Never substitute a record looked up by numeric id for the URI actually being uploaded. */
    private fun readRow(request: ProUploadRequest): UploadRow {
        val uri = Uri.parse(request.uri)
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY && uri.query == null && uri.fragment == null)
        require(request.mediaId > 0 && ContentUris.parseId(uri) == request.mediaId)
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING,
        )
        if (Build.VERSION.SDK_INT >= 30) projection += MediaStore.MediaColumns.IS_TRASHED
        return requireNotNull(context.contentResolver.query(uri, projection.toTypedArray(), null, null, null)).use { c ->
            require(c.count == 1 && c.moveToFirst() && projection.indices.none { c.isNull(it) })
            val id = c.getLong(0)
            val volume = c.getString(1)
            val mime = c.getString(2)
            require(id == request.mediaId && c.getLong(3) > 0 && c.getInt(5) == 0)
            require(Build.VERSION.SDK_INT < 30 || c.getInt(6) == 0)
            val path = uri.pathSegments
            require(path.first() == volume || path.first() == MediaStore.VOLUME_EXTERNAL && volume != MediaStore.VOLUME_INTERNAL)
            val kind = when {
                mime.startsWith("video/") -> "video"
                mime.startsWith("image/") -> "images"
                else -> error("Unknown media type")
            }
            require(path.drop(1) == listOf(kind, "media", "$id") || path.drop(1) == listOf("file", "$id"))
            UploadRow(id, "content://media/$volume/$kind/media/$id", mime, c.getLong(3), c.getLong(4) * 1000L)
        }
    }

    private suspend fun verify(
        request: ProUploadRequest, row: UploadRow, limit: Long, destination: File?, snapshot: File?, expectedSha1: String?,
    ): ProGateDecision {
        val bytes = requireNotNull(context.contentResolver.openInputStream(Uri.parse(request.uri))).use { source ->
            if (destination == null) digest(source, row.size, null)
            else destination.outputStream().use { target -> digest(source, row.size, target) }
        }
        if (snapshot != null && snapshot.inputStream().use { digest(it, row.size, null) } != bytes ||
            expectedSha1 != null && !bytes.sha1.equals(expectedSha1, ignoreCase = true)) {
            return ProGateDecision.Deny(UploadBlock.UNSTABLE.text)
        }
        val artifact = if (row.size <= limit) null else db.artifact(row.id)?.let {
            UploadFingerprint(UploadRow(it.mediaId, it.uri, it.mime, it.size, it.mtime), it.sha256)
        }
        val blocked = uploadBlock(row, readRow(request), limit, bytes.size, bytes.sha256, artifact, pending(row.uri))
        return if (blocked == null) ProGateDecision.Verified(bytes.sha1) else ProGateDecision.Deny(blocked.text)
    }

    private data class Digests(val size: Long, val sha256: String, val sha1: String)

    /** SHA-1 is only for the existing upstream backup revision, never the qualification decision. */
    private suspend fun digest(input: InputStream, expected: Long, output: OutputStream?): Digests {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val sha1 = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count == -1) break
            require(count > 0 && count <= expected - total)
            total += count
            sha256.update(buffer, 0, count)
            sha1.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return Digests(total, sha256.hex(), sha1.hex())
    }
}
