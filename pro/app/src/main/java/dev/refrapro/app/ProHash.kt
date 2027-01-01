/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal fun sha256Hex(input: InputStream, onChunk: ((Long) -> Unit)? = null): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
        total += read
        onChunk?.invoke(total)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } to total
}

internal fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it).first }
