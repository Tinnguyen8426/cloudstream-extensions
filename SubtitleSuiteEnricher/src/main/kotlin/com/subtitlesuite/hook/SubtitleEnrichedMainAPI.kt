package com.subtitlesuite.hook

import android.util.Log
import com.anime47.enricher.Anime47Scraper
import com.kitsunekko.enricher.KitsunekkoScraper
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.hook.MediaContextManager
import com.lagradost.cloudstream3.subtitles.ai.ui.PlayerSubtitleBridge
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.stremio.subenricher.StremioSubScraper
import com.subtitlesuite.source.MediaDescriptor
import com.subtitlesuite.source.UnifiedMediaResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single decorator applied to every external CloudStream provider.
 * Runs Anime47, Kitsunekko and Stremio subtitle sources in parallel within one shared
 * time budget, dedupes emitted tracks, and feeds every track to the AI translator session.
 */
open class SubtitleEnrichedMainAPI(var baseApi: MainAPI) : MainAPI() {

    companion object {
        private const val TAG = "SubtitleEnrichedMainAPI"
        const val SCRAPE_BUDGET_MS = 4500L
        private const val MAX_DEFERRED_TRACKS = 6

        /** Active scrape budget: full value on strong devices, lite value in lite mode. */
        fun scrapeBudgetMs(): Long = com.subtitlesuite.config.LowRamPolicy
            .profileFor(com.subtitlesuite.config.SuiteConfig.liteModeEnabled)
            .scrapeBudgetMs
    }

    override var name: String
        get() = if (baseApi === this) "SubtitleEnrichedMainAPI" else baseApi.name
        set(value) { if (baseApi !== this) baseApi.name = value }

    override var mainUrl: String
        get() = if (baseApi === this) "" else baseApi.mainUrl
        set(value) { if (baseApi !== this) baseApi.mainUrl = value }

    override var lang: String
        get() = if (baseApi === this) "en" else baseApi.lang
        set(value) { if (baseApi !== this) baseApi.lang = value }

    override var storedCredentials: String?
        get() = if (baseApi === this) null else baseApi.storedCredentials
        set(value) { if (baseApi !== this) baseApi.storedCredentials = value }

    override var canBeOverridden: Boolean
        get() = if (baseApi === this) true else baseApi.canBeOverridden
        set(value) { if (baseApi !== this) baseApi.canBeOverridden = value }

    override var sequentialMainPage: Boolean
        get() = if (baseApi === this) false else baseApi.sequentialMainPage
        set(value) { if (baseApi !== this) baseApi.sequentialMainPage = value }

    override var sequentialMainPageDelay: Long
        get() = if (baseApi === this) 0L else baseApi.sequentialMainPageDelay
        set(value) { if (baseApi !== this) baseApi.sequentialMainPageDelay = value }

    override var sequentialMainPageScrollDelay: Long
        get() = if (baseApi === this) 0L else baseApi.sequentialMainPageScrollDelay
        set(value) { if (baseApi !== this) baseApi.sequentialMainPageScrollDelay = value }

    override val hasMainPage: Boolean get() = baseApi.hasMainPage
    override val hasQuickSearch: Boolean get() = baseApi.hasQuickSearch
    override val supportedTypes: Set<TvType> get() = baseApi.supportedTypes
    override val vpnStatus: VPNStatus get() = baseApi.vpnStatus
    override val providerType: ProviderType get() = baseApi.providerType
    override val instantLinkLoading: Boolean get() = baseApi.instantLinkLoading
    override val hasChromecastSupport: Boolean get() = baseApi.hasChromecastSupport
    override val hasDownloadSupport: Boolean get() = baseApi.hasDownloadSupport
    override val usesWebView: Boolean get() = baseApi.usesWebView
    override val supportedSyncNames: Set<SyncIdName> get() = baseApi.supportedSyncNames
    override val mainPage: List<MainPageData> get() = baseApi.mainPage
    override val loadLinksTimeoutMs: Long? get() = baseApi.loadLinksTimeoutMs
    override val getMainPageTimeoutMs: Long? get() = baseApi.getMainPageTimeoutMs
    override val searchTimeoutMs: Long? get() = baseApi.searchTimeoutMs
    override val quickSearchTimeoutMs: Long? get() = baseApi.quickSearchTimeoutMs
    override val loadTimeoutMs: Long? get() = baseApi.loadTimeoutMs

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return try {
            baseApi.getMainPage(page, request)
        } catch (t: Throwable) {
            logE(TAG, "getMainPage failed for '${baseApi.name}' (section='${request.name}'): ${t.message}", t)
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return try {
            baseApi.search(query)
        } catch (t: Throwable) {
            logE(TAG, "search failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        return try {
            baseApi.search(query, page)
        } catch (t: Throwable) {
            logE(TAG, "search(page=$page) failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        return try {
            baseApi.quickSearch(query)
        } catch (t: Throwable) {
            logE(TAG, "quickSearch failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val res = baseApi.load(url)
            if (res != null) {
                try { MediaContextManager.setContext(res) } catch (_: Throwable) {}
                try { MediaInfoStore.recordLoad(res) } catch (_: Throwable) {}
            }
            res
        } catch (t: Throwable) {
            logE(TAG, "load failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun extractorVerifierJob(extractorData: String?) {
        try {
            baseApi.extractorVerifierJob(extractorData)
        } catch (t: Throwable) {
            logE(TAG, "extractorVerifierJob failed for '${baseApi.name}': ${t.message}", t)
        }
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        return try {
            baseApi.getVideoInterceptor(extractorLink)
        } catch (t: Throwable) {
            logE(TAG, "getVideoInterceptor failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun getLoadUrl(name: SyncIdName, id: String): String? {
        return try {
            baseApi.getLoadUrl(name, id)
        } catch (t: Throwable) {
            logE(TAG, "getLoadUrl failed for '${baseApi.name}': ${t.message}", t)
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val startNanos = System.nanoTime()
        val providerName = baseApi.name
        com.subtitlesuite.config.SuiteDiagnostics.mark("loadLinks:start $providerName")
        val emittedUrls = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val loadToken = try { PlayerSubtitleBridge.beginLoadLinks() } catch (_: Throwable) { 0L }

        val gatedRawCallback = gatedSubtitleCallback(loadToken, subtitleCallback)

        val ai = if (TranslatorConfig.isEnabled) {
            try {
                AISubtitleInterceptor.create(
                    providerName = providerName,
                    mediaPayload = data,
                    playerSubtitleCallback = gatedRawCallback,
                    context = TranslatorConfig.appContext,
                    mediaContext = MediaContextManager.currentContext
                )
            } catch (t: Throwable) {
                logW(TAG, "AI interceptor init failed: ${t.message}")
                null
            }
        } else null

        val emitSubtitle: (SubtitleFile) -> Unit = { sf ->
            val key = sf.url.trim()
            if (key.isEmpty() || emittedUrls.add(key)) {
                if (ai != null) {
                    ai.intercept(sf)
                } else {
                    try {
                        gatedRawCallback(sf)
                    } catch (t: Throwable) {
                        logW(TAG, "subtitleCallback threw: ${t.message}")
                    }
                }
            }
        }

        val sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sourceJobs = ConcurrentHashMap.newKeySet<Job>()
        val sourcesStarted = ConcurrentHashMap<String, AtomicBoolean>()

        fun startSource(sourceName: String, block: suspend () -> List<SubtitleFile>) {
            val flag = sourcesStarted.computeIfAbsent(sourceName) { AtomicBoolean(false) }
            if (!flag.compareAndSet(false, true)) return
            val job = sourceScope.launch {
                try {
                    val timeoutMs = com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(
                        scrapeBudgetMs(),
                        com.subtitlesuite.config.SuiteConfig.liteModeEnabled
                    )
                    val tracks = withTimeoutOrNull(timeoutMs) { block() } ?: run {
                        com.subtitlesuite.config.SuiteDiagnostics.mark("src:timeout $sourceName")
                        logW(TAG, "Source '$sourceName' timed out after ${timeoutMs}ms for '$providerName'")
                        emptyList()
                    }
                    com.subtitlesuite.config.SuiteDiagnostics.mark("src:done $sourceName n=${tracks.size}")
                    for (track in tracks) {
                        emitSubtitle(track)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    com.subtitlesuite.config.SuiteDiagnostics.mark("src:fail $sourceName ${t.javaClass.simpleName}")
                    logW(TAG, "Source '$sourceName' failed for '$providerName': ${t.message}")
                }
            }
            sourceJobs.add(job)
        }

        fun startSourcesFor(desc: MediaDescriptor) {
            if (desc.title.isBlank()) return
            val titles = buildList {
                add(desc.title)
                addAll(desc.altTitles)
            }.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (titles.isEmpty()) return
            val episode = desc.episode ?: 1
            val season = desc.season ?: 1

            if (enabledSourceNames().contains("anime47")) startSource("anime47") {
                val tracks = Anime47Scraper.fetchSubtitlesForMedia(
                    rawTitle = desc.title,
                    targetEpisodeNum = desc.episode,
                    alternativeTitles = desc.altTitles
                )
                com.subtitlesuite.config.SuiteDiagnostics.mark("anime47:${tracks.size} tracks")
                tracks.map { track ->
                    SubtitleFile(lang = track.label, url = track.url).apply {
                        headers = com.anime47.enricher.Anime47Auth.subtitleHeaders()
                    }
                }
            }

            if (enabledSourceNames().contains("kitsunekko")) startSource("kitsunekko") {
                val ctx = TranslatorConfig.appContext ?: return@startSource emptyList()
                KitsunekkoScraper.fetchSubtitles(
                    titles = titles,
                    targetEpisode = episode,
                    context = ctx
                ).also { tracks -> com.subtitlesuite.config.SuiteDiagnostics.mark("kitsun:${tracks.size}") }
            }

            if (enabledSourceNames().contains("stremio")) startSource("stremio") {
                StremioSubScraper.fetchSubtitles(
                    title = desc.title,
                    episode = episode,
                    season = season,
                    year = desc.year,
                    alternativeTitles = desc.altTitles
                ).map { track -> SubtitleFile(lang = track.lang, url = track.url) }
                    .also { tracks -> com.subtitlesuite.config.SuiteDiagnostics.mark("stremio:${tracks.size}") }
            }
        }

        fun resolveInitialDescriptor(): MediaDescriptor? {
            val cached = MediaInfoStore.findForData(data)
            if (cached != null) {
                return MediaDescriptor(
                    title = cached.title,
                    altTitles = cached.altTitles,
                    episode = cached.episodeNum ?: parseEpisodeFromText(data),
                    season = cached.seasonNum,
                    year = cached.year
                )
            }
            UnifiedMediaResolver.parseText(data)?.let { return it }
            val latest = MediaInfoStore.latest() ?: return null
            return MediaDescriptor(
                title = latest.title,
                altTitles = latest.altTitles,
                episode = parseEpisodeFromText(data) ?: latest.episodeNum,
                season = latest.seasonNum,
                year = latest.year
            )
        }

        resolveInitialDescriptor()?.let { startSourcesFor(it) }
        com.subtitlesuite.config.SuiteDiagnostics.mark("sources:start")

        val wrappedVideoCallback: (ExtractorLink) -> Unit = { link ->
            try {
                callback(link)
            } catch (t: Throwable) {
                logW(TAG, "video callback threw: ${t.message}")
            }
            try { ai?.recordExtractorLink(link) } catch (_: Throwable) {}
            try {
                val fromLink = UnifiedMediaResolver.parseLink(link)
                if (fromLink != null) {
                    val cached = MediaInfoStore.findForData(data)
                    val merged = if (cached == null) {
                        fromLink
                    } else {
                        val alts = buildList {
                            if (!fromLink.title.equals(cached.title, ignoreCase = true)) add(fromLink.title)
                            addAll(cached.altTitles)
                            addAll(fromLink.altTitles)
                        }.filter { it.isNotBlank() }.distinct()
                        MediaDescriptor(
                            title = cached.title.ifBlank { fromLink.title },
                            altTitles = alts,
                            episode = fromLink.episode ?: cached.episodeNum,
                            season = fromLink.season ?: cached.seasonNum,
                            year = fromLink.year ?: cached.year
                        )
                    }
                    startSourcesFor(merged)
                }
            } catch (t: Throwable) {
                logW(TAG, "Link media parse failed: ${t.message}")
            }
        }

        try { ai?.attachManualButtonIfManual() } catch (_: Throwable) {}

        val baseResult = try {
            if (ai != null) try { ai.beginLoadLinksWindow() } catch (_: Throwable) {}
            baseApi.loadLinks(data, isCasting, emitSubtitle, wrappedVideoCallback)
        } catch (e: CancellationException) {
            if (ai != null) try { ai.endLoadLinksWindow() } catch (_: Throwable) {}
            try { sourceScope.cancel() } catch (_: Throwable) {}
            throw e
        } catch (t: Throwable) {
            logE(TAG, "Inner provider crashed during loadLinks for '$providerName': ${t.message}", t)
            try { ai?.cancel() } catch (_: Throwable) {}
            try { sourceScope.cancel() } catch (_: Throwable) {}
            return@withContext false
        }

        if (ai != null) {
            try { ai.onBaseFinished(baseResult) } catch (t: Throwable) {
                logW(TAG, "AI post-base hook failed: ${t.message}")
            }
        }

        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        val remainingMs = (
            com.subtitlesuite.config.LowRamPolicy.scrapeJoinBudgetMs(
                scrapeBudgetMs(),
                com.subtitlesuite.config.SuiteConfig.liteModeEnabled,
                sourceJobs.size
            ) - elapsedMs
        ).coerceAtLeast(0L)
        if (sourceJobs.isNotEmpty() && remainingMs > 0) {
            withTimeoutOrNull(remainingMs) {
                for (job in sourceJobs) {
                    try { job.join() } catch (_: Throwable) {}
                }
            }
        }
        for (job in sourceJobs) {
            if (job.isActive) try { job.cancel() } catch (_: Throwable) {}
        }
        try { sourceScope.cancel() } catch (_: Throwable) {}
        com.subtitlesuite.config.SuiteDiagnostics.mark("sources:done elapsed=${(System.nanoTime() - startNanos) / 1_000_000}ms")

        if (ai != null) {
            try { ai.endLoadLinksWindow() } catch (_: Throwable) {}
            try {
                val (season, episode) = MediaContextManager.resolveEpisode(data)
                ai.onSourcesSettled(season, episode)
            } catch (t: Throwable) {
                logW(TAG, "AI post-sources hook failed: ${t.message}")
            }
        }

        // The player is about to be created: no reloads until it has booted.
        com.subtitlesuite.config.SuiteDiagnostics.mark("handoff")
        try {
            val idleSession = ai != null && com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(
                liteMode = com.subtitlesuite.config.SuiteConfig.liteModeEnabled,
                manualMode = ai.isManualMode,
                acceptedCandidates = ai.acceptedCandidateCount,
                translationActive = ai.translationActive
            )
            if (idleSession) {
                com.subtitlesuite.config.SuiteDiagnostics.mark("session:idle-cancel")
                ai.cancel()
            }
        } catch (_: Throwable) {}
        try {
            com.subtitlesuite.config.SuiteDiagnostics.memory(
                TranslatorConfig.appContext?.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            )
        } catch (_: Throwable) {}
        try { PlayerSubtitleBridge.markNewMediaGeneration() } catch (_: Throwable) {}
        try {
            PlayerSubtitleBridge.markPlayerBootWindow(
                com.subtitlesuite.config.LowRamPolicy
                    .profileFor(com.subtitlesuite.config.SuiteConfig.liteModeEnabled)
                    .playerBootGuardMs
            )
        } catch (_: Throwable) {}
        com.subtitlesuite.config.SuiteDiagnostics.mark("handoff:done")

        baseResult
    }

    /**
     * Holds subtitle emissions back while the player boots, then drains them once
     * on the main thread. CloudStream turns every emitted track into LiveData
     * posts into its synchronized player state, and may call its own reloadPlayer
     * while the first decode is starting, so emitting during boot is the riskiest
     * action of the whole handoff window.
     */
    private fun gatedSubtitleCallback(loadToken: Long, raw: (SubtitleFile) -> Unit): (SubtitleFile) -> Unit {
        val queue = com.subtitlesuite.util.BoundedTrackQueue(MAX_DEFERRED_TRACKS)
        val drainScheduled = AtomicBoolean(false)

        lateinit var scheduleDrain: () -> Unit
        scheduleDrain = {
            if (drainScheduled.compareAndSet(false, true)) {
                val delayMs = PlayerSubtitleBridge.bootGuardRemainingMs() + 700L
                try {
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        drainScheduled.set(false)
                        val action = com.subtitlesuite.config.LowRamPolicy.deferDecision(
                            bootGuardActive = PlayerSubtitleBridge.bootGuardActive(),
                            queuedToken = loadToken,
                            currentToken = PlayerSubtitleBridge.currentLoadLinksToken()
                        )
                        when (action) {
                            "repost" -> scheduleDrain()
                            "drop" -> {
                                com.subtitlesuite.config.SuiteDiagnostics.mark("drain:drop")
                                queue.drain() // discard: belongs to a finished video
                            }
                            else -> {
                                val drained = queue.drain()
                                com.subtitlesuite.config.SuiteDiagnostics.mark("drain:run n=${drained.size}")
                                for (track in drained) {
                                    try { raw(track) } catch (_: Throwable) {}
                                }
                            }
                        }
                    }, delayMs.coerceAtLeast(700L))
                } catch (_: Throwable) {
                    drainScheduled.set(false)
                }
            }
        }

        return { sf ->
            val defer = com.subtitlesuite.config.LowRamPolicy.shouldDeferEmission(
                bootGuardActive = PlayerSubtitleBridge.bootGuardActive(),
                switchEnabled = com.subtitlesuite.config.SuiteConfig.deferSubtitleEmissionEnabled
            )
            if (!defer) {
                raw(sf)
            } else {
                queue.offer(sf)
                scheduleDrain()
            }
        }
    }

    /**
     * Subtitle sources allowed by the user's switches, in launch order.
     * Empty means no scraper may run at all.
     */
    fun enabledSourceNames(): List<String> {
        val out = mutableListOf<String>()
        if (com.subtitlesuite.config.SuiteConfig.anime47SubtitlesEnabled) out.add("anime47")
        if (com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled) out.add("kitsunekko")
        if (com.subtitlesuite.config.SuiteConfig.stremioEnabled) out.add("stremio")
        return out
    }

    private fun parseEpisodeFromText(data: String): Int? {        return try {
            Regex("""(?::|/|ep|episode|\b)(\d{1,4})\b""", RegexOption.IGNORE_CASE)
                .findAll(data)
                .lastOrNull()
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun logI(tag: String, msg: String) {
        try { Log.i(tag, msg) } catch (_: Throwable) { println("[$tag] [INFO] $msg") }
    }

    private fun logW(tag: String, msg: String) {
        try { Log.w(tag, msg) } catch (_: Throwable) { System.err.println("[$tag] [WARN] $msg") }
    }

    private fun logE(tag: String, msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
        } catch (_: Throwable) {
            System.err.println("[$tag] [ERROR] $msg")
            tr?.printStackTrace(System.err)
        }
    }
}
