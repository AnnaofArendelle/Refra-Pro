// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import dev.refrapro.app.OverwriteState.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** Exercise the production journal, commit, rollback and recovery code. Only MediaStore is fake. */
class OverwriteTransactionTest {
    private class ProcessDeath : Error()
    private class Fixture(val dir: File) : OverwriteTarget {
        val old = "original bytes with EXIF and capture date".toByteArray()
        val new = "smaller output".toByteArray()
        var live = old.clone()
        val candidate = File(dir, "encoder-result").apply { writeBytes(new) }
        val r = OverwriteReceipt(dir.name, "batch", "content://media/external_primary/images/media/4",
            "camera.jpg", "image/jpeg", OverwriteDigest.read(old.inputStream()), OverwriteDigest.read(candidate),
            1000, 1234, 12, "DCIM/", 4000)
        var crash: OverwriteState? = null
        var writes = 0
        var verified = 0
        var time = 4500L
        var canRead = true
        var canWrite = true
        var before: () -> Unit = {}
        var write: (ByteArray) -> Unit = { live = it }
        var checkOutput: () -> Unit = {}
        val journal = OverwriteJournal(dir) {
            val requested = crash
            if (requested != null && OverwriteJournal(dir) {}.load().state == requested) {
                crash = null
                throw ProcessDeath()
            }
        }
        fun start(confirm: () -> Unit = {}) = OverwriteTransaction(journal, this) { time }.replace(r, candidate, confirm)
        // New objects simulate restart; no in-memory state survives the interruption.
        var identityMatches = true
        var blocked = false
        fun maintain() = OverwriteTransaction(OverwriteJournal(dir) {}, this) { time }.maintain({ blocked })
        fun restart() {
            OverwriteTransaction(OverwriteJournal(dir) {}, this) { time }.recover()
            maintain()
        }
        fun restore() = OverwriteTransaction(journal, this).restore()
        fun state() = journal.load().state
        override fun open() = if (canRead) live.inputStream() else throw SecurityException("read grant lost")
        override fun checkInitial(r: OverwriteReceipt) { check(live.contentEquals(old)) }
        override fun checkResult(r: OverwriteReceipt) { check(identityMatches) }
        override fun write(r: OverwriteReceipt, expected: OverwriteDigest, file: File, beforeWrite: () -> Unit) {
            before()
            if (!canWrite) throw SecurityException("write grant lost")
            check(OverwriteDigest.read(open()) == expected)
            beforeWrite()
            check(journal.load().state in setOf(WRITING, ROLLING_BACK))
            check(journal.original.readBytes().contentEquals(old))
            writes++
            write(file.readBytes())
        }
        override fun verify(r: OverwriteReceipt, original: Boolean) {
            if (!original) { verified++; checkOutput() }
            check(live.contentEquals(if (original) old else new))
        }
        fun hasOriginal() = live.contentEquals(old) || journal.original.readBytes().contentEquals(old)
    }

    private fun fixture(test: Fixture.() -> Unit) {
        val parent = Files.createTempDirectory("refra-transaction-").toFile()
        val path = File(parent, UUID.randomUUID().toString())
        check(path.mkdir())
        try { Fixture(path).test() } finally {
            check(path.canonicalFile.parentFile == parent.canonicalFile)
            path.deleteRecursively()
            parent.delete()
        }
    }

    @Test fun deathBeforeWritingPreservesOriginalAndDoesNotResumeUnconfirmedWork() {
        for (step in listOf(PREPARED, QUARANTINED, WRITING)) fixture {
            crash = step
            check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
            restart()
            check(writes == 0 && state() == ROLLED_BACK && live.contentEquals(old))
        }
    }

    @Test fun missingConsentOrChangedConfirmationCannotReachTruncate() = fixture {
        var calls = 0
        check(runCatching { start { if (++calls == 2) error("consent expired") } }.isFailure)
        check(writes == 0 && state() == ROLLED_BACK && live.contentEquals(old))
    }

    @Test fun sourceChangedJustBeforeOpeningIsNotReplaced() = fixture {
        val edited = "external revision".toByteArray()
        before = { live = edited }
        check(runCatching { start() }.isFailure)
        check(writes == 0 && live.contentEquals(edited) && hasOriginal())
    }

    @Test fun diskFullAtEveryOutputPrefixRollsBackImmediately() {
        for (n in 0..14) fixture {
            write = { bytes ->
                if (writes == 1) { live = bytes.copyOf(n); throw IOException("disk full") }
                live = bytes
            }
            check(runCatching { start() }.isFailure)
            check(state() == ROLLED_BACK && live.contentEquals(old))
        }
    }

    @Test fun deathAfterTruncateOrShortWriteRecoversOnNextStart() {
        for (n in listOf(0, 3, 11)) fixture {
            write = { live = it.copyOf(n); throw ProcessDeath() }
            check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
            check(state() == WRITING && hasOriginal())
            write = { live = it }
            restart(); restart()
            check(writes == 2 && state() == ROLLED_BACK && live.contentEquals(old))
        }
    }

    @Test fun crashAtVerifyOrCommitNeverDoubleWrites() {
        for (step in listOf(VERIFIED, COMMITTED)) fixture {
            crash = step
            check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
            restart(); restart()
            check(state() == COMMITTED && live.contentEquals(new) && writes == 1 && hasOriginal())
        }
    }

    @Test fun completeWriteBeforeCrashMustBeVerifiedAgain() = fixture {
        write = { live = it; throw ProcessDeath() }
        check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
        check(verified == 0)
        restart()
        check(verified == 1 && state() == COMMITTED && hasOriginal())
    }

    @Test fun badPostwriteMetadataRollsBack() = fixture {
        checkOutput = { error("wrong orientation or capture time") }
        check(runCatching { start() }.isFailure)
        check(state() == ROLLED_BACK && live.contentEquals(old))
    }

    @Test fun revokedWriteGrantNeverExpiresSoleBackupAndReauthorizationRecovers() = fixture {
        write = { live = it.copyOf(3); canWrite = false; throw IOException("revoked") }
        check(runCatching { start() }.isFailure)
        time += OverwriteTransaction.RETENTION * 2
        check(runCatching { restart() }.isFailure)
        check(state() == RECOVERY_REQUIRED && hasOriginal())
        canWrite = true; write = { live = it }
        restore()
        check(live.contentEquals(old) && state() == ROLLED_BACK)
    }

    @Test fun crashDuringRollbackRestoresFromUntouchedQuarantine() = fixture {
        checkOutput = { error("invalid result") }
        write = {
            if (writes == 2) { live = it.copyOf(7); throw ProcessDeath() }
            live = it
        }
        check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
        check(state() == ROLLING_BACK && hasOriginal())
        restart()
        check(state() == ROLLED_BACK && live.contentEquals(old))
    }

    @Test fun foreignContentAfterCrashIsNeverOverwrittenAndCanExport() = fixture {
        val edited = "unrelated".toByteArray()
        write = { live = edited; throw ProcessDeath() }
        check(runCatching { start() }.exceptionOrNull() is ProcessDeath)
        check(runCatching { restart() }.isFailure)
        check(state() == RECOVERY_REQUIRED && live.contentEquals(edited) && writes == 1)
        val export = ByteArrayOutputStream()
        journal.export(journal.load(), export)
        check(export.toByteArray().contentEquals(old) && hasOriginal())
    }

    @Test fun manualUndoOfChangedOrInaccessibleOutputRefusesAndRetainsBackup() = fixture {
        start()
        canWrite = false
        check(runCatching { restore() }.isFailure)
        check(state() == COMMITTED && live.contentEquals(new) && hasOriginal())
        canWrite = true; live = "new edit".toByteArray()
        check(runCatching { restore() }.isFailure)
        time += OverwriteTransaction.RETENTION
        restart()
        check(state() == COMMITTED && writes == 1 && hasOriginal())
    }

    @Test fun manualRestorationResumesAfterDeath() = fixture {
        start()
        write = { live = it.copyOf(2); throw ProcessDeath() }
        check(runCatching { restore() }.exceptionOrNull() is ProcessDeath)
        check(hasOriginal())
        write = { live = it }
        restart()
        check(state() == RESTORED && live.contentEquals(old))
    }

    @Test fun thirtyDayCleanupRequiresProvenLiveResult() = fixture {
        start()
        time += OverwriteTransaction.RETENTION - 1
        restart()
        check(state() == COMMITTED && hasOriginal())
        canRead = false; time++
        check(runCatching { restart() }.isFailure)
        check(hasOriginal())
        canRead = true; restart()
        check(state() == EXPIRED && !journal.original.exists() && live.contentEquals(new))
    }

    @Test fun corruptJournalNeverAuthorizesRestoreOrGarbageCollection() = fixture {
        start()
        File(dir, "journal").appendBytes(byteArrayOf(42))
        time += OverwriteTransaction.RETENTION * 3
        check(runCatching { restart() }.isFailure)
        check(runCatching { restore() }.isFailure)
        check(writes == 1 && live.contentEquals(new) && hasOriginal())
    }

    @Test fun maintenanceRejectsConcurrentRecoveryAndReusedMediaIdEvenWithIdenticalBytes() = fixture {
        start()
        time += OverwriteTransaction.RETENTION
        blocked = true
        canRead = false
        maintain() // no read grant needed to reject a blocked target
        check(state() == COMMITTED && hasOriginal())
        canRead = true
        blocked = false
        identityMatches = false
        check(runCatching { maintain() }.isFailure)
        check(state() == COMMITTED && hasOriginal())
        identityMatches = true
        maintain()
        check(state() == EXPIRED && writes == 1 && verified == 1 && live.contentEquals(new))
    }

    @Test fun coldRecoveryDoesNotExpireAndUnlinkFailureRetriesWithoutMediaWrites() = fixture {
        start()
        time += OverwriteTransaction.RETENTION
        OverwriteTransaction(journal, this) { time }.recover()
        check(state() == COMMITTED && hasOriginal())
        check(journal.candidate.mkdir()) // not a regular file: fail closed before deleting the original
        check(runCatching { maintain() }.isFailure)
        check(state() == COMMITTED && hasOriginal())
        check(journal.candidate.delete())
        maintain()
        check(state() == EXPIRED && !journal.original.exists() && writes == 1 && verified == 1)
    }

    @Test fun legacyExpiredWithBackupRechecksFingerprintAndPendingBeforeRetry() = fixture {
        journal.save(start().copy(state = EXPIRED))
        time += OverwriteTransaction.RETENTION
        live = new.clone().also { it[0]++ }
        maintain()
        check(hasOriginal())
        live = new.clone()
        blocked = true
        maintain()
        check(hasOriginal())
        blocked = false
        maintain()
        check(!journal.original.exists() && writes == 1 && live.contentEquals(new))
    }

    @Test fun damagedQuarantineNeverOverwritesAGoodResult() = fixture {
        start()
        journal.original.writeText("corrupt backup")
        check(runCatching { restore() }.isFailure)
        check(writes == 1 && live.contentEquals(new))
    }
}
