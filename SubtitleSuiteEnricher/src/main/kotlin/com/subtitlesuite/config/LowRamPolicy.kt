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
     * Suggests lite mode for genuinely constrained devices: Android's own low-RAM
     * flag, a small memory class, or a small heap ceiling.
     */
    fun shouldSuggestLiteMode(isLowRamDevice: Boolean, memoryClassMb: Int, maxHeapMb: Long): Boolean {
        return isLowRamDevice || memoryClassMb <= 192 || maxHeapMb <= 192L
    }
}
