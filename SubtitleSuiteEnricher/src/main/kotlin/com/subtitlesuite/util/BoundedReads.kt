package com.subtitlesuite.util

import java.io.File
import java.io.InputStream

/**
 * Allocation-safe reads for untrusted subtitle/manifest payloads.
 *
 * Every helper stops after `maxBytes` (plus at most one 8 KB chunk), so a
 * hostile or accidental giant response can never allocate unbounded heap on a
 * low-RAM device. Helpers close only streams they opened themselves.
 */
object BoundedReads {
    const val DEFAULT_MAX_BYTES: Int = 4 * 1024 * 1024

    private const val CHUNK = 8 * 1024

    fun readAtMost(input: InputStream, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        val out = java.io.ByteArrayOutputStream(minOf(CHUNK, maxBytes))
        val buf = ByteArray(CHUNK)
        var total = 0
        while (total < maxBytes) {
            val want = minOf(CHUNK, maxBytes - total)
            val n = input.read(buf, 0, want)
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        // Drain one extra chunk only to detect truncation; never buffer it.
        val truncated = total >= maxBytes && input.read() >= 0
        if (truncated) {
            System.err.println("[BoundedReads] payload truncated at $maxBytes bytes")
        }
        return out.toByteArray()
    }

    fun readAtMost(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        return try {
            file.inputStream().use { readAtMost(it, maxBytes) }
        } catch (_: Throwable) {
            null
        }
    }
}
