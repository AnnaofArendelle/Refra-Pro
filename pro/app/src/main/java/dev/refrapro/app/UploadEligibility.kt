/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

/** A concrete volume, not the aggregate `external` alias, is part of the persisted identity. */
internal data class UploadRow(val id: Long, val uri: String, val mime: String, val size: Long, val mtime: Long)
internal data class UploadFingerprint(val row: UploadRow, val sha256: String)

internal enum class UploadBlock(val text: String) {
    UNREADABLE("Cannot verify media or settings"),
    UNSTABLE("Media changed during verification"),
    PUBLISHING("Publication incomplete"),
    ORIGINAL("Not compressed by Refra Pro"),
    IDENTITY("Media identity mismatch"),
    SIZE("Fingerprint mismatch (size)"),
    CONTENT("Fingerprint mismatch (content)"),
}

/** Return null only for a complete stable read. Changed mtime alone can be revalidated by hash. */
internal fun uploadBlock(
    before: UploadRow, after: UploadRow, threshold: Long, bytesRead: Long,
    sha256: String, artifact: UploadFingerprint?, publishing: Boolean,
): UploadBlock? = when {
    publishing -> UploadBlock.PUBLISHING
    before != after || bytesRead != before.size -> UploadBlock.UNSTABLE
    before.id <= 0 || before.size <= 0 || before.mtime < 0 || threshold < 0 ||
        sha256.length != 64 || sha256.any { it !in '0'..'9' && it !in 'a'..'f' } -> UploadBlock.UNREADABLE
    before.size <= threshold -> null
    artifact == null -> UploadBlock.ORIGINAL
    artifact.row.id != before.id || artifact.row.uri != before.uri || artifact.row.mime != before.mime -> UploadBlock.IDENTITY
    artifact.row.size != bytesRead -> UploadBlock.SIZE
    artifact.sha256 != sha256 -> UploadBlock.CONTENT
    else -> null
}
