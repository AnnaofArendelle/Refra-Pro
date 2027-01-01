// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 100
private const val WINDOW_SIZE = 3 * PAGE_SIZE

/** Each refresh replaces the whole paging session, including its cursor and pending effect. */
@Composable
internal fun <T : Any> HistoryScreen(
    title: String,
    t: Translate,
    close: () -> Unit,
    revision: Int = 0,
    blocked: Boolean = false,
    rowKey: (T) -> Any,
    query: (limit: Int, before: T?) -> List<T>,
    row: @Composable (T) -> Unit,
) {
    BackHandler { if (!blocked) close() }
    var refresh by remember { mutableIntStateOf(0) }
    key(revision, refresh) {
        var entries by remember { mutableStateOf(emptyList<T>()) }
        var hasMore by remember { mutableStateOf(true) }
        var trimmed by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(true) }
        var request by remember { mutableIntStateOf(0) }
        LaunchedEffect(request) {
            val before = entries.lastOrNull()
            try {
                val page = withContext(Dispatchers.IO) { query(PAGE_SIZE, before) }
                val merged = (entries + page).distinctBy(rowKey)
                hasMore = page.size == PAGE_SIZE && merged.size > entries.size
                trimmed = trimmed || merged.size > WINDOW_SIZE
                entries = merged.takeLast(WINDOW_SIZE)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
            }
        }
        fun reload() {
            if (!blocked && !loading) {
                loading = true
                refresh++
            }
        }
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            ProBar(title, t, close, enabled = !blocked, refresh = if (loading) null else ::reload)
            if (trimmed) TextButton(enabled = !blocked && !loading, onClick = ::reload) {
                Text(t("Return to latest", "回到最新记录"))
            }
            LazyColumn(
                modifier = Modifier.widthIn(max = 632.dp).fillMaxWidth().weight(1f),
                state = rememberLazyListState(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(entries, key = rowKey) { row(it) }
                item {
                    when {
                        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        failed -> Text(t("Cannot load history.", "无法读取历史。"), color = MaterialTheme.colorScheme.error)
                        entries.isEmpty() -> Text(t("No results yet.", "暂无结果。"))
                    }
                    if (hasMore && !loading) TextButton(
                        modifier = Modifier.fillMaxWidth(), enabled = !blocked,
                        onClick = {
                            if (!loading && hasMore) {
                                loading = true
                                failed = false
                                request++
                            }
                        },
                    ) { Text(if (failed) t("Retry", "重试") else t("Load more", "加载更多")) }
                }
            }
        }
    }
}

@Composable
internal fun OptimizationHistory(t: Translate, close: () -> Unit) {
    HistoryScreen<ProHistoryEntry>(
        title = t("Optimization history", "优化历史"), t = t, close = close,
        rowKey = { it.id }, query = { limit, before -> ProRuntime.db.history(limit, before) },
    ) { entry ->
        ProPanel {
            val counts = entry.statusCounts
            val output = entry.outputSize ?: "—"
            if (counts != null || entry.status == "SUMMARY") {
                Text(t("Batch summary", "批次摘要"), style = MaterialTheme.typography.titleMedium)
                val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.createdAt))
                ProHint("$date · ${entry.batchId}")
                if (counts != null) Text(counts.entries.joinToString(" · ") { (status, count) ->
                    "${historyStatus(status, t)}: $count"
                }, style = MaterialTheme.typography.bodyMedium)
                Text(t("Originals: ${entry.originalSize} B · Output: $output B", "原件：${entry.originalSize} B · 输出：$output B"),
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text(entry.displayName, style = MaterialTheme.typography.bodyMedium)
                Text("${historyStatus(entry.status, t)} · ${entry.originalSize} → $output B", style = MaterialTheme.typography.bodySmall)
                entry.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

private fun historyStatus(status: String, t: Translate) = when (status) {
    "COMPRESSED" -> t("Compressed", "已压缩")
    "NO_GAIN" -> t("No savings", "无收益")
    "ALREADY_SMALL" -> t("Already small", "本来就小")
    "CANCELLED" -> t("Cancelled", "已取消")
    "FAILED" -> t("Failed", "失败")
    else -> status
}
