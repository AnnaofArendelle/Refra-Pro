/*
 * Vendored from imabhinavdev/photo-compressor v1.0.7 (Apache-2.0).
 * Minimal subset required by the Refra Pro compression engine.
 */
package app.photocompressor.storage

/** Free-space checks used by the engine before it starts encoding. */
interface StorageSpace {
    fun availableInternalBytes(): Long
    fun availableSharedBytes(): Long
    fun hasRoomFor(originalBytes: Long): Boolean
}
