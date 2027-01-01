// SPDX-License-Identifier: Apache-2.0
// REFRA_PRO_HOOK_BEGIN H5: regression only; the production cloud queue stays unchanged.
package dev.refrapro.regression

import com.dot.gallery.cloud.sync.backupLocalRevisionKey
import com.dot.gallery.cloud.sync.backupRevisionLocalUri
import com.dot.gallery.cloud.sync.isBackupRevisionCached
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Exercise the fork's actual SQLite pruning fixture and the upstream destination-aware queue key. */
class PrunedUploadDedupTest {
    @Test fun pruningPreservesPublishingGuardAndDuplicateBlock() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val fixture = File(root, "scripts/refra-pro/tests/test_prune.py")
        val test = ProcessBuilder("python3", "-B", fixture.absolutePath)
            .directory(root).redirectErrorStream(true).start()
        val output = try {
            check(test.waitFor(90, TimeUnit.SECONDS)) { "SQLite pruning test timed out" }
            test.inputStream.bufferedReader().use { it.readText() }
        } finally { if (test.isAlive) test.destroyForcibly() }
        check(test.exitValue() == 0 && output.lineSequence().any { it == "PRUNE_GUARD_OK" }) { output }
        val before = output.lineSequence().single { it.startsWith("BEFORE\t") }.split('\t')
        val after = output.lineSequence().single { it.startsWith("ARTIFACT\t") }.split('\t')
        check(before.drop(1) == after.drop(1)) { "Pruning changed the artifact identity" }
        val (_, id, uri, size, mtime) = after
        val target = "/Pictures/Refra Pro/test.jpg"
        val key = backupRevisionLocalUri(before[2], target)
        val saved = setOf(backupLocalRevisionKey(key, before[3].toLong(), before[4].toLong() / 1000))
        fun duplicate(path: String, length: Long) = isBackupRevisionCached(
            uri = backupRevisionLocalUri(uri, path), mediaId = id.toLong(), label = "test.jpg",
            mimeType = "image/jpeg", size = length, timestamp = mtime.toLong() / 1000,
            localRevisions = saved, remoteRevisions = emptySet(),
        )
        check(duplicate(target, size.toLong())) { "Pruned output was requeued despite a matching backup" }
        check(!duplicate(target, size.toLong() + 1))
        check(!duplicate("/Another/test.jpg", size.toLong()))
    }
}
// REFRA_PRO_HOOK_END H5
