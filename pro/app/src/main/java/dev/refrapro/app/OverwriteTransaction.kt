// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import dev.refrapro.app.OverwriteState.*
import java.io.File
import java.io.InputStream

/** Implementations MUST open without truncating, recheck the same descriptor and call beforeWrite
 * under the target lock, before the very first mutating instruction. Writes are sequential prefixes. */
internal interface OverwriteTarget {
    fun open(): InputStream
    fun checkInitial(r: OverwriteReceipt)
    /** Identity and indexed output metadata only; unlike verify this must never repair metadata. */
    fun checkResult(r: OverwriteReceipt)
    fun write(r: OverwriteReceipt, expected: OverwriteDigest, file: File, beforeWrite: () -> Unit)
    fun verify(r: OverwriteReceipt, original: Boolean)
}

/** This is the production transaction, injectable at the I/O boundary for crash tests. */
internal class OverwriteTransaction(
    private val journal: OverwriteJournal,
    private val target: OverwriteTarget,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private fun save(r: OverwriteReceipt, state: OverwriteState) = r.copy(state = state).also(journal::save)
    private fun current() = OverwriteDigest.read(target.open())

    fun replace(r: OverwriteReceipt, output: File, checkConfirmed: () -> Unit): OverwriteReceipt {
        check(r.state == PREPARED)
        checkConfirmed()
        target.checkInitial(r)
        journal.save(r)
        try {
            journal.stage(journal.original, target.open(), r.original) {}
            journal.stage(journal.candidate, output.inputStream(), r.result) {}
            save(r, QUARANTINED)
            target.checkInitial(r)
            target.write(r, r.original, journal.candidate) {
                checkConfirmed()
                save(r, WRITING)
            }
            return commit(r)
        } catch (error: Exception) {
            // Read the durable journal rather than guessing whether truncate() was reached.
            try {
                val saved = journal.load()
                when (saved.state) {
                    PREPARED, QUARANTINED -> abandoned(saved)
                    WRITING, VERIFIED -> rollback(saved)
                    else -> Unit
                }
            } catch (recovery: Exception) { error.addSuppressed(recovery) }
            throw error
        }
    }

    private fun commit(r: OverwriteReceipt): OverwriteReceipt {
        check(current() == r.result) { "Replacement readback mismatch" }
        target.verify(r, original = false)
        check(current() == r.result) { "Replacement changed during verification" }
        save(r, VERIFIED)
        val committed = save(r.copy(committed = now()), COMMITTED)
        journal.candidate.delete()
        return committed
    }

    private fun abandoned(r: OverwriteReceipt) {
        // No destructive operation before WRITING. If an external app altered the original in the
        // meantime, do not discard a valid recovery copy of its earlier revision.
        save(r, ROLLED_BACK)
        journal.candidate.delete()
        if (runCatching { current() == r.original }.getOrDefault(false)) journal.original.delete()
    }

    fun recover() {
        val r = journal.load()
        when (r.state) {
            PREPARED, QUARANTINED -> abandoned(r)
            WRITING, VERIFIED -> {
                try {
                    if (current() == r.result) commit(r) else rollback(r)
                } catch (error: Exception) {
                    val saved = journal.load()
                    if (saved.state == WRITING || saved.state == VERIFIED) rollback(saved) else throw error
                }
            }
            ROLLING_BACK, RECOVERY_REQUIRED -> rollback(r)
            COMMITTED, EXPIRED, RESTORED, ROLLED_BACK -> Unit
        }
    }

    /** Called under the same lock as replace/restore. Legacy EXPIRED may still have a backup
     * (the old order recorded expiry before unlink); recheck it under the same rules. */
    fun maintain(blocked: (String) -> Boolean, mutate: (() -> Unit) -> Unit = { it() }) {
        val r = journal.load()
        if (r.state != COMMITTED && r.state != EXPIRED) return
        if (r.manualRestore || r.committed <= 0 || r.committed > now() - RETENTION || blocked(r.uri)) return
        target.checkResult(r)
        if (current() != r.result) return
        target.checkResult(r)
        mutate {
            journal.discardCopies()
            if (r.state == COMMITTED) save(r, EXPIRED)
        }
    }

    fun restore() {
        val r = journal.load()
        if (r.state == RECOVERY_REQUIRED) {
            rollback(r)
            return
        }
        check(r.state == COMMITTED) { "No committed replacement to undo" }
        check(current() == r.result) { "File changed after replacement; export the original instead" }
        // A manual undo cannot silently resume if the caller couldn't get write authorization.
        check(OverwriteDigest.read(journal.original) == r.original) { "Backup verification failed" }
        val manual = r.copy(manualRestore = true)
        try {
            target.write(manual, r.result, journal.original) { save(manual, ROLLING_BACK) }
            finishRollback(manual)
        } catch (error: Exception) {
            if (journal.load().state == ROLLING_BACK) {
                try { rollback(manual.copy(state = ROLLING_BACK)) }
                catch (recovery: Exception) { error.addSuppressed(recovery); throw error }
            } else throw error
        }
    }

    /** A partial write may be repaired only if the target is exactly one of our staged prefixes.
     * A third-party revision is never overwritten; the original remains available for export. */
    private fun isPrefix(content: OverwriteDigest, file: File, expected: OverwriteDigest): Boolean {
        if (!file.isFile || content.size >= expected.size || OverwriteDigest.read(file) != expected) return false
        if (content.size == 0L) return true
        file.inputStream().use { source ->
            val prefix = object : InputStream() {
                var remaining = content.size
                override fun read(): Int = error("Buffered read required")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining == 0L) return -1
                    val n = source.read(b, off, minOf(remaining, len.toLong()).toInt())
                    check(n > 0)
                    remaining -= n
                    return n
                }
            }
            return OverwriteDigest.read(prefix) == content
        }
    }

    private fun rollback(r: OverwriteReceipt) {
        try {
            val actual = current()
            if (actual != r.original) {
                check(OverwriteDigest.read(journal.original) == r.original) { "Backup verification failed" }
                check(actual == r.result || isPrefix(actual, journal.candidate, r.result) ||
                    (r.state in setOf(ROLLING_BACK, RECOVERY_REQUIRED) && isPrefix(actual, journal.original, r.original))) {
                    "Concurrent edit; preserved backup for export"
                }
                target.write(r, actual, journal.original) { save(r, ROLLING_BACK) }
            }
            finishRollback(r)
        } catch (error: Exception) {
            save(r, RECOVERY_REQUIRED)
            throw error
        }
    }

    private fun finishRollback(r: OverwriteReceipt) {
        check(current() == r.original) { "Original restoration incomplete" }
        target.verify(r, original = true)
        check(current() == r.original) { "Restored bytes changed" }
        save(r, if (r.manualRestore) RESTORED else ROLLED_BACK)
        journal.candidate.delete()
        journal.original.delete()
    }

    companion object { const val RETENTION = 30L * 24 * 60 * 60 * 1000 }
}
