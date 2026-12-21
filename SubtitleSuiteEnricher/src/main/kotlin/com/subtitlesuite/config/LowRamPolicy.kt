package com.subtitlesuite.config

/**
 * Pure low-RAM policy: decides a device's suggested "lite" mode and maps the
 * lite/strong mode to every tunable the pipeline reads at runtime.
 *
 * Strong profile values MUST mirror the pre-existing production constants so a
 * capable device keeps byte-identical behavior.
 */
object LowRamPolicy {

    data class RuntimeProfile(
        val pollIntervalMs: Long,
        val fastPollIntervalMs: Long,
        val scrapeBudgetMs: Long,
        val maxSubtitleBytes: Int,
        val maxZipEntryBytes: Int,
        val translationWorkers: Int,
        val sceneSemaphore: Int,
        val maxChunkCues: Int,
        val contextWindowSize: Int,
        val hlsMaxSegments: Int,
        val playerBootGuardMs: Long,
        val allowAutoTrackSwitch: Boolean,
        val allowFallbackDiscovery: Boolean,
        val allowCharacterProfiling: Boolean
    )

    private const val MB = 1024 * 1024

    private val STRONG = RuntimeProfile(
        pollIntervalMs = 1000L,
        fastPollIntervalMs = 250L,
        scrapeBudgetMs = 4500L,
        maxSubtitleBytes = 8 * MB,
        maxZipEntryBytes = 16 * MB,
        translationWorkers = 4,
        sceneSemaphore = 3,
        maxChunkCues = 45,
        contextWindowSize = 12,
        hlsMaxSegments = 500,
        playerBootGuardMs = 5000L,
        allowAutoTrackSwitch = true,
        allowFallbackDiscovery = true,
        allowCharacterProfiling = true
    )

    private val LITE = RuntimeProfile(
        pollIntervalMs = 2500L,
        fastPollIntervalMs = 1000L,
        scrapeBudgetMs = 2000L,
        maxSubtitleBytes = 4 * MB,
        maxZipEntryBytes = 8 * MB,
        translationWorkers = 1,
        sceneSemaphore = 1,
        maxChunkCues = 25,
        contextWindowSize = 6,
        hlsMaxSegments = 150,
        playerBootGuardMs = 10000L,
        allowAutoTrackSwitch = false,
        allowFallbackDiscovery = false,
        allowCharacterProfiling = false
    )

    fun profileFor(liteMode: Boolean): RuntimeProfile = if (liteMode) LITE else STRONG

    /**
     * How long AI work must wait after the loadLinks window closes, so the
     * player can finish booting before translation traffic starts.
     */
    fun deferralFor(liteMode: Boolean): Long = profileFor(liteMode).playerBootGuardMs

    /** Fallback discovery is heavy: only when allowed in this profile and by the user. */
    fun shouldRunFallback(liteMode: Boolean, userSwitchEnabled: Boolean): Boolean =
        userSwitchEnabled && profileFor(liteMode).allowFallbackDiscovery

    /**
     * Keys to evict so a session map stays under [max]: cancelled sessions go
     * first, then the oldest entries (iteration order of a LinkedHashMap).
     */
    fun keysToDrop(keysToCancelled: Map<String, Boolean>, max: Int): List<String> {
        val excess = keysToCancelled.size - max
        if (excess <= 0) return emptyList()
        val ordered = keysToCancelled.entries.sortedBy { (_, cancelled) -> if (cancelled) 0 else 1 }
        return ordered.take(excess).map { it.key }
    }

    /**
     * Single decision point for tearing down and rebuilding the media pipeline.
     * A reload during player boot (or against the user's wishes, or too soon
     * after the previous one) is exactly what turns "subtitle arrives" into a
     * black screen on a weak TV.
     */
    fun shouldReloadPlayer(
        nowMs: Long,
        bootGuardUntilMs: Long,
        autoSwitchEnabled: Boolean,
        recentlyReloaded: Boolean
    ): Boolean {
        if (!autoSwitchEnabled) return false
        if (nowMs < bootGuardUntilMs) return false
        if (recentlyReloaded) return false
        return true
    }

    /**
     * Suggests lite mode for genuinely constrained devices: Android's own low-RAM
     * flag, a small memory class, or a small heap ceiling.
     */
    fun shouldSuggestLiteMode(isLowRamDevice: Boolean, memoryClassMb: Int, maxHeapMb: Long): Boolean {
        return isLowRamDevice || memoryClassMb <= 192 || maxHeapMb <= 192L
    }
}
