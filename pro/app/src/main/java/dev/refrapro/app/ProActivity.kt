/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

internal typealias Translate = (String, String) -> String

/** The exported share alias is only a route to a confirmation screen, never an auto-start. */
class ProActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initial = runCatching {
            ProRuntime.init(applicationContext)
            ProRuntime.settingsStore.load()
        }.getOrNull()
        val sharing = intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE
        val incoming = if (sharing) runCatching { sharedUris(intent) }.getOrDefault(emptyList()) else null
        setContent {
            ProTheme(this@ProActivity) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().imePadding()) {
                        if (initial == null) {
                            Text("Cannot read Refra Pro settings. / 无法读取 Refra Pro 设置。", Modifier.padding(24.dp))
                        } else {
                            ProScreen(this@ProActivity, initial, incoming)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProScreen(activity: ProActivity, initial: ProSettings, incoming: List<Uri>?) {
    var settings by remember { mutableStateOf(initial) }
    val chinese = if (settings.enabled) settings.languageTag == "zh-CN"
        else LocalConfiguration.current.locales[0].language == "zh"
    val t: Translate = { en, zh -> if (chinese) zh else en }
    val scope = rememberCoroutineScope()
    val context = activity.applicationContext
    var busy by remember { mutableStateOf(false) }
    var languagePrompt by rememberSaveable { mutableStateOf(false) }
    var picker by rememberSaveable { mutableStateOf(false) }
    var pendingOverwrite by remember { mutableStateOf(emptyList<LocalMediaRecord>()) }
    var albumsOnly by rememberSaveable { mutableStateOf(false) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf(emptyList<ProHistoryEntry>()) }
    var refresh by remember { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        snack.showSnackbar(text)
        message = null
    }
    LaunchedEffect(refresh, settings.enabled, picker, incoming) {
        if (settings.enabled && !picker && incoming == null) {
            try {
                history = withContext(Dispatchers.IO) { ProRuntime.db.history(100) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = t("Cannot load history.", "无法读取历史。")
            }
        }
    }

    fun update(transform: (ProSettings) -> ProSettings) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                settings = withContext(Dispatchers.IO) {
                    ProRuntime.settingsStore.update(transform).also { ProRuntime.onSettingsChanged() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = t("Could not apply settings. Check storage and retry.", "设置未生效，请检查存储空间后重试。")
            } finally {
                busy = false
            }
        }
    }

    fun queue(selection: List<LocalMediaRecord>) {
        if (busy || submitted || !settings.anyCompressionEntry) return
        busy = true
        scope.launch {
            try {
                val scheduled = withContext(Dispatchers.IO) {
                    check(ProRuntime.settingsStore.load().anyCompressionEntry)
                    val batchId = if (incoming != null) {
                        enqueueShared(context, incoming)
                    } else {
                        require(selection.isNotEmpty())
                        val items = selection.map { media ->
                            ProBatchItem(
                                batchId = "", uri = media.uri.toString(), displayName = media.displayName,
                                mime = media.mime, mediaId = media.id, originalSize = media.size,
                                status = "QUEUED", outputUri = null, reason = null, dateTaken = media.dateTaken,
                            )
                        }
                        ProRuntime.db.createBatch(items, "KEEP")
                    }
                    // Do not submit a duplicate if starting the scheduler fails after the DB commit.
                    runCatching { CompressionService.start(context, batchId) }.isSuccess
                }
                submitted = incoming != null
                picker = false
                refresh++
                message = if (scheduled) t("Queued. Originals will be kept.", "已加入队列，将保留原件。")
                else t("Batch saved but could not start. Reopen the app and check history.", "批次已保存但未能启动。请重新打开应用，查看历史。")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = t("Could not queue media. Check read access and free space.", "无法加入队列，请检查读取权限和存储空间。")
            } finally {
                busy = false
            }
        }
    }

    if (languagePrompt) {
        AlertDialog(
            onDismissRequest = { languagePrompt = false },
            title = { Text("Display language · 显示语言") },
            text = { Text("Choose a language to enable Refra Pro.\n选择语言后启用 Refra Pro。") },
            confirmButton = {
                TextButton(onClick = {
                    languagePrompt = false
                    update { it.copy(enabled = true, languageTag = "zh-CN") }
                }) { Text("简体中文") }
            },
            dismissButton = {
                TextButton(onClick = {
                    languagePrompt = false
                    update { it.copy(enabled = true, languageTag = "en") }
                }) { Text("English") }
            },
        )
    }
    if (incoming == null && pendingOverwrite.isNotEmpty()) {
        OverwriteReview(pendingOverwrite, settings, t) {
            pendingOverwrite = emptyList()
            picker = false
            refresh++
        }
        return
    }
    BackHandler(enabled = picker) { if (!busy) picker = false }
    Box(Modifier.fillMaxSize()) {
        when {
            incoming != null -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                ProBar("Refra Pro", t, onBack = { activity.finish() })
                Column(Modifier.widthIn(max = 632.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    ProGroup(t("Shared media", "分享的媒体")) {
                        ProPanel {
                            when {
                                submitted -> Text(t("Batch saved. Check optimization history for results.", "已保存批次，请在优化历史中查看结果。"))
                                !settings.anyCompressionEntry -> Text(t("Enable Refra Pro and compression in Settings, then share again.", "请先在设置中启用 Refra Pro 和压缩，再重新分享。"))
                                incoming.isEmpty() -> Text(t("No supported media URI was shared.", "未收到支持的媒体链接。"))
                                else -> {
                                    Text(t("Compress ${incoming.size} shared item(s)?", "压缩分享的 ${incoming.size} 项媒体？"), style = MaterialTheme.typography.titleLarge)
                                    CopyNotice(settings, t)
                                    Text(t("A private input copy is needed during processing. Only continue if you trust the sender.", "处理时需在应用私有空间暂存输入副本。请确认分享来源可信。"))
                                    Button(enabled = !busy, onClick = { queue(emptyList()) }) {
                                        Text(if (busy) t("Preparing…", "准备中…") else t("Compress copies", "压缩并保留原件"))
                                    }
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = { activity.finish() }) { Text(t("Close", "关闭")) }
            }
            picker -> MediaPicker(
                settings, albumsOnly, busy, t,
                onBack = { picker = false },
                onSaveAlbums = { paths ->
                    update { it.copy(enabledAlbums = paths) }
                    picker = false
                },
                onQueue = ::queue,
                onOverwrite = { pendingOverwrite = it },
            )
            else -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                ProBar("Refra Pro", t, onBack = { activity.finish() })
                Column(
                    Modifier.widthIn(max = 632.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    ProGroup(t("General", "常规")) {
                        SettingSwitch(t("Enable Refra Pro", "启用 Refra Pro"), settings.enabled, !busy) { value ->
                            if (value && settings.languageTag.isEmpty()) languagePrompt = true
                            else update { it.copy(enabled = value) }
                        }
                        if (settings.enabled) {
                            ChoiceRow(t("Display language", "显示语言"), listOf("en" to "English", "zh-CN" to "简体中文"), settings.languageTag) { tag ->
                                update { it.copy(languageTag = tag) }
                            }
                            SettingSwitch(t("Manual compression", "手动压缩"), settings.compressionEnabled, !busy) { value -> update { it.copy(compressionEnabled = value) } }
                        }
                    }
                    OverwritePreferences(settings, t, ::update)
                    if (settings.enabled) {
                        ProGroup(t("Backup & eligibility", "备份与上传资格")) {
                            SettingSwitch(t("Block unoptimized WebDAV uploads", "阻止未优化的 WebDAV 上传"), settings.gateEnabled, !busy) { value -> update { it.copy(gateEnabled = value) } }
                            ProPanel { ProHint(t("Applies to all albums on WebDAV, ownCloud and Nextcloud. Small files are exempt.", "门禁适用于 WebDAV、ownCloud 和 Nextcloud 的所有相册，小文件除外。")) }
                            SettingSwitch(t("Show upload eligibility", "显示可上传徽标"), settings.badgeEnabled, !busy) { value -> update { it.copy(badgeEnabled = value) } }
                            FilledTonalButton(onClick = { albumsOnly = true; picker = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                val count = settings.enabledAlbums.size
                                Text(if (count == 0) t("Album scope: all", "相册范围：全部") else t("Album scope: $count", "相册范围：$count 个"))
                            }
                            ProPanel { ThresholdEditor(settings, t, ::update) }
                            if (settings.gateActive) {
                                val denials by ProRuntime.gate.denials.collectAsState()
                                if (denials.isNotEmpty()) ProPanel {
                                    Text(t("Recent WebDAV skips", "最近的 WebDAV 跳过记录"), style = MaterialTheme.typography.titleMedium)
                                    denials.take(8).forEach { item ->
                                        Text(t("Account ${item.configId}", "账户 ${item.configId}") + " · " + item.label(chinese), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        if (settings.compressionEnabled) {
                            ProGroup(t("Compression settings", "压缩设置")) {
                                val presets = listOf("HIGH" to t("High quality", "高画质"), "BALANCED" to t("Balanced", "均衡"), "MAX" to t("Maximum savings", "最小体积"))
                                ChoiceRow(t("Photo quality", "图片质量"), listOf("SMART" to t("Smart", "智能")) + presets, settings.imagePreset) { value -> update { it.copy(imagePreset = value) } }
                                ChoiceRow(t("Photo format", "图片格式"), listOf("ORIGINAL" to t("Original", "原格式"), "JPEG" to "JPEG", "PNG" to "PNG", "WEBP" to "WebP", "HEIC" to "HEIC"), settings.imageFormat) { value -> update { it.copy(imageFormat = value) } }
                                SettingSwitch(t("Keep supported EXIF, including location", "保留支持的 EXIF（包括位置）"), settings.preserveMetadata, !busy) { value -> update { it.copy(preserveMetadata = value) } }
                                ChoiceRow(t("Video quality", "视频质量"), presets, settings.videoPreset) { value -> update { it.copy(videoPreset = value) } }
                                ProPanel {
                                    if (settings.overwriteEnabled) {
                                        ProHint(t("Choose the output mode when reviewing a batch. Sharing always keeps originals.", "核对批次时可选择输出方式。系统分享始终保留原件。"))
                                    } else CopyNotice(settings, t)
                                }
                                Button(onClick = { albumsOnly = false; picker = true }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                                    Text(t("Select albums or media", "选择相册或媒体"))
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(t("Optimization history", "优化历史"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = { refresh++ }) { Text(t("Refresh", "刷新")) }
                        }
                        if (history.isEmpty()) Text(t("No results yet.", "暂无结果。"))
                        history.forEach { entry ->
                            val state = when (entry.status) {
                                "COMPRESSED" -> t("Compressed", "已压缩")
                                "NO_GAIN" -> t("No savings", "无收益")
                                "ALREADY_SMALL" -> t("Already small", "本来就小")
                                "CANCELLED" -> t("Cancelled", "已取消")
                                "FAILED" -> t("Failed", "失败")
                                else -> entry.status
                            }
                            ProPanel {
                                Text(entry.displayName, style = MaterialTheme.typography.bodyMedium)
                                Text("$state · ${entry.originalSize} → ${entry.outputSize ?: "—"} B", style = MaterialTheme.typography.bodySmall)
                                entry.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                    ProGroup(t("About", "关于")) {
                        ProPanel {
                            Text(t("Independent fork · Not an official release", "独立分支 · 非官方版本"), style = MaterialTheme.typography.titleSmall)
                            ProHint(t("Based on ReFra by IacobIonut01 (Apache-2.0)", "基于 IacobIonut01 的 ReFra（Apache-2.0）"))
                            ProHint(t("Based on Photo Compressor by Abhinav Singh (Apache-2.0)", "基于 Abhinav Singh 的 Photo Compressor（Apache-2.0）"))
                        }
                    }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun CopyNotice(settings: ProSettings, t: Translate) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(t("Save new files in Pictures/Refra Pro or Movies/Refra Pro. Originals stay unchanged. Videos are converted to MP4 without location data.", "新文件将保存到 Pictures/Refra Pro 或 Movies/Refra Pro，原件不变。视频转为 MP4，不保留位置数据。"))
        Text(if (settings.preserveMetadata) t("Photo copies may contain EXIF location data.", "图片副本可能含 EXIF 位置数据。") else t("Optional photo metadata will be removed.", "图片将移除可选元数据。"), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ChoiceRow(label: String, values: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    ProPanel {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            values.forEach { (value, text) ->
                FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(text) })
            }
        }
    }
}

private val mebibyte = BigDecimal(1_048_576)
private fun toMiB(bytes: Long): String = BigDecimal(bytes).divide(mebibyte).toPlainString()
private fun toBytes(text: String): Long? {
    if (!Regex("[0-9]{1,13}([.,][0-9]{1,20})?").matches(text)) return null
    return runCatching { BigDecimal(text.replace(',', '.')).multiply(mebibyte).toBigInteger().longValueExact() }.getOrNull()
}

@Composable
private fun ThresholdEditor(settings: ProSettings, t: Translate, update: ((ProSettings) -> ProSettings) -> Unit) {
    var photo by remember(settings.imageThresholdBytes) { mutableStateOf(toMiB(settings.imageThresholdBytes)) }
    var video by remember(settings.videoThresholdBytes) { mutableStateOf(toMiB(settings.videoThresholdBytes)) }
    val photoBytes = toBytes(photo)
    val videoBytes = toBytes(video)
    Text(t("Small-file thresholds (MiB)", "小文件阈值（MiB）"), style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(photo, { photo = it }, Modifier.weight(1f), label = { Text(t("Photos", "图片")) }, isError = photoBytes == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
        OutlinedTextField(video, { video = it }, Modifier.weight(1f), label = { Text(t("Videos", "视频")) }, isError = videoBytes == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
    }
    TextButton(
        enabled = photoBytes != null && videoBytes != null && (photoBytes != settings.imageThresholdBytes || videoBytes != settings.videoThresholdBytes),
        onClick = {
            if (photoBytes != null && videoBytes != null) update { it.copy(imageThresholdBytes = photoBytes, videoThresholdBytes = videoBytes) }
        },
    ) { Text(t("Apply thresholds", "应用阈值")) }
}
