/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import java.io.File
import kotlin.math.abs

/** Immutable receipt written before inserting any public row. */
internal data class Publication(
    val name: String,
    val mime: String,
    val size: Long,
    val hash: String,
    val dateTaken: Long?,
    val sourceHash: String,
    val uri: String? = null,
) {
    val video get() = mime.startsWith("video/")
    fun matches(actual: Pair<String, Long>) = size > 0 && size == actual.second && hash == actual.first
}

internal object KeepPolicy {
    val terminal = setOf("COMPRESSED", "NO_GAIN", "ALREADY_SMALL", "FAILED", "CANCELLED")

    fun skipped(bytes: Long, threshold: Long, noGain: Boolean): String = when {
        !noGain || bytes <= 0 -> "FAILED"
        bytes <= threshold -> "ALREADY_SMALL"
        else -> "NO_GAIN"
    }

    fun imageGeometry(width: Int, height: Int, orientation: Int, sourceOrientation: Int,
                      preserveOrientation: Boolean, expectedWidth: Int, expectedHeight: Int): Boolean {
        if (orientation !in 1..8 || width <= 0 || height <= 0) return false
        if (orientation != (if (preserveOrientation) sourceOrientation else 1)) return false
        return if (orientation >= 5) height == expectedWidth && width == expectedHeight
        else width == expectedWidth && height == expectedHeight
    }

    fun videoGeometry(sourceWidth: Int, sourceHeight: Int, width: Int, height: Int,
                      originalDuration: Long, duration: Long): Boolean {
        if (minOf(sourceWidth, sourceHeight, width, height) <= 0 || minOf(originalDuration, duration) <= 0) return false
        val aspectRatio = (width.toDouble() * sourceHeight) / (height.toDouble() * sourceWidth)
        return abs(aspectRatio - 1.0) <= 0.03 && abs(originalDuration - duration) <= maxOf(1000L, originalDuration / 50)
    }

    enum class Recovery { INSERT, COMPLETE_PENDING, ADOPT_VERIFIED, ABORT }

    /** Never create a second row if a recorded destination can no longer be proven. */
    fun recovery(recordedUri: String?, foundUri: String?, owned: Boolean, pending: Boolean,
                 hashMatches: Boolean): Recovery = when {
        foundUri == null -> if (recordedUri == null) Recovery.INSERT else Recovery.ABORT
        !owned || (recordedUri != null && recordedUri != foundUri) || !hashMatches -> Recovery.ABORT
        pending -> Recovery.COMPLETE_PENDING
        else -> Recovery.ADOPT_VERIFIED
    }

    private val shareName = Regex("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}\\.[a-zA-Z0-9]{1,12}")

    /** The only staged input eligible for cleanup is one direct child created by the share receiver. */
    fun privateShare(root: File, candidate: File): Boolean =
        candidate.parentFile == root && shareName.matches(candidate.name) &&
            candidate.canonicalFile == File(root.canonicalFile, candidate.name)
}
