/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.photocompressor.engine.EngineResult
import app.photocompressor.engine.SourceImage
import app.photocompressor.engine.android.DefaultCompressionEngine
import app.photocompressor.engine.android.DeviceCodecCapabilities
import app.photocompressor.engine.video.TransformerVideoEngine
import app.photocompressor.model.CompressionMode
import app.photocompressor.model.CompressionSettings
import app.photocompressor.model.ItemReason
import app.photocompressor.model.MetadataPolicy
import app.photocompressor.model.OutputFormatChoice
import app.photocompressor.model.Preset
import app.photocompressor.model.VideoSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Compatibility entry point. The host owns WorkManager initialization and the foreground service. */
object CompressionService {
    internal const val BATCH = "batch_id"

    fun start(context: Context, batchId: String) {
        require(UUID.fromString(batchId).toString() == batchId)
        val work = OneTimeWorkRequestBuilder<KeepWorker>()
            .setInputData(workDataOf(BATCH to batchId)).build()
        WorkManager.getInstance(context).enqueueUniqueWork("refra-pro-keep-$batchId", ExistingWorkPolicy.KEEP, work)
    }

    /** Also repairs death between the durable SQLite transaction and WorkManager scheduling. */
    fun recover(context: Context) {
        if (!ProRuntime.settingsStore.load().anyCompressionEntry) return
        ProRuntime.db.unfinished().forEach { start(context, it) }
    }

    internal fun snapshot(s: ProSettings): String = JSONObject()
        .put("version", 1).put("imagePreset", s.imagePreset).put("imageFormat", s.imageFormat)
        .put("preserveMetadata", s.preserveMetadata).put("videoPreset", s.videoPreset)
        .put("imageThreshold", s.imageThresholdBytes).put("videoThreshold", s.videoThresholdBytes).toString()

    internal fun options(json: String): ProSettings {
        val p = JSONObject(json)
        require(p.getInt("version") == 1)
        return ProSettings(imagePreset = p.getString("imagePreset"), imageFormat = p.getString("imageFormat"),
            preserveMetadata = p.getBoolean("preserveMetadata"), videoPreset = p.getString("videoPreset"),
            imageThresholdBytes = p.getLong("imageThreshold"), videoThresholdBytes = p.getLong("videoThreshold"))
    }
}

/** One durable worker per explicitly requested batch. Never accepts an arbitrary URI from WorkData. */
class KeepWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val db get() = ProRuntime.db
    private val imageEngine by lazy { DefaultCompressionEngine(applicationContext, DeviceCodecCapabilities(applicationContext)) }
    private val videoEngine by lazy { TransformerVideoEngine(applicationContext) }
    private val shareRoot get() = File(applicationContext.noBackupFilesDir, "refrapro-share")

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(CompressionService.BATCH) ?: return@withContext Result.failure()
        if (!encoder.tryLock()) return@withContext Result.retry()
        try {
            val batch = db.batch(id) ?: return@withContext Result.failure()
            require(batch.mode in setOf("KEEP", "OVERWRITE") && UUID.fromString(id).toString() == id)
            if (batch.status in setOf("QUEUED", "RUNNING")) runBatch(batch)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // In particular a full DB must not convert a pending receipt into an unchecked success.
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally { encoder.unlock() }
    }

    private fun enabled(overwrite: Boolean = false) = ProRuntime.settingsStore.load().let {
        it.anyCompressionEntry && (!overwrite || it.overwriteEnabled)
    }

    private suspend fun runBatch(batch: ProBatch) {
        val items = db.batchItems(batch.id)
        val settings = db.batchOptions(batch.id)?.let(CompressionService::options)
        val overwrite = batch.mode == "OVERWRITE"
        val active = enabled(overwrite)
        if (active) setForeground(notification(0, items.size))
        db.updateBatchStatus(batch.id, "RUNNING")
        val work = File(applicationContext.cacheDir, "refrapro-work/${batch.id}")
        for ((index, item) in items.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (item.status !in KeepPolicy.terminal) {
                val receipt = if (overwrite) OverwriteEngine.committed(applicationContext, item) else null
                if (receipt != null) {
                    db.finish(item, "COMPRESSED", "Original replaced · 原件已覆盖", receipt)
                } else if (!active || !enabled(overwrite) || settings == null) {
                    db.receipt(item)?.let { runCatching { ProMediaStore.discardPending(applicationContext, it) } }
                    db.finish(item, "CANCELLED", "Compression disabled or settings unavailable")
                } else {
                    val outcome = try {
                        process(item, settings, work, overwrite)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val receipt = db.receipt(item)
                        if (receipt != null) runCatching { ProMediaStore.discardPending(applicationContext, receipt) }
                        Outcome(if (enabled(overwrite)) "FAILED" else "CANCELLED", e.message ?: "Compression failed")
                    }
                    db.finish(item, outcome.status, outcome.reason, outcome.artifact)
                }
            }
            // Cleanup follows terminal commit, including the crash window just after that commit.
            stagedFile(item)?.delete()
            if (active && enabled(overwrite)) setForeground(notification(index + 1, items.size))
        }
        val statuses = db.batchItems(batch.id).map { it.status }
        check(statuses.all { it in KeepPolicy.terminal })
        db.updateBatchStatus(batch.id, when {
            statuses.all { it == "CANCELLED" } -> "CANCELLED"
            statuses.all { it == "FAILED" } -> "FAILED"
            else -> "DONE"
        })
        ProRuntime.refreshNow()
    }

    private fun stagedFile(item: ProBatchItem): File? {
        if (item.mediaId != 0L) return null
        val uri = Uri.parse(item.uri)
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty()) return null
        return uri.path?.let { File(it) }?.takeIf { KeepPolicy.privateShare(shareRoot, it) }
    }

    private data class Outcome(val status: String, val reason: String?, val artifact: ProArtifact? = null)

    private suspend fun process(item: ProBatchItem, s: ProSettings, work: File, overwrite: Boolean): Outcome {
        val job = currentCoroutineContext()
        fun publish(receipt: Publication, file: File?, notes: String?): Outcome {
            val artifact = ProMediaStore.publish(applicationContext, db, item, receipt, file) {
                job.ensureActive()
                check(enabled()) { "Compression disabled" }
            }
            return Outcome("COMPRESSED", notes, artifact)
        }
        try {
            db.receipt(item)?.let { return publish(it, null, null) }
            check(item.status != "SAVING") { "Missing publication receipt" }
            val uri = Uri.parse(item.uri)
            require((item.mediaId > 0 && uri.scheme == "content" && uri.authority == "media") || stagedFile(item) != null)
            val video = item.mime.startsWith("video/")
            require(video || item.mime.startsWith("image/"))
            db.updateItem(item.batchId, item.uri, "PROCESSING")
            val readUri = if (overwrite) MediaStore.setRequireOriginal(uri) else uri
            fun fingerprint() = checkNotNull(applicationContext.contentResolver.openInputStream(readUri)).use {
                sha256Hex(it) { job.ensureActive() }
            }
            val original = fingerprint()
            check(original.second > 0 && (item.originalSize <= 0 || item.originalSize == original.second)) { "Input changed" }
            if (overwrite) check(item.expectedSha256 != null && original.first == item.expectedSha256) {
                "Media changed since confirmation · 文件在确认后已更改"
            }
            val source = SourceImage(readUri, item.displayName, original.second, item.mime)
            check(work.isDirectory || work.mkdirs()) { "Cannot create work directory" }
            val result = if (video) videoEngine.compress(source, VideoSettings(preset = preset(s.videoPreset)), work, replacing = overwrite)
                else imageEngine.compress(source, CompressionSettings(
                    mode = if (s.imagePreset == "SMART") CompressionMode.SmartAuto else CompressionMode.PresetMode(preset(s.imagePreset)),
                    outputFormat = OutputFormatChoice.valueOf(s.imageFormat), smartResize = false,
                    metadata = if (s.preserveMetadata) MetadataPolicy.PRESERVE else MetadataPolicy.REMOVE,
                ), work)
            val threshold = if (video) s.videoThresholdBytes else s.imageThresholdBytes
            return when (result) {
                is EngineResult.Compressed -> {
                    val out = result.output
                    if (out.sizeBytes >= original.second) return Outcome(KeepPolicy.skipped(original.second, threshold, true), "Not smaller")
                    val embedded = KeepVerifier.verify(applicationContext, readUri, result, s.preserveMetadata)
                    val taken = item.dateTaken ?: (if (item.mediaId > 0) ProMediaStore.dateTaken(applicationContext, uri) else null) ?: embedded
                    check(original == fingerprint()) { "Source changed during compression" }
                    if (overwrite) {
                        check(out.format.mimeType == item.mime && result.info.format == out.format && out.keepOriginalReason == null) {
                            out.keepOriginalReason ?: "Replacement requires the original format · 覆盖必须保持原格式"
                        }
                        val artifact = OverwriteEngine.replace(applicationContext, item, original.first,
                            out.file, sha256Hex(out.file)) {
                            job.ensureActive()
                            check(enabled(true) && db.batch(item.batchId)?.mode == "OVERWRITE")
                        }
                        return Outcome("COMPRESSED", "Original replaced · 原件已覆盖", artifact)
                    }
                    val receipt = Publication("RefraPro-${UUID.randomUUID()}.${out.format.extension}", out.format.mimeType,
                        out.sizeBytes, sha256Hex(out.file), taken, original.first)
                    db.prepare(item, receipt)
                    publish(receipt, out.file, out.notes.joinToString(" · ").ifEmpty { null })
                }
                is EngineResult.Skipped -> Outcome(KeepPolicy.skipped(original.second, threshold,
                    result.reason == ItemReason.ALREADY_OPTIMIZED || result.reason == ItemReason.NOT_SMALLER), result.message)
                is EngineResult.Failed -> Outcome("FAILED", result.message)
                is EngineResult.TargetNotMet -> Outcome("FAILED", result.message)
            }
        } finally {
            // The UUID has been checked against a persisted batch. The engine creates only flat files.
            work.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            work.delete()
        }
    }

    private fun preset(value: String) = when (value) {
        "HIGH" -> Preset.HIGH_QUALITY
        "MAX" -> Preset.MAXIMUM
        "BALANCED" -> Preset.BALANCED
        else -> error("Unknown compression preset")
    }

    private fun notification(done: Int, total: Int): ForegroundInfo {
        val context = applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.refra_pro_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.refra_pro_notification_title))
            .setContentText("$done / $total").setProgress(total, done, false)
            .setOngoing(true).setOnlyAlertOnce(true).build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        return ForegroundInfo(0x5250, notification, type)
    }

    private companion object {
        const val CHANNEL = "refra_pro_compression"
        val encoder = Mutex()
    }
}
