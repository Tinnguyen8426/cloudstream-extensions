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

    /** Configured chunk size, capped by the active profile (never raised). */
    fun effectiveChunkCues(configured: Int, liteMode: Boolean = false): Int =
        minOf(configured, profileFor(liteMode).maxChunkCues)

    /** Configured context window, capped by the active profile (never raised). */
    fun effectiveContextWindow(configured: Int, liteMode: Boolean = false): Int =
        minOf(configured, profileFor(liteMode).contextWindowSize)

    /**
     * A deferred runnable may only act if the media generation it was scheduled
     * for is still current and auto-switch is still on.
     */
    fun shouldRunDeferred(capturedGeneration: Long, currentGeneration: Long, autoSwitchEnabled: Boolean): Boolean =
        autoSwitchEnabled && capturedGeneration == currentGeneration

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
        val cancelled = keysToCancelled.entries.filter { it.value }.map { it.key }
        // Live sessions are never evicted; the map may stay above max until they end.
        return cancelled.take(excess)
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

    /**
     * Minimum gap between HUD UI updates: 0 on strong devices (every update),
     * 1 s in lite mode so chunk-by-chunk progress cannot flood the main thread
     * while the player boots.
     */
    fun hudUpdateIntervalMs(liteMode: Boolean): Long = if (liteMode) 1000L else 0L

    /**
     * Stage prefixes recorded across the scrape chain so a TV report localizes
     * a missing subtitle to one source and one failure kind.
     */
    fun scrapeStageOrder(): List<String> = listOf(
        "anime47:",
        "anime47:no-token",
        "anime47:http-",
        "anime47:parse-fail",
        "anime47:watch-empty",
        "anime47:cancelled",
        "kitsun:",
        "stremio:",
        "src:timeout",
        "src:fail"
    )

    /**
     * An auto-mode session with nothing accepted and no translation running has
     * no work left: on lite devices it is cancelled at handoff instead of
     * holding its scope, gate coroutine and server registration through the
     * boot window. Manual mode is left alone (the user may still press Dịch).
     */
    fun shouldCancelIdleSession(liteMode: Boolean, manualMode: Boolean, acceptedCandidates: Int, translationActive: Boolean): Boolean =
        liteMode && !manualMode && acceptedCandidates == 0 && !translationActive

    /**
     * The loopback AI subtitle server only earns its threads when a translation
     * can actually start: AI enabled and a key or a custom local endpoint.
     */
    fun shouldStartLocalServer(aiEnabled: Boolean, hasApiKey: Boolean, hasCustomUrl: Boolean): Boolean =
        aiEnabled && (hasApiKey || hasCustomUrl)

    /**
     * The `[AI] <lang>` track is announced before the translation exists, so it
     * may only be announced when a translation can actually be produced now or
     * is already cached. Without a key/endpoint the track would sit in the
     * player list forever empty and every tap would wait for a timeout.
     */
    fun mayPreAnnounceAiTrack(
        aiEnabled: Boolean,
        hasApiKey: Boolean,
        hasCustomUrl: Boolean,
        hasCachedTranslation: Boolean
    ): Boolean = aiEnabled &&
        (hasCachedTranslation ||
            shouldStartLocalServer(aiEnabled = aiEnabled, hasApiKey = hasApiKey, hasCustomUrl = hasCustomUrl))

    /** Worker threads for the loopback server: full pool on strong, small on lite. */
    fun localServerWorkerThreads(liteMode: Boolean): Int = if (liteMode) 2 else 8

    /** One diagnostics line for the system memory state at a stage. */
    fun memoryLine(availMb: Long, lowMemory: Boolean, thresholdMb: Long): String =
        "mem:avail=$availMb MB low=$lowMemory threshold=$thresholdMb MB"

    /** One diagnostics line for an `onTrimMemory` level. */
    fun trimLine(level: Int): String = "trim:$level"

    /**
     * Reads VmRSS (resident set, whole process) from a `/proc/<pid>/status`
     * dump. Java heap numbers cannot see native growth, so per-stage RSS marks
     * are the only on-device evidence of where memory explodes.
     */
    fun parseVmRssKb(statusText: String): Long? {
        val line = statusText.lineSequence().firstOrNull { it.startsWith("VmRSS:") } ?: return null
        return line.removePrefix("VmRSS:").trim().substringBefore(" ").trim().toLongOrNull()
    }

    /** One diagnostics line for the process RSS at a stage. */
    fun rssLine(stage: String, rssKb: Long): String = "$stage rss=${rssKb / 1024} MB"

    /**
     * Whether a track may be preferred (and the player reloaded to pick it)
     * right now. Lite devices never rebuild the player while it is still
     * booting - that rebuild is the biggest allocation spike inside the
     * no-stack-trace crash window; the track is still added to the list and can
     * be selected later. Strong devices keep the old behavior.
     */
    fun mayPreferTrackDuringBoot(liteMode: Boolean, bootGuardActive: Boolean): Boolean =
        !(liteMode && bootGuardActive)

    /** Kitsunekko keeps scraped folder HTML in RAM; lite devices keep fewer pages. */
    fun kitsunekkoFolderCacheSize(liteMode: Boolean): Int = if (liteMode) 6 else 16

    /**
     * Hard cap for the Kitsunekko root directory page. The real page is
     * ~619 KB; anything far beyond that is an error page or a redirect loop
     * and must never be loaded whole into RAM on a low-memory device.
     */
    const val KITSUNEKKO_ROOT_MAX_BYTES: Int = 4 * 1024 * 1024

    /** Hard cap for the parsed root folder list (in memory and in the JSON cache). */
    const val KITSUNEKKO_ROOT_MAX_FOLDERS: Int = 3000

    /** Divisor applied to in-memory source caches in lite mode (1 = unchanged). */
    fun sourceCacheScale(liteMode: Boolean): Int = if (liteMode) 3 else 1

    /**
     * Capacity of an in-memory source cache: [base] entries on strong devices,
     * divided by [sourceCacheScale] in lite mode but never below 8 (a smaller
     * cache than that would just thrash and re-hit the network).
     */
    fun cacheEntries(base: Int, liteMode: Boolean): Int {
        val scale = sourceCacheScale(liteMode)
        if (scale <= 1) return base
        return (base / scale).coerceAtLeast(8)
    }

    /**
     * Hard timeout for one subtitle source. Each source may use at most the
     * whole scrape budget; the outer join in loadLinks still caps the total, so a
     * hung network call can never outlive the budget (observed: 11.7 s against a
     * 4.5 s budget).
     *
     * In lite mode the budget (2 s) is shorter than one Anime47 HTTP call
     * (10 s), which killed slow-but-healthy scrapes (`src:timeout anime47` and
     * the block still finishing afterwards). One source always gets at least a
     * full 6 s window, never less than the configured budget.
     */
    fun sourceTimeoutMs(scrapeBudgetMs: Long, liteMode: Boolean): Long {
        val budget = scrapeBudgetMs.coerceAtLeast(0L)
        return if (liteMode) maxOf(budget, 6000L) else budget
    }

    /**
     * How long loadLinks may wait for its sources before handing off. The
     * per-source window above is only useful if the join honors it: with all
     * sources enabled on lite the join used to expire after the 2 s budget and
     * cancel every source mid-flight (zero tracks delivered, v8 TV run), so
     * the join always covers at least one full source window.
     */
    fun scrapeJoinBudgetMs(scrapeBudgetMs: Long, liteMode: Boolean, sourceCount: Int): Long {
        val budget = scrapeBudgetMs.coerceAtLeast(0L)
        if (sourceCount <= 0) return budget
        return maxOf(budget, sourceTimeoutMs(scrapeBudgetMs, liteMode))
    }

    /**
     * What the deferred-emission drain may do when it finally runs on the main
     * thread: deliver ("drain"), wait out an extended boot guard ("repost"), or
     * discard because the media changed under it ("drop").
     *
     * The token identifies one video (one loadLinks call), not the player boot
     * phase: it does not change at handoff, so tracks queued while the sources
     * were still scraping survive into the player for the same video.
     */
    fun deferDecision(bootGuardActive: Boolean, queuedToken: Long, currentToken: Long): String {
        if (queuedToken != currentToken) return "drop"
        if (bootGuardActive) return "repost"
        return "drain"
    }

    /**
     * Whether the manual-translation-button poller may run a tick. Strong devices
     * keep the old always-on cadence; lite devices wait until the player has
     * finished booting and is actually active, so no fragment scan / view touch
     * competes with the player's own startup.
     */
    fun shouldPollManualButton(liteMode: Boolean, bootGuardActive: Boolean, playerActive: Boolean): Boolean {
        if (!liteMode) return true
        return !bootGuardActive && playerActive
    }

    /**
     * Whether the poller tick needs the (main-thread) player UI scan at all.
     * On lite devices nothing can be on screen without an AI session or the
     * manual button, and during the player boot guard nothing at all may walk
     * the fragment tree - that window is where the TV dies. Strong devices
     * keep the old cadence.
     */
    fun pollNeedsUiScan(liteMode: Boolean, sessionActive: Boolean, manualButtonVisible: Boolean, bootGuardActive: Boolean): Boolean {
        if (!liteMode) return true
        if (bootGuardActive) return false
        return sessionActive || manualButtonVisible
    }

    /**
     * Subtitle emissions are held back while the player boots: each emitted track
     * makes CloudStream post LiveData into its synchronized player state, and can
     * trigger its own reloadPlayer while the first decode is still starting.
     */
    fun shouldDeferEmission(bootGuardActive: Boolean, switchEnabled: Boolean): Boolean =
        switchEnabled && bootGuardActive

    /**
     * Post-boot watchdog verdict. "wait" means the boot guard has not elapsed
     * yet; "player:alive"/"player:silent" are recorded once and end the watch,
     * telling a crash log whether the player itself stayed dead or the whole
     * process did.
     */
    fun watchdogVerdict(bootGuardActive: Boolean, playerActive: Boolean, reloadRequested: Boolean): String {
        if (bootGuardActive) return "wait"
        if (playerActive) return "player:alive"
        if (reloadRequested) return "player:silent"
        return "idle"
    }

    /**
     * Ordered diagnostic stages between loadLinks handoff and the actual player
     * reload. The breadcrumb trail records each stage as it happens, so a crash
     * inside a stage is visible as "last stage = the one before it".
     */
    fun decodeStageOrder(): List<String> = listOf(
        "handoff",
        "handoff:done",
        "gate:open",
        "drain:run",
        "drain:drop",
        "emit:track",
        "prefer:start",
        "prefer:add",
        "prefer:reload",
        "player:reload"
    )

    /** Observation marks that may happen after the last action stage. */
    fun decodeObservationStages(): List<String> = listOf("player:seen")
}
