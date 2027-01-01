// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Independent of gallery deletion, cloud backup and FreeUpSpace. Only Pro-private data is pruned. */
class ProMaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!running.tryLock()) return@withContext Result.success()
        try {
            val context = applicationContext
            val db = ProRuntime.db
            if (OverwriteEngine.hasJournal(context)) {
                var cursor: OverwriteRecord? = null
                do {
                    currentCoroutineContext().ensureActive()
                    cursor = OverwriteEngine.maintain(context, 16, cursor)
                } while (cursor != null)
            }
            if (context.getDatabasePath("refra_pro.db").exists()) {
                db.prune()
                pruneOrphans(context, db)
                ProRuntime.gate.refreshDenials()
            }
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.w("RefraPro", "Maintenance deferred; retaining unverified records", e)
            Result.retry()
        } finally { running.unlock() }
    }

    /** Only a stable, fully visible collection can prove that a concrete volume row has gone.
     * A change of hash, mtime, permission, partial photo access or an offline volume is NOT deletion.
     * Android 10 cannot provide the same pending/trash/generation guarantees: keep the proof. */
    private suspend fun pruneOrphans(context: Context, db: ProDatabase) {
        if (Build.VERSION.SDK_INT < 30) return
        var after = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = db.artifactPage(after, 64)
            if (page.isEmpty()) return
            for (artifact in page) {
                currentCoroutineContext().ensureActive()
                after = artifact.mediaId
                if (artifact.createdAt > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)) continue
                if (db.isPublishing(artifact.uri) || OverwriteEngine.isPending(context, artifact.uri)) continue
                if (runCatching { absent(context, artifact) }.getOrDefault(false)) {
                    db.removeArtifactIfUnchanged(artifact)
                }
            }
        }
    }

    @androidx.annotation.RequiresApi(30)
    private fun absent(context: Context, item: ProArtifact): Boolean {
        val uri = Uri.parse(item.uri)
        if (uri.authority != MediaStore.AUTHORITY || ContentUris.parseId(uri) != item.mediaId) return false
        val volume = MediaStore.getVolumeName(uri)
        if (volume != MediaStore.VOLUME_EXTERNAL_PRIMARY) return false
        val storage = context.getSystemService(StorageManager::class.java) ?: return false
        fun visible(): Boolean {
            val permission = when {
                Build.VERSION.SDK_INT < 33 -> Manifest.permission.READ_EXTERNAL_STORAGE
                item.mime.startsWith("image/") -> Manifest.permission.READ_MEDIA_IMAGES
                item.mime.startsWith("video/") -> Manifest.permission.READ_MEDIA_VIDEO
                else -> return false
            }
            return storage.primaryStorageVolume.state == android.os.Environment.MEDIA_MOUNTED &&
                volume in MediaStore.getExternalVolumeNames(context) &&
                context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
                (Build.VERSION.SDK_INT < 34 || context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) != PackageManager.PERMISSION_GRANTED ||
                    (context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                     context.checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED))
        }
        if (!visible()) return false
        val version = MediaStore.getVersion(context, volume) ?: return false
        val generation = MediaStore.getGeneration(context, volume)
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "_id=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(item.mediaId.toString()))
        }
        val resolver = context.contentResolver
        val columns = arrayOf(MediaStore.MediaColumns._ID)
        val files = MediaStore.Files.getContentUri(volume)
        if (resolver.query(files, columns, args, null)?.use { it.count } != 0) return false
        if (resolver.query(uri, columns, args, null)?.use { it.count } != 0) return false
        return visible() && version == MediaStore.getVersion(context, volume) &&
            generation == MediaStore.getGeneration(context, volume)
    }

    companion object {
        private val running = Mutex()
        private val scheduled = AtomicBoolean()
        private const val NAME = "refra-pro-retention-v1"

        fun schedule(context: Context) {
            if (scheduled.get()) return
            val app = context.applicationContext
            if (!app.getDatabasePath("refra_pro.db").exists() && !OverwriteEngine.hasJournal(app)) return
            if (!scheduled.compareAndSet(false, true)) return
            try {
                val manager = WorkManager.getInstance(app)
                manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<ProMaintenanceWorker>(1, TimeUnit.DAYS)
                        .setInitialDelay(1, TimeUnit.DAYS).build())
                manager.enqueueUniqueWork("$NAME-startup", ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<ProMaintenanceWorker>().build())
            } catch (e: Exception) {
                scheduled.set(false)
                Log.w("RefraPro", "Maintenance scheduling deferred", e)
            }
        }
    }
}
