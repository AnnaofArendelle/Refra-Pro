// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchPagerTest {
    @Test fun stress3000() = stress(3000)
    @Test fun stress5000() = stress(5000)

    private fun stress(total: Int) = runBlocking {
        var grouped = 0
        var pages = 0
        var outstanding = 0
        var peak = 0
        var cleaned = 0
        var committed = 0
        val progress = mutableListOf<Int>()
        val heapSamples = mutableListOf<Long>()
        val runtime = Runtime.getRuntime()
        val payload = "x".repeat(16 * 1024)
        fun sampleHeap() {
            // Discard transient allocation noise. The first 500 rows warm up the pager and string operations
            // used by this fixture; keeping all later rows costs at least 39 MiB even at 3000.
            runtime.gc()
            heapSamples += runtime.totalMemory() - runtime.freeMemory()
        }
        // Generate each page on demand. No synthetic full-batch list outside the code under test.
        val pager = BatchPager(total,
            counts = {
                grouped++
                val done = total / 5 + committed
                if (done == total) mapOf("COMPRESSED" to total)
                else mapOf("COMPRESSED" to done, "PROCESSING" to total - done)
            },
            page = { after, limit ->
                pages++
                assertEquals(100, limit)
                assertEquals(0, outstanding)
                val start = after?.substringAfterLast('/')?.toInt()?.plus(1) ?: 0
                assertEquals(cleaned, start)
                outstanding = minOf(limit, total - start)
                peak = maxOf(peak, outstanding)
                List(outstanding) { offset ->
                    val i = start + offset
                    item(i, if (i % 5 == 0) "COMPRESSED" else "PROCESSING").copy(displayName = "$i:$payload")
                }
            },
            elapsedMillis = { committed * 2L },
        )
        val result = pager.run(
            commit = { item ->
                assertTrue(item.mediaId % 5L != 0L)
                committed++
            },
            cleanup = { item ->
                assertEquals(cleaned.toLong(), item.mediaId)
                cleaned++
                outstanding--
                if (cleaned % 500 == 0) sampleHeap()
            },
            progress = { progress.add(it) },
        )
        assertEquals("DONE", result)
        assertEquals(total, cleaned)
        assertEquals(total * 4 / 5, committed)
        assertEquals(0, outstanding)
        assertEquals(100, peak)
        assertEquals(2, grouped)
        assertEquals((total + 99) / 100, pages)
        assertEquals(total / 5, progress.first())
        assertEquals(total, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
        assertTrue(progress.size <= 2 + committed / 500)
        assertEquals(total / 500, heapSamples.size)
        val growth = heapSamples.max() - heapSamples.first()
        println("batch=$total pages=$pages grouped=$grouped peakItems=$peak notifications=${progress.size} " +
            "heapBytesEvery500=$heapSamples growthBytes=$growth")
        assertTrue("Retained heap grew by $growth bytes: $heapSamples", growth <= 32L * 1024 * 1024)
    }

    @Test fun resumeAfterTerminalCommitCleansStagedFilesWithoutReprocessing() = runBlocking {
        for (status in listOf("CANCELLED", "FAILED")) {
            var cleaned = 0
            val pager = BatchPager(3, { mapOf(status to 3) },
                { _, _ -> List(3) { item(it, status) } }, { 0L })
            assertEquals(status, pager.run({ error("Duplicate commit") }, { cleaned++ }, { assertEquals(3, it) }))
            assertEquals(3, cleaned)
        }
    }

    private fun item(i: Int, status: String) = ProBatchItem(
        "batch", "file:///share/${i.toString().padStart(6, '0')}", "image-$i", "image/jpeg",
        i.toLong(), 1024L, status, null, null,
    )
}
