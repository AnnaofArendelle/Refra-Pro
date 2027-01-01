/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Folder names scope the UI, not the upload gate. Selections always use actual volume URIs. */
@Composable
internal fun MediaPicker(
    settings: ProSettings,
    albumsOnly: Boolean,
    busy: Boolean,
    t: Translate,
    onBack: () -> Unit,
    onSaveAlbums: (Set<String>) -> Unit,
    onQueue: (List<LocalMediaRecord>) -> Unit,
    onOverwrite: (List<LocalMediaRecord>) -> Unit,
) {
    val context = LocalContext.current
    val permissions = remember {
        if (Build.VERSION.SDK_INT < 33) arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        else buildList {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            if (Build.VERSION.SDK_INT >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }.toTypedArray()
    }
    var reload by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { reload++ }
    val manage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { reload++ }
    val fullAccess = remember(reload) {
        permissions.take(2).all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }
    var folders by remember { mutableStateOf<Map<String, List<LocalMediaRecord>>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var scope by remember { mutableStateOf(settings.enabledAlbums) }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var revealAll by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(reload) {
        folders = null
        failed = false
        selected = emptySet()
        try {
            folders = withContext(Dispatchers.IO) {
                ProMediaStore.queryAll(context, Int.MAX_VALUE).groupBy { it.relativePath.orEmpty() }.toSortedMap()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val data = folders.orEmpty()
    val visible = remember(data, revealAll, albumsOnly, settings.enabledAlbums) {
        if (albumsOnly) (data.keys + settings.enabledAlbums).sorted()
        else data.keys.filter { revealAll || settings.enabledAlbums.isEmpty() || it in settings.enabledAlbums }
    }
    if (confirm) {
        var overwrite by remember(settings.overwriteEnabled, settings.defaultOverwrite) {
            mutableStateOf(settings.overwriteEnabled && settings.defaultOverwrite)
        }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(t("Compress ${selected.size} item(s)?", "压缩 ${selected.size} 项？")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (settings.overwriteEnabled) {
                        SettingSwitch(t("Replace originals in this batch", "本批覆盖原件"), overwrite, !busy) { overwrite = it }
                    }
                    if (overwrite) {
                        Text(t("Review each item before confirming. This step does not change any files.",
                            "下一步将核对所选项目，确认前不会修改原件。"))
                    } else CopyNotice(settings, t)
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirm = false
                    val chosen = data.values.flatMap { album -> album.filter { it.uri.toString() in selected } }
                    if (overwrite && settings.overwriteEnabled) onOverwrite(chosen) else onQueue(chosen)
                }) { Text(if (overwrite) t("Review batch", "核对批次") else t("Compress copies", "压缩并保留原件")) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(t("Cancel", "取消")) } },
        )
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ProBar(if (albumsOnly) t("Album scope", "相册范围") else t("Select media", "选择媒体"),
            t, onBack = onBack, enabled = !busy, refresh = { reload++ })
        LazyColumn(Modifier.weight(1f).widthIn(max = 632.dp).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!fullAccess) item {
                ProHint(t("Only accessible items are shown. Allow access to include more photos or videos.", "仅显示可访问的项目。授权后可选择更多图片或视频。"))
                Row {
                    TextButton(onClick = { ask.launch(permissions) }) { Text(t("Manage access", "管理授权")) }
                    TextButton(onClick = {
                        manage.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    }) { Text(t("App settings", "应用设置")) }
                }
            }
            if (albumsOnly) item {
                ProHint(t("Choose albums for the picker and badges. This does not limit WebDAV protection. Leave empty for all albums.", "选择默认显示和标注徽标的相册。不限制 WebDAV 门禁范围。不勾选表示全部相册。"))
                TextButton(onClick = { scope = emptySet() }) { Text(t("Reset to all albums", "重置为全部相册")) }
            } else item {
                ProHint(t("Check an album to select all its items. Tap its name to choose individual files.", "勾选相册可全选其中的媒体，点击相册名称可逐项选择。"))
                if (!revealAll && settings.enabledAlbums.isNotEmpty()) {
                    TextButton(onClick = { revealAll = true }) { Text(t("Show other albums", "显示其他相册")) }
                }
            }
            when {
                failed -> item { Text(t("Could not read albums. Check access and refresh.", "读取相册失败，请检查权限并刷新。")) }
                folders == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                visible.isEmpty() -> item { Text(t("No media here.", "暂无媒体。")) }
                else -> visible.forEach { path ->
                    val files = data[path].orEmpty()
                    item(key = "album:$path") {
                        val checked = if (albumsOnly) path in scope else files.all { it.uri.toString() in selected }
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer).padding(end = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, enabled = !busy, onCheckedChange = { value ->
                                if (albumsOnly) scope = if (value) scope + path else scope - path
                                else {
                                    val uris = files.map { it.uri.toString() }.toSet()
                                    selected = if (value) selected + uris else selected - uris
                                }
                            })
                            Column(Modifier.weight(1f).clickable(enabled = !busy) {
                                if (albumsOnly) scope = if (checked) scope - path else scope + path
                                else expanded = if (path in expanded) expanded - path else expanded + path
                            }.padding(vertical = 12.dp)) {
                                Text(path.ifEmpty { t("Other media", "其他媒体") }, style = MaterialTheme.typography.titleSmall)
                                Text(if (albumsOnly) t("${files.size} visible", "可见 ${files.size} 项")
                                    else "${files.count { it.uri.toString() in selected }} / ${files.size}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (!albumsOnly) IconButton(enabled = !busy, onClick = {
                                expanded = if (path in expanded) expanded - path else expanded + path
                            }) {
                                Icon(if (path in expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    contentDescription = if (path in expanded) t("Collapse album", "收起相册") else t("Expand album", "展开相册"))
                            }
                        }
                    }
                    if (!albumsOnly && path in expanded) items(files, key = { it.uri.toString() }) { media ->
                        val key = media.uri.toString()
                        val checked = key in selected
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)
                                .toggleable(checked, enabled = !busy, role = Role.Checkbox) { value ->
                                selected = if (value) selected + key else selected - key
                            }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null, modifier = Modifier.padding(horizontal = 12.dp))
                            MediaThumbnail(media)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(media.displayName, style = MaterialTheme.typography.bodyMedium)
                                Text("${media.mime} · ${media.size / 1024} KiB", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
        if (albumsOnly) {
            Button(enabled = !busy, onClick = { onSaveAlbums(scope) }, modifier = Modifier.widthIn(max = 632.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 52.dp)) {
                Text(if (scope.isEmpty()) t("Use all albums", "使用全部相册") else t("Use ${scope.size} albums", "使用 ${scope.size} 个相册"))
            }
        } else {
            Button(enabled = selected.isNotEmpty() && !busy && settings.anyCompressionEntry, onClick = { confirm = true }, modifier = Modifier.widthIn(max = 632.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 52.dp)) {
                Text(if (busy) t("Preparing…", "准备中…") else t("Review ${selected.size} selected", "确认所选 ${selected.size} 项"))
            }
        }
    }
}

@Composable
private fun MediaThumbnail(media: LocalMediaRecord) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<ImageBitmap?>(null, media.uri, media.dateModified) {
        value = withContext(Dispatchers.IO) {
            runCatching { resolver.loadThumbnail(media.uri, Size(144, 144), null).asImageBitmap() }.getOrNull()
        }
    }
    Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        image?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}
