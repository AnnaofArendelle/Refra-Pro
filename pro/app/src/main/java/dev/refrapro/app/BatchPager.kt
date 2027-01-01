// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

internal const val BATCH_PAGE_SIZE = 100

/** A batch's keys are immutable. Include committed rows so a restart also removes staged inputs. */
internal class BatchPager(
    private val total: Int,
    private val counts: () -> Map<String, Int>,
    private val page: (afterUri: String?, limit: Int) -> List<ProBatchItem>,
    private val elapsedMillis: () -> Long,
) {
    suspend fun run(
        commit: suspend (ProBatchItem) -> Unit,
        cleanup: (ProBatchItem) -> Unit,
        progress: suspend (Int) -> Unit,
    ): String {
        val initial = counts()
        check(total > 0 && initial.values.sum() == total)
        var done = initial.filterKeys { it in KeepPolicy.terminal }.values.sum()
        progress(done)
        var notified = elapsedMillis()
        var after: String? = null
        var visited = 0
        while (visited < total) {
            val items = page(after, BATCH_PAGE_SIZE)
            check(items.size in 1..BATCH_PAGE_SIZE)
            for (item in items) {
                val pending = item.status !in KeepPolicy.terminal
                if (pending) commit(item)
                cleanup(item)
                if (pending) {
                    done++
                    val now = elapsedMillis()
                    if (done == total || now - notified >= 1000) {
                        progress(done)
                        notified = now
                    }
                }
            }
            after = items.last().uri
            visited += items.size
        }
        val final = counts()
        check(visited == total && done == total && final.values.sum() == total &&
            final.keys.all { it in KeepPolicy.terminal })
        return when (total) {
            final["CANCELLED"] -> "CANCELLED"
            final["FAILED"] -> "FAILED"
            else -> "DONE"
        }
    }
}
