/*
 * Vendored from imabhinavdev/photo-compressor v1.0.7 (Apache-2.0).
 */
package app.photocompressor.storage

import android.system.ErrnoException
import android.system.OsConstants

/** True when this failure, or one of its causes, is a "no space left on device" error. */
internal fun Throwable.isOutOfSpace(): Boolean {
    var t: Throwable? = this
    var depth = 0
    while (t != null && depth < 8) {
        if (t is ErrnoException && (t.errno == OsConstants.ENOSPC || t.errno == OsConstants.EDQUOT)) return true
        if (StorageRules.looksLikeOutOfSpace(t.message)) return true
        t = t.cause
        depth++
    }
    return false
}
