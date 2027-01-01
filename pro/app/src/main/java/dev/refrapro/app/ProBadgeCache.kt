// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One verified fingerprint per id. Active subscriptions live only for the cell's lifetime. */
internal class ProBadgeCache<K : Any> {
    private class Revision(val debounce: Boolean)
    private class Watch {
        val revision = MutableStateFlow(Revision(false))
        var subscribers = 0
    }

    private val watches = mutableMapOf<Long, Watch>()
    private val permits = Semaphore(4)
    private val results = object : LinkedHashMap<Long, Pair<K, Boolean>>(512, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<K, Boolean>>) = size > 512
    }

    /** Invalidate immediately, debounce only the replacement query. Unknown changes affect all ids. */
    @Synchronized fun invalidate(mediaId: Long? = null, debounce: Boolean = false) {
        val next = Revision(debounce)
        if (mediaId == null) {
            results.clear()
            watches.values.toList().forEach { it.revision.value = next }
        } else {
            results.remove(mediaId)
            watches[mediaId]?.revision?.value = next
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(mediaId: Long, read: () -> K?, verify: suspend (K) -> Boolean): Flow<Boolean> = flow {
        val watch = synchronized(this@ProBadgeCache) {
            watches.getOrPut(mediaId) { Watch() }.also { it.subscribers++ }
        }
        try {
            emitAll(watch.revision.transformLatest { revision ->
                emit(false)
                if (revision.debounce) delay(250)
                val eligible = try {
                    permits.withPermit {
                        withContext(Dispatchers.IO) {
                            val key = read() ?: return@withContext false
                            currentCoroutineContext().ensureActive()
                            val cached = synchronized(this@ProBadgeCache) {
                                results[mediaId]?.takeIf { it.first == key }?.second
                            }
                            cached ?: verify(key).also { result ->
                                currentCoroutineContext().ensureActive()
                                synchronized(this@ProBadgeCache) {
                                    if (watch.revision.value === revision) results[mediaId] = key to result
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false // Missing permission, unreadable transaction or provider failure.
                }
                if (watch.revision.value === revision) emit(eligible)
            }.buffer(0))
        } finally {
            synchronized(this@ProBadgeCache) {
                if (--watch.subscribers == 0) watches.remove(mediaId)
            }
        }
    }
}
