package com.subtitlesuite.config

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight breadcrumbs for devices with no usable logcat.
 *
 * Each [mark] appends one line to a small file in the app's private storage and
 * keeps only the newest [MAX_LINES]. Writes are synchronous (so the last line
 * survives a process kill), synchronized, and swallow every error: diagnostics
 * must never break playback.
 */
object SuiteDiagnostics {
    private const val FILE_NAME = "suite_last_stage.txt"
    const val MAX_LINES = 40

    @Volatile private var appContext: Context? = null
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        appContext = try { context.applicationContext ?: context } catch (_: Throwable) { context }
    }

    /** Records a stage. No-op unless diagnostics are enabled and context is known. */
    fun mark(stage: String) {
        if (!SuiteConfig.diagnosticsEnabled) return
        val ctx = appContext ?: return
        synchronized(lock) {
            try {
                val file = File(ctx.filesDir, FILE_NAME)
                val stamp = try { timeFormat.format(Date()) } catch (_: Throwable) { "" }
                val existing = if (file.exists()) {
                    try { file.readLines() } catch (_: Throwable) { emptyList() }
                } else emptyList()
                val updated = trimLines(existing + "$stamp $stage", MAX_LINES)
                file.writeText(updated.joinToString("\n") + "\n")
            } catch (_: Throwable) {}
        }
    }

    /**
     * Records the process RSS at a stage. Reads `/proc/self/status` directly
     * (no context needed) and is a no-op unless diagnostics are enabled.
     * This is the only on-device signal that can see native/large-object
     * growth: Java heap numbers stay small while RSS climbs.
     */
    fun rss(stage: String) {
        if (!SuiteConfig.diagnosticsEnabled) return
        try {
            val status = File("/proc/self/status").readText()
            val rssKb = LowRamPolicy.parseVmRssKb(status) ?: return
            mark(LowRamPolicy.rssLine(stage, rssKb))
        } catch (_: Throwable) {}
    }

    /** Returns the recorded breadcrumbs (newest last), or empty when none. */
    fun read(): List<String> {
        val ctx = appContext ?: return emptyList()
        return try {
            val file = File(ctx.filesDir, FILE_NAME)
            if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Keeps only the newest [max] lines. Pure so it is unit-testable off-device. */
    fun trimLines(lines: List<String>, max: Int): List<String> {
        if (max <= 0) return emptyList()
        return if (lines.size <= max) lines else lines.subList(lines.size - max, lines.size)
    }

    /**
     * Records the system-wide memory state (avail/low/threshold). Java heap
     * numbers cannot show native codec memory, so this is the only evidence
     * that distinguishes "device out of memory" from "app bug".
     */
    fun memory(am: android.app.ActivityManager?) {
        try {
            if (am == null) return
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            mark(
                com.subtitlesuite.config.LowRamPolicy.memoryLine(
                    availMb = info.availMem / (1024L * 1024L),
                    lowMemory = info.lowMemory,
                    thresholdMb = info.threshold / (1024L * 1024L)
                )
            )
        } catch (_: Throwable) {}
    }
}
