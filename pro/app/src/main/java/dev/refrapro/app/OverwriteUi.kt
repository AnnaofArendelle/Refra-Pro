// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Grants are never persisted as authority. Losing this composition cancels the request. */
@Composable
private fun WriteAccess(uris: List<Uri>, t: Translate, done: (Boolean) -> Unit) {
    val context = LocalContext.current
    var index by remember { mutableIntStateOf(0) }
    var waiting by remember { mutableStateOf(false) }
    var count by remember { mutableIntStateOf(0) }
    var permissionChecked by remember { mutableStateOf(false) }
    val read = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        waiting = false
        if (result.values.all { it } && result.isNotEmpty()) permissionChecked = true else done(false)
    }
    val write = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        waiting = false
        if (it.resultCode == Activity.RESULT_OK) index += count else done(false)
    }
    LaunchedEffect(index, permissionChecked) {
        if (waiting) return@LaunchedEffect
        try {
            val missing = buildList {
                add(Manifest.permission.ACCESS_MEDIA_LOCATION)
                if (Build.VERSION.SDK_INT == 29) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) {
                if (permissionChecked) done(false) else {
                    waiting = true
                    read.launch(missing.toTypedArray())
                }
                return@LaunchedEffect
            }
            if (index == uris.size) {
                done(true)
                return@LaunchedEffect
            }
            val resolver = context.contentResolver
            count = minOf(uris.size - index, if (Build.VERSION.SDK_INT >= 30) 200 else 1)
            val chunk = uris.subList(index, index + count)
            val sender = withContext(Dispatchers.IO) {
                if (Build.VERSION.SDK_INT >= 30) MediaStore.createWriteRequest(resolver, chunk).intentSender
                else try {
                    // rw is deliberately non-truncating; no media data is written during consent.
                    checkNotNull(resolver.openFileDescriptor(chunk.single(), "rw")).close()
                    null
                } catch (e: RecoverableSecurityException) { e.userAction.actionIntent.intentSender }
            }
            if (sender == null) index += count else {
                waiting = true
                write.launch(IntentSenderRequest.Builder(sender).build())
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { done(false) }
    }
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Text(t("Waiting for media access: $index / ${uris.size}", "正在申请媒体授权：$index / ${uris.size}"))
}

private suspend fun prepareOverwrite(context: Context, media: List<LocalMediaRecord>): List<ProBatchItem> {
    val job = currentCoroutineContext()
    require(media.isNotEmpty() && media.distinctBy { it.uri }.size == media.size)
    OverwriteEngine.recover(context)
    return media.map { entry ->
        job.ensureActive()
        require(entry.id > 0 && entry.uri.authority == MediaStore.AUTHORITY && entry.size > 0)
        check(!OverwriteEngine.isPending(context, entry.uri.toString()))
        val original = MediaStore.setRequireOriginal(entry.uri)
        val (sha, size) = checkNotNull(context.contentResolver.openInputStream(original)).use {
            sha256Hex(it) { job.ensureActive() }
        }
        check(entry.size == size)
        ProBatchItem("", entry.uri.toString(), entry.displayName, entry.mime, entry.id, size,
            "QUEUED", null, null, entry.dateTaken, entry.dateModified, sha)
    }
}

/** The final confirmation follows fingerprinting; the default preference is not consent. */
@Composable
internal fun OverwriteReview(media: List<LocalMediaRecord>, settings: ProSettings, t: Translate, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var requesting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var accepted by remember { mutableStateOf(false) }
    var queued by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf<List<ProBatchItem>?>(null) }
    val videos = remember(media) { media.count { it.isVideo } }
    BackHandler { if (!busy) close() }
    Column(Modifier.fillMaxSize()) {
        ProBar(t("Replace originals", "覆盖原件"), t, close, !busy)
        if (requesting) WriteAccess(remember(media) { media.map { it.uri } }, t) { granted ->
            requesting = false
            if (!granted) error = true else {
                busy = true
                scope.launch {
                    try { verified = withContext(Dispatchers.IO) { prepareOverwrite(context, media) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = true }
                    finally { busy = false }
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (queued) {
                item { Text(t("Batch saved. Follow progress in notifications and check recovery history.", "批次已保存。请查看通知及恢复记录。")) }
                item { Button(onClick = close) { Text(t("Done", "完成")) } }
                return@LazyColumn
            }
            item {
                ProPanel {
                    Text(t("${media.size} originals · $videos videos", "${media.size} 个原件 · $videos 个视频"), style = MaterialTheme.typography.titleLarge)
                    Text(t("This replaces the selected files in place. No format changes. Unsafe results will be skipped. Videos lose location. Raw media location access is needed to protect the exact original bytes.", "原位改写所选文件，不改变格式，无法安全替换的项目将跳过。视频位置会被移除。需授予媒体位置信息权限才能备份完整原件。"))
                    Text(if (settings.preserveMetadata) t("Preserve supported photo EXIF.", "保留支持的图片 EXIF。") else t("Remove optional photo metadata, including GPS.", "移除可选照片元数据（含 GPS）。"))
                    Text(t("Originals are isolated for 30 days. Uninstalling or clearing app data removes these backups. Keep an independent backup.", "原件将在应用私有区隔离 30 天。卸载或清除数据会丢失备份，请另行备份。"), color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error) Text(t("Authorization or verification failed. Check media permissions and recovery records. No new replacement was started.", "授权或校验失败，请检查媒体权限与恢复记录。未启动新的覆盖。"), color = MaterialTheme.colorScheme.error)
                    val confirmed = verified
                    if (confirmed == null) {
                        Button(enabled = !busy && !requesting, onClick = { error = false; requesting = true }) {
                            Text(t("Authorize and check originals", "申请授权并核验原件"))
                        }
                    } else {
                        SettingSwitch(t("I confirm replacement of this batch", "我确认覆盖本批原件"), accepted, !busy) { accepted = it }
                        Button(enabled = accepted && !busy, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), onClick = {
                            if (busy || queued || !accepted || verified !== confirmed) return@Button
                            busy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        check(settings == ProRuntime.settingsStore.load())
                                        val id = ProRuntime.db.createBatch(confirmed, "OVERWRITE")
                                        CompressionService.start(context, id)
                                    }
                                    queued = true
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { error = true; verified = null; accepted = false }
                                finally { busy = false }
                            }
                        }) { Text(t("Replace ${confirmed.size} originals", "覆盖 ${confirmed.size} 个原件")) }
                    }
                    TextButton(enabled = !busy, onClick = close) { Text(t("Cancel", "取消")) }
                }
            }
            items(media) { Text(it.displayName, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
internal fun OverwritePreferences(settings: ProSettings, t: Translate, update: ((ProSettings) -> ProSettings) -> Unit) {
    if (settings.anyCompressionEntry) ProGroup(t("Output", "输出方式")) {
        SettingSwitch(t("Allow in-place replacement", "允许原位覆盖"), settings.overwriteEnabled, true) {
            update { s -> s.copy(overwriteEnabled = it, defaultOverwrite = it && s.defaultOverwrite) }
        }
        if (settings.overwriteEnabled) SettingSwitch(t("Preselect replacement · confirm every batch", "默认选中覆盖 · 每批仍需确认"), settings.defaultOverwrite, true) {
            update { s -> s.copy(defaultOverwrite = it) }
        }
    }
}

@Composable
internal fun RecoveryHistory(t: Translate, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var restore by remember { mutableStateOf<OverwriteRecord?>(null) }
    var export by remember { mutableStateOf<OverwriteRecord?>(null) }
    var authorized by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun perform(action: () -> Unit) {
        working = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                message = t("Operation verified.", "操作已校验。")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = t("Operation failed. Keep the backup and retry or export it.", "操作失败，请保留备份后重试或导出。") }
            finally { working = false; revision++; ProRuntime.refreshNow() }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { result ->
        val entry = export
        export = null
        if (result != null && entry != null) perform {
            check(result.authority != MediaStore.AUTHORITY && result.toString() != entry.uri)
            checkNotNull(context.contentResolver.openOutputStream(result, "w")).use { OverwriteEngine.exportOriginal(context, entry.id, it) }
        }
    }
    val selected = restore
    if (selected != null && !authorized) AlertDialog(onDismissRequest = { restore = null },
        title = { Text(t("Restore original?", "恢复原件？")) },
        text = { Text(selected.displayName + "\n" + t("This writes the verified original back in place. Conflicting edits will not be overwritten.", "将已校验的原件写回原位置，不覆盖有冲突的新编辑。")) },
        confirmButton = { TextButton(onClick = { authorized = true }) { Text(t("Restore", "恢复")) } },
        dismissButton = { TextButton(onClick = { restore = null }) { Text(t("Cancel", "取消")) } })
    val blocked = working || selected != null || export != null
    Column(Modifier.fillMaxSize()) {
        if (selected != null && authorized) WriteAccess(listOf(Uri.parse(selected.uri)), t) { permitted ->
            authorized = false; restore = null
            if (permitted) perform {
                OverwriteEngine.restore(context, selected.id)
                ProRuntime.db.removeArtifact(android.content.ContentUris.parseId(Uri.parse(selected.uri)))
            } else message = t("Write permission denied. Backup retained.", "写入授权被拒绝，备份已保留。")
        }
        if (message.isNotEmpty()) Text(message, Modifier.padding(horizontal = 16.dp))
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        HistoryScreen<OverwriteRecord>(
            title = t("Recovery · 30 days", "原件恢复 · 30 天"), t = t, close = close,
            revision = revision, blocked = blocked, rowKey = { it.id },
            query = { limit, before -> OverwriteEngine.history(context, limit, before) },
        ) { entry ->
            ProPanel {
                Text(entry.displayName)
                Text(when (entry.state) {
                    OverwriteState.COMMITTED -> t("Replaced", "已覆盖")
                    OverwriteState.RESTORED -> t("Restored", "已恢复")
                    OverwriteState.ROLLED_BACK -> t("Rolled back", "已回退")
                    OverwriteState.EXPIRED -> t("Expired", "已到期")
                    else -> t("Recovery pending · do not uninstall", "待恢复 · 请勿卸载")
                } + " · " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.createdAt)))
                Row {
                    if (entry.canRestore) TextButton(enabled = !blocked, onClick = { if (!working && restore == null && export == null) restore = entry }) { Text(t("Restore", "恢复原件")) }
                    if (entry.canExport) TextButton(enabled = !blocked, onClick = {
                        if (!working && restore == null && export == null) {
                            export = entry
                            try { save.launch("Original-${entry.displayName}") }
                            catch (_: Exception) {
                                export = null
                                message = t("Cannot open the document picker.", "无法打开文件选择器。")
                            }
                        }
                    }) { Text(t("Export backup", "导出备份")) }
                }
            }
        }
    }
}
