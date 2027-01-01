// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProBadgeCacheTest {
    @Test fun boundedAccessOrderAndInvalidation() = runBlocking {
        val cache = ProBadgeCache<String>()
        var checks = 0
        suspend fun lookup(id: Long, fingerprint: String = "initial") {
            check(cache.observe(id, { fingerprint }) { checks++; true }.drop(1).first())
        }
        for (id in 1L..512L) lookup(id)
        lookup(1)
        lookup(513)
        lookup(1)
        check(checks == 513)
        lookup(2)
        check(checks == 514)
        lookup(2, "different volume/uri/revision")
        check(checks == 515)
        cache.invalidate(1)
        lookup(2, "different volume/uri/revision")
        lookup(1)
        check(checks == 516)
        cache.invalidate()
        lookup(1)
        check(checks == 517)
    }

    @Test fun observerBurstOnlyRefreshesSubscribedId() = runBlocking {
        withTimeout(10_000) {
            val cache = ProBadgeCache<Long>()
            val reads = AtomicInteger()
            val events = Channel<Boolean>(Channel.UNLIMITED)
            val flow = cache.observe(7, { reads.incrementAndGet(); 7L }) { true }
            check(reads.get() == 0)
            val job = launch { flow.collect { events.send(it) } }
            check(!events.receive() && events.receive())
            cache.invalidate(8)
            repeat(30) { cache.invalidate(7, debounce = true) }
            check(!events.receive())
            while (!events.receive()) { /* waiting for the replacement result */ }
            check(reads.get() == 2)
            job.cancelAndJoin()
            cache.invalidate()
            check(reads.get() == 2)
        }
    }

    @Test fun invalidationCancelsVerificationAndMissingRowsFailClosed() = runBlocking {
        withTimeout(10_000) {
            val cache = ProBadgeCache<Long>()
            val started = CompletableDeferred<Unit>()
            val events = Channel<Boolean>(Channel.UNLIMITED)
            val job = launch {
                cache.observe(9, { if (started.isCompleted) null else 9L }) {
                    started.complete(Unit)
                    awaitCancellation()
                }.collect { events.send(it) }
            }
            check(!events.receive())
            started.await()
            cache.invalidate()
            check(!events.receive() && !events.receive())
            job.cancelAndJoin()
            check(!cache.observe(9, { error("provider failure") }) { true }.drop(1).first())
        }
    }
}
