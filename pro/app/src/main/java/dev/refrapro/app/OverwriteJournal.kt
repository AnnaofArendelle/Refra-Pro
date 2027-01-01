// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal enum class OverwriteState {
    PREPARED, QUARANTINED, WRITING, VERIFIED, COMMITTED,
    ROLLING_BACK, ROLLED_BACK, RECOVERY_REQUIRED, RESTORED, EXPIRED;

    val pending get() = this in setOf(PREPARED, QUARANTINED, WRITING, VERIFIED, ROLLING_BACK, RECOVERY_REQUIRED)
}

internal data class OverwriteRecord(
    val id: String, val batchId: String, val uri: String, val displayName: String,
    val createdAt: Long, val state: OverwriteState, val canExport: Boolean,
    val dueKey: Long? = null, // maintenance cursor: commit time, not history creation time
) {
    val canRestore get() = canExport && state in setOf(OverwriteState.COMMITTED, OverwriteState.RECOVERY_REQUIRED)
}

internal data class OverwriteDigest(val size: Long, val sha: String) {
    init { require(size >= 0 && sha.matches(Regex("[0-9a-f]{64}"))) }
    companion object {
        fun read(input: InputStream): OverwriteDigest = input.use {
            val (sha, length) = sha256Hex(it)
            OverwriteDigest(length, sha)
        }
        fun read(file: File) = read(file.inputStream())
    }
}

internal data class OverwriteReceipt(
    val id: String, val batchId: String, val uri: String, val name: String, val mime: String,
    val original: OverwriteDigest, val result: OverwriteDigest, val mtime: Long,
    val taken: Long?, val added: Long, val relativePath: String, val created: Long,
    val state: OverwriteState = OverwriteState.PREPARED,
    val manualRestore: Boolean = false, val committed: Long = 0,
) {
    init {
        require(UUID.fromString(id).toString() == id && batchId.isNotBlank() && uri.isNotBlank())
        require(result.size in 1 until original.size && original.sha != result.sha)
        require(mtime > 0 && created > 0 && added >= 0)
    }
}

/** No Java serialization, unbounded reads, or persisted file paths. One atomic record per UUID. */
internal class OverwriteJournal(val dir: File, private val syncDir: (File) -> Unit) {
    val original = File(dir, "original")
    val candidate = File(dir, "candidate")
    private val record = File(dir, "journal")

    private fun absent(file: File) = Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    fun copiesAbsent() = absent(original) && absent(candidate)
    fun empty() = absent(record) && copiesAbsent()

    /** Only private paths. A failed unlink must not turn a still-usable backup into EXPIRED. */
    fun discardCopies() {
        for (file in listOf(candidate, original)) {
            if (!absent(file)) {
                check(Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                Files.delete(file.toPath())
            }
        }
        syncDir(dir)
    }

    fun save(r: OverwriteReceipt) {
        require(dir.name == r.id)
        val bytes = ByteArrayOutputStream().also { sink ->
            DataOutputStream(sink).use { d ->
                d.writeUTF("RefraPro.Overwrite.1")
                listOf(r.id, r.batchId, r.uri, r.name, r.mime, r.relativePath, r.state.name).forEach(d::writeUTF)
                for (digest in listOf(r.original, r.result)) {
                    d.writeLong(digest.size)
                    d.writeUTF(digest.sha)
                }
                listOf(r.mtime, r.taken ?: -1, r.added, r.created, r.committed).forEach(d::writeLong)
                d.writeBoolean(r.manualRestore)
            }
        }.toByteArray()
        require(bytes.size < 128 * 1024)
        val tmp = File(dir, "journal.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.write(MessageDigest.getInstance("SHA-256").digest(bytes))
            out.fd.sync()
        }
        Files.move(tmp.toPath(), record.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDir(dir)
    }

    fun load(): OverwriteReceipt {
        check(record.length() in 33L..(128L * 1024 + 32)) { "Invalid transaction journal" }
        val bytes = record.readBytes()
        val payload = bytes.copyOf(bytes.size - 32)
        check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
            bytes.copyOfRange(payload.size, bytes.size))) { "Corrupted transaction journal; backup retained" }
        return DataInputStream(ByteArrayInputStream(payload)).use { d ->
            require(d.readUTF() == "RefraPro.Overwrite.1")
            val id = d.readUTF().also { require(it == dir.name) }
            val batch = d.readUTF(); val uri = d.readUTF(); val name = d.readUTF(); val mime = d.readUTF()
            val path = d.readUTF(); val state = OverwriteState.valueOf(d.readUTF())
            fun digest() = OverwriteDigest(d.readLong(), d.readUTF())
            val source = digest(); val output = digest(); val mtime = d.readLong()
            val taken = d.readLong().takeIf { it > 0 }; val added = d.readLong(); val created = d.readLong()
            val committed = d.readLong(); val manual = d.readBoolean()
            require(d.read() == -1)
            OverwriteReceipt(id, batch, uri, name, mime, source, output, mtime, taken,
                added, path, created, state, manual, committed)
        }
    }

    fun stage(file: File, input: InputStream, expected: OverwriteDigest, checkActive: () -> Unit) {
        input.use { source ->
            check(file.createNewFile())
            FileOutputStream(file).use { out ->
                var total = 0L
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    checkActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    check(count > 0 && count <= expected.size - total)
                    out.write(buffer, 0, count)
                    total += count
                }
                check(total == expected.size)
                out.fd.sync()
            }
        }
        syncDir(dir)
        check(OverwriteDigest.read(file) == expected) { "Quarantine verification failed" }
    }

    fun export(r: OverwriteReceipt, output: OutputStream) {
        check(OverwriteDigest.read(original) == r.original) { "Original backup invalid" }
        check(original.inputStream().use { it.copyTo(output, 128 * 1024) } == r.original.size)
        output.flush()
    }
}
