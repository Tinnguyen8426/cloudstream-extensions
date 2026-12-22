package com.subtitlesuite.config

import android.content.Context
import com.subtitlesuite.util.BoundedReads
import java.io.File

/**
 * Surfaces CloudStream's own crash record to the on-device diagnostics viewer.
 *
 * CloudStream installs an uncaught-exception handler that writes the last stack
 * trace to `filesDir/last_error` and keeps it in `MainActivity.lastError` for the
 * safe-mode dialog. That record is the only stack trace a TV without logcat can
 * produce, so it is read here (bounded, never throwing) and shown next to the
 * suite breadcrumbs.
 */
object CrashEvidence {
    private const val MAX_READ_BYTES = 1024 * 1024

    fun errorFile(filesDir: File): File = File(filesDir, "last_error")

    /** First line kept, blanks dropped, at most [maxLines] lines. */
    fun summarize(text: String?, maxLines: Int = 12): List<String> {
        if (text.isNullOrBlank() || maxLines <= 0) return emptyList()
        val lines = text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return emptyList()
        return listOf(lines.first()) + lines.drop(1).take(maxLines - 1)
    }

    /**
     * Reads `MainActivity.lastError` (kept in memory for the safe-mode dialog).
     * Reflective and fully guarded: any CloudStream rename degrades to null.
     */
    fun readInMemory(): String? = try {
        val cls = Class.forName("com.lagradost.cloudstream3.MainActivity")
        val getter = cls.getDeclaredMethod("access\$getLastError\$cp")
        getter.isAccessible = true
        getter.invoke(null) as? String
    } catch (_: Throwable) {
        null
    }

    /** Reads `filesDir/last_error` written by CloudStream's exception handler. */
    fun readFromDisk(ctx: Context): String? = try {
        val f = errorFile(ctx.filesDir)
        if (!f.exists() || !f.isFile) null
        else BoundedReads.readAtMost(f, MAX_READ_BYTES)?.toString(Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    /**
     * Explains an absent crash record instead of showing nothing: a process
     * killed by the low-memory killer or a native codec crash writes no
     * `last_error`, so "no record" is itself evidence, not an empty field.
     */
    fun explainMissing(text: String?): String {
        if (text.isNullOrBlank()) {
            return "không có (process bị kill hoặc crash native - không phải exception Java)"
        }
        return summarize(text).joinToString("\n")
    }

    /** One line of runtime facts that separate OOM, lite mode and boot state. */
    fun runtimeSummary(
        maxHeapMb: Long,
        usedHeapMb: Long,
        liteMode: Boolean,
        diagnosticsEnabled: Boolean,
        bootGuardActive: Boolean
    ): String = "heap=$usedHeapMb/$maxHeapMb MB lite=$liteMode diag=$diagnosticsEnabled bootGuard=$bootGuardActive"
}
