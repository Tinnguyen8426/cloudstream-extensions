package com.stremio.subenricher

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import com.lagradost.nicehttp.NiceResponse

// =========================================================================
// Network Response Lifecycle Extensions
// =========================================================================

internal inline fun <R> NiceResponse.use(block: (NiceResponse) -> R): R {
    val raw = this.okhttpResponse
    return try {
        block(this)
    } finally {
        try {
            raw.close()
        } catch (_: Throwable) {}
    }
}

internal fun NiceResponse.safeText(): String? {
    return try {
        this.text
    } catch (_: LinkageError) {
        try {
            this.okhttpResponse.body?.string()
        } catch (_: Throwable) {
            null
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * Core asynchronous subtitle scraping engine for Stremio ecosystems.
 * Queries Kitsu, Cinemeta, OpenSubtitles v3, and custom Stremio subtitle addons with
 * thread-safe dual LRU memory caching (32 subtitles, 24 IDs) and 34-language normalization.
 */
object StremioSubScraper {

    private const val TAG = "StremioSubScraper"

    private const val KITSU_BASE = "https://anime-kitsu.strem.fun"
    private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
    private const val OPENSUBTITLES_BASE = "https://opensubtitles-v3.strem.io"
    private const val SUSENSE_BASE = "https://subsense.nepiraw.com"
    private const val SUSENSE_INSTANCE = "csstream1" // 8 ký tự [a-z0-9] theo pattern /^[a-z0-9]{8}-(.+)$/

    // The legacy search catalog endpoint was removed upstream (HTTP 404); these still support search=.
    val KITSU_SEARCH_CATALOGS = listOf("kitsu-anime-trending", "kitsu-anime-popular")

    fun kitsuCatalogSearchUrl(catalogId: String, title: String): String =
        "$KITSU_BASE/catalog/anime/$catalogId/search=${URLEncoder.encode(title, "UTF-8")}.json"

    // Configuration properties managed by StremioSubPlugin & StremioConfig
    @Volatile var activeLanguageFilter: String = LanguageFilterMode.VI_EN
    @Volatile var customLanguageCodes: Set<String> = emptySet()
    @Volatile var customAddonUrls: List<String> = emptyList()
    @Volatile var isKitsuEnabled: Boolean = true
    @Volatile var isOpenSubtitlesEnabled: Boolean = true
    @Volatile var isSubSenseEnabled: Boolean = true

    // =========================================================================
    // 1. Thread-Safe Dual LRU Memory Caches (32 Subtitles, 24 IDs)
    // =========================================================================

    private class LruCache<K, V>(private val maxEntries: Int) :
        LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }

    val resultCache = Collections.synchronizedMap(LruCache<String, List<StremioSubtitleTrack>>(com.subtitlesuite.config.LowRamPolicy.cacheEntries(32, com.subtitlesuite.config.SuiteConfig.liteModeEnabled)))
    val kitsuIdCache = Collections.synchronizedMap(LruCache<String, String>(com.subtitlesuite.config.LowRamPolicy.cacheEntries(24, com.subtitlesuite.config.SuiteConfig.liteModeEnabled)))
    val imdbIdCache = Collections.synchronizedMap(LruCache<String, String>(com.subtitlesuite.config.LowRamPolicy.cacheEntries(24, com.subtitlesuite.config.SuiteConfig.liteModeEnabled)))

    fun clearCache() {
        resultCache.clear()
        kitsuIdCache.clear()
        imdbIdCache.clear()
        Log.i(TAG, "Cleared all in-memory LRU caches.")
    }

    fun clearCaches() = clearCache()

    fun getCacheStats(): String =
        "Subtitles Cache: ${resultCache.size}/32, Kitsu IDs: ${kitsuIdCache.size}/24, IMDb IDs: ${imdbIdCache.size}/24"

    // =========================================================================
    // 2. Network Client with Exponential Backoff & Fast 404 Abort
    // =========================================================================

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "application/json, text/plain, */*"
    )

    suspend fun getWithRetry(url: String, attempts: Int = 3, timeoutSec: Long = 8): String? {
        var lastException: Throwable? = null
        for (attempt in 1..attempts) {
            var shouldRetry = false
            try {
                val result = app.get(
                    url = url,
                    headers = defaultHeaders,
                    timeout = timeoutSec
                ).use { response ->
                    if (response.isSuccessful) {
                        return response.safeText()
                    }
                    val code = response.code
                    if (code == 404) {
                        // Fast fail: 404 Not Found indicates endpoint or resource does not exist
                        return null
                    }
                    if (code in 500..599 || code == 429) {
                        Log.w(TAG, "HTTP $code on attempt $attempt for: $url")
                        shouldRetry = true
                        null
                    } else {
                        return null
                    }
                }
                if (result != null) return result
                if (shouldRetry && attempt < attempts) {
                    delay(if (attempt == 1) 800L else 1200L)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                lastException = e
                Log.w(TAG, "Network failure on attempt $attempt for $url: ${e.message}")
                if (attempt < attempts) {
                    delay(if (attempt == 1) 800L else 1200L)
                }
            }
        }
        if (lastException != null) {
            Log.w(TAG, "All $attempts attempts exhausted for: $url (lastError: ${lastException.message})")
        }
        return null
    }

    inline fun <reified T : Any> safeParseJson(jsonStr: String): T? {
        return try {
            AppUtils.parseJson<T>(jsonStr)
        } catch (e: Throwable) {
            try {
                com.google.gson.Gson().fromJson(jsonStr, T::class.java)
            } catch (e2: Throwable) {
                null
            }
        }
    }

    // =========================================================================
    // 3. 34-Language Normalization & Preference Filtering
    // =========================================================================

    private data class LangInfo(val code2: String, val displayName: String)

    private val languageMap: Map<String, LangInfo> = buildMap {
        fun reg(code2: String, name: String, vararg keys: String) {
            val info = LangInfo(code2, name)
            put(code2.lowercase(), info)
            for (k in keys) put(k.lowercase(), info)
        }

        reg("vi", "Tiếng Việt", "vie", "vi-vn", "vietnamese")
        reg("en", "English", "eng", "en-us", "en-gb")
        reg("ja", "Japanese", "jpn", "jap")
        reg("ko", "Korean", "kor")
        reg("zh", "Chinese", "zho", "chi", "zhs", "zht", "zh-cn", "zh-tw")
        reg("es", "Spanish", "spa", "es-es", "es-mx")
        reg("fr", "French", "fra", "fre")
        reg("de", "German", "deu", "ger")
        reg("ru", "Russian", "rus")
        reg("pt", "Portuguese", "por", "pt-br", "pt-pt")
        reg("it", "Italian", "ita")
        reg("th", "Thai", "tha")
        reg("id", "Indonesian", "ind", "in")
        reg("ar", "Arabic", "ara")
        reg("hi", "Hindi", "hin")
        reg("pl", "Polish", "pol")
        reg("tr", "Turkish", "tur")
        reg("nl", "Dutch", "nld", "dut")
        reg("cs", "Czech", "ces", "cze")
        reg("uk", "Ukrainian", "ukr")
        reg("ro", "Romanian", "ron", "rum")
        reg("el", "Greek", "ell", "gre")
        reg("sv", "Swedish", "swe")
        reg("da", "Danish", "dan")
        reg("fi", "Finnish", "fin")
        reg("no", "Norwegian", "nor", "nob", "nno")
        reg("hu", "Hungarian", "hun")
        reg("bg", "Bulgarian", "bul")
        reg("he", "Hebrew", "heb", "iw")
        reg("ms", "Malay", "msa", "may")
        reg("tl", "Filipino", "fil", "tgl", "tagalog")
        reg("fa", "Persian", "fas", "per", "farsi")
        reg("ca", "Catalan", "cat")
        reg("hr", "Croatian", "hrv")
    }

    fun normalizeLanguage(rawLang: String?): Pair<String, String> {
        val raw = rawLang?.trim()?.lowercase() ?: return Pair("unknown", "Unknown (Stremio)")
        val found = languageMap[raw]
        if (found != null) {
            return Pair(found.code2, "${found.displayName} (Stremio)")
        }
        val prefix = raw.substringBefore('-').substringBefore('_')
        val prefixMatch = languageMap[prefix]
        if (prefixMatch != null) {
            return Pair(prefixMatch.code2, "${prefixMatch.displayName} (Stremio)")
        }
        if (raw.length == 2 && raw.all { it in 'a'..'z' }) {
            return Pair(raw, "${raw.uppercase()} (Stremio)")
        }
        return Pair("unknown", "${raw.uppercase()} (Stremio)")
    }

    fun isLanguageAllowed(langCode: String, filterMode: String = activeLanguageFilter): Boolean {
        val clean = langCode.lowercase().trim()
        return when (filterMode) {
            LanguageFilterMode.VI_EN -> clean == "vi" || clean == "en"
            LanguageFilterMode.VI_ONLY -> clean == "vi"
            LanguageFilterMode.EN_ONLY -> clean == "en"
            LanguageFilterMode.ALL -> true
            LanguageFilterMode.CUSTOM -> customLanguageCodes.isEmpty() || clean in customLanguageCodes
            else -> clean == "vi" || clean == "en"
        }
    }

    // =========================================================================
    // 3b. SubSense Aggregator URL Construction
    // =========================================================================

    /**
     * Maps the current language filter config to a SubSense languages list (max 5, enforced by the addon).
     */
    fun subsenseLanguages(mode: String, customCodes: Set<String>): List<String> {
        return when (mode) {
            LanguageFilterMode.VI_EN -> listOf("vi", "en")
            LanguageFilterMode.VI_ONLY -> listOf("vi")
            LanguageFilterMode.EN_ONLY -> listOf("en")
            LanguageFilterMode.CUSTOM -> {
                val valid = customCodes.map { it.trim().lowercase() }
                    .filter { it.matches(Regex("^[a-z]{2}$")) }
                    .distinct()
                if (valid.size > 5) {
                    Log.w(TAG, "SubSense supports max 5 languages, truncating ${valid.size} -> 5")
                }
                valid.take(5).ifEmpty { listOf("vi", "en") }
            }
            else -> listOf("vi", "en", "ja", "zh", "ko") // ALL: SubSense caps at 5
        }
    }

    /**
     * Builds a configured SubSense addon base URL:
     * https://subsense.nepiraw.com/{instance}-{encodeURIComponent({"languages":[...]})}
     */
    fun buildSubsenseBase(languages: List<String>): String {
        val safe = languages.map { it.trim().lowercase() }
            .filter { it.matches(Regex("^[a-z]{2}$")) }
            .distinct()
            .ifEmpty { listOf("vi", "en") }
        val json = safe.joinToString(prefix = "{\"languages\":[", separator = ",", postfix = "]}") { "\"$it\"" }
        return "$SUSENSE_BASE/$SUSENSE_INSTANCE-${URLEncoder.encode(json, "UTF-8")}"
    }

    fun subsenseBaseUrl(): String =
        buildSubsenseBase(subsenseLanguages(activeLanguageFilter, customLanguageCodes))

    // =========================================================================
    // 4. Kitsu Anime ID Resolution & Subtitle Fetching
    // =========================================================================

    data class KitsuResolution(val kitsuId: String, val imdbId: String? = null, val score: Int = 0)

    /**
     * Pure parser for Kitsu catalog search responses. Scores metas against the query titles
     * using both the canonical name and the addon-provided aliases.
     */
    fun parseKitsuResolution(json: String, titles: List<String>): KitsuResolution? {
        val nonBlank = titles.map { it.trim() }.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return null
        val catalog = safeParseJson<StremioCatalog>(json) ?: return null

        var best: KitsuResolution? = null
        for (meta in catalog.metas) {
            val mid = meta.id ?: continue
            if (!mid.startsWith("kitsu:")) continue
            val name = meta.name ?: continue
            val nameScore = StremioSubMatcher.bestMatchScore(name, nonBlank)
            val aliasScore = meta.aliases.orEmpty()
                .filter { it.isNotBlank() }
                .maxOfOrNull { StremioSubMatcher.bestMatchScore(it, nonBlank) } ?: 0
            val score = maxOf(nameScore, aliasScore)
            if (score >= 40 && (best == null || score > best.score)) {
                best = KitsuResolution(
                    kitsuId = mid.substringAfter(':'),
                    imdbId = meta.imdbId?.trim()?.takeIf { it.startsWith("tt") },
                    score = score
                )
            }
        }
        return best
    }

    suspend fun resolveKitsuId(titles: List<String>): KitsuResolution? {
        val nonBlank = titles.map { it.trim() }.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return null

        for (candidate in nonBlank) {
            val key = candidate.lowercase()
            val cached = synchronized(kitsuIdCache) { kitsuIdCache[key] }
            if (cached != null) {
                val cachedImdb = synchronized(imdbIdCache) { imdbIdCache[key] }
                return KitsuResolution(cached, cachedImdb, 100)
            }
        }

        val primaryTitle = nonBlank.first()
        var resolution: KitsuResolution? = null
        for (catalogId in KITSU_SEARCH_CATALOGS) {
            val url = kitsuCatalogSearchUrl(catalogId, primaryTitle)
            val rawJson = getWithRetry(url)
            if (rawJson == null) {
                Log.d(TAG, "Kitsu catalog '$catalogId' miss for '$primaryTitle' (no response)")
                continue
            }
            val parsed = parseKitsuResolution(rawJson, nonBlank)
            if (parsed != null) {
                resolution = parsed
                Log.d(TAG, "Resolved Kitsu ID: '$primaryTitle' -> kitsu:${parsed.kitsuId} (score=${parsed.score}, catalog=$catalogId, imdb=${parsed.imdbId})")
                break
            }
            Log.d(TAG, "Kitsu catalog '$catalogId' no qualified match for '$primaryTitle'")
        }

        val res = resolution ?: return null
        val key = primaryTitle.lowercase()
        synchronized(kitsuIdCache) { kitsuIdCache[key] = res.kitsuId }
        val resImdb = res.imdbId
        if (resImdb != null && res.score >= 60) {
            synchronized(imdbIdCache) {
                if (!imdbIdCache.containsKey(key)) imdbIdCache[key] = resImdb
            }
        }
        return res
    }

    suspend fun fetchKitsuSubtitles(
        prefix: String,
        idValue: String,
        episode: Int
    ): List<StremioSubtitleTrack> {
        val cacheKey = "kitsu:$prefix:$idValue:$episode"
        synchronized(resultCache) { resultCache[cacheKey] }?.let { return it }

        val idSegment = URLEncoder.encode("$prefix:$idValue:$episode", "UTF-8")
        val url = "$KITSU_BASE/subtitles/anime/$idSegment.json"

        val rawJson = getWithRetry(url) ?: return emptyList()
        val parsed = safeParseJson<StremioSubtitles>(rawJson) ?: return emptyList()

        val results = mutableListOf<StremioSubtitleTrack>()
        for (sub in parsed.subtitles) {
            val subUrl = sub.url ?: continue
            val (code, displayLabel) = normalizeLanguage(sub.lang ?: sub.langCode)
            val track = StremioSubtitleTrack(
                url = subUrl,
                lang = displayLabel,
                langCode = code,
                sourceName = "kitsu",
                title = sub.subtitleFileName ?: sub.title,
                episode = sub.episode ?: episode
            )
            results.add(track)
        }

        synchronized(resultCache) {
            resultCache[cacheKey] = results
        }
        Log.d(TAG, "Fetched ${results.size} subtitles from Kitsu ($prefix:$idValue, Ep $episode)")
        return results
    }

    // =========================================================================
    // 5. Cinemeta IMDb ID Resolution with Year Bonus & Fallback
    // =========================================================================

    suspend fun resolveImdbId(titles: List<String>, year: Int?): String? {
        val nonBlank = titles.map { it.trim() }.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return null

        for (candidate in nonBlank) {
            val key = candidate.lowercase()
            val cached = synchronized(imdbIdCache) { imdbIdCache[key] }
            if (cached != null) return cached
        }

        val primaryTitle = nonBlank.first()
        val encoded = URLEncoder.encode(primaryTitle, "UTF-8")

        // Step 1: Try series catalog search
        val seriesUrl = "$CINEMETA_BASE/catalog/series/top/search=$encoded.json"
        var metas: List<StremioMeta> = safeParseJson<StremioCatalog>(getWithRetry(seriesUrl) ?: "")?.metas ?: emptyList()

        var bestId: String? = null
        var bestScore = 0

        for (meta in metas) {
            val mid = meta.id ?: continue
            if (!mid.startsWith("tt")) continue
            val name = meta.name ?: continue
            val score = StremioSubMatcher.scoreCandidate(name, meta.releaseInfo, nonBlank, year)
            if (score > bestScore && score >= 40) {
                bestScore = score
                bestId = mid
            }
        }

        // Step 2: Fall back to movie catalog search if series yielded no qualified match
        if (bestId == null) {
            val movieUrl = "$CINEMETA_BASE/catalog/movie/top/search=$encoded.json"
            metas = safeParseJson<StremioCatalog>(getWithRetry(movieUrl) ?: "")?.metas ?: emptyList()
            for (meta in metas) {
                val mid = meta.id ?: continue
                if (!mid.startsWith("tt")) continue
                val name = meta.name ?: continue
                val score = StremioSubMatcher.scoreCandidate(name, meta.releaseInfo, nonBlank, year)
                if (score > bestScore && score >= 40) {
                    bestScore = score
                    bestId = mid
                }
            }
        }

        if (bestId != null) {
            Log.d(TAG, "Resolved Cinemeta IMDb ID: '$primaryTitle' -> $bestId (score=$bestScore)")
            synchronized(imdbIdCache) {
                imdbIdCache[primaryTitle.lowercase()] = bestId
            }
        }
        return bestId
    }

    // =========================================================================
    // 6. OpenSubtitles v3 Subtitle Fetching
    // =========================================================================

    suspend fun fetchOpenSubtitles(
        imdbId: String,
        season: Int?,
        episode: Int?
    ): List<StremioSubtitleTrack> {
        val isSeries = season != null && episode != null
        val cacheKey = if (isSeries) "os:series:$imdbId:$season:$episode" else "os:movie:$imdbId"
        synchronized(resultCache) { resultCache[cacheKey] }?.let { return it }

        val pathSegment = if (isSeries) {
            "series/" + URLEncoder.encode("$imdbId:$season:$episode", "UTF-8")
        } else {
            "movie/" + URLEncoder.encode(imdbId, "UTF-8")
        }
        val url = "$OPENSUBTITLES_BASE/subtitles/$pathSegment.json"

        val rawJson = getWithRetry(url) ?: return emptyList()
        val parsed = safeParseJson<StremioSubtitles>(rawJson) ?: return emptyList()

        val results = mutableListOf<StremioSubtitleTrack>()
        for (sub in parsed.subtitles) {
            val subUrl = sub.url ?: continue
            val (code, displayLabel) = normalizeLanguage(sub.lang ?: sub.langCode)
            val track = StremioSubtitleTrack(
                url = subUrl,
                lang = displayLabel,
                langCode = code,
                sourceName = "opensubtitles",
                title = sub.title ?: sub.subtitleFileName,
                episode = sub.episode ?: episode
            )
            results.add(track)
        }

        synchronized(resultCache) {
            resultCache[cacheKey] = results
        }
        Log.d(TAG, "Fetched ${results.size} subtitles from OpenSubtitles ($imdbId, S${season ?: 1}E${episode ?: 1})")
        return results
    }

    // =========================================================================
    // 7. Custom Addon Subtitle Fetching
    // =========================================================================

    suspend fun fetchCustomAddonSubtitles(
        addonBaseUrl: String,
        imdbId: String,
        season: Int?,
        episode: Int?,
        sourceName: String = "custom_addon"
    ): List<StremioSubtitleTrack> {
        val sanitizedBase = addonBaseUrl.trim().trimEnd('/')
        if (!sanitizedBase.startsWith("http://") && !sanitizedBase.startsWith("https://")) {
            return emptyList()
        }

        val isSeries = season != null && episode != null
        val cacheKey = "addon:$sanitizedBase:$imdbId:${season ?: 1}:${episode ?: 1}"
        synchronized(resultCache) { resultCache[cacheKey] }?.let { return it }

        val pathSegment = if (isSeries) {
            "series/" + URLEncoder.encode("$imdbId:$season:$episode", "UTF-8")
        } else {
            "movie/" + URLEncoder.encode(imdbId, "UTF-8")
        }
        val url = "$sanitizedBase/subtitles/$pathSegment.json"

        val rawJson = getWithRetry(url) ?: return emptyList()
        val parsed = safeParseJson<StremioSubtitles>(rawJson) ?: return emptyList()

        val results = mutableListOf<StremioSubtitleTrack>()
        for (sub in parsed.subtitles) {
            val subUrl = sub.url ?: continue
            val (code, displayLabel) = normalizeLanguage(sub.lang ?: sub.langCode)
            val track = StremioSubtitleTrack(
                url = subUrl,
                lang = displayLabel,
                langCode = code,
                sourceName = sourceName,
                title = sub.title ?: sub.subtitleFileName,
                episode = sub.episode ?: episode
            )
            results.add(track)
        }

        synchronized(resultCache) {
            resultCache[cacheKey] = results
        }
        Log.d(TAG, "Fetched ${results.size} subtitles from Addon ($sourceName): $sanitizedBase")
        return results
    }

    // =========================================================================
    // 8. End-to-End Async Scraping Pipeline
    // =========================================================================

    /**
     * Primary entry point called by StremioSubHook.
     * Concurrently scrapes Kitsu, OpenSubtitles v3, and configured custom addons.
     * Emits deduplicated, language-filtered subtitle tracks both incrementally
     * via emitCallback and as a complete aggregated list upon completion.
     */
    suspend fun fetchSubtitles(
        title: String,
        episode: Int? = 1,
        season: Int? = 1,
        year: Int? = null,
        alternativeTitles: List<String> = emptyList(),
        malId: Int? = null,
        aniId: Int? = null,
        emitCallback: ((StremioSubtitleTrack) -> Unit)? = null
    ): List<StremioSubtitleTrack> = coroutineScope {
        val queryTitles = buildList {
            if (title.isNotBlank()) add(title)
            for (alt in alternativeTitles) {
                if (alt.isNotBlank() && !contains(alt)) add(alt)
            }
        }
        if (queryTitles.isEmpty()) return@coroutineScope emptyList()

        val epNum = episode ?: 1
        val seasonNum = season ?: 1
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        val collectedTracks = Collections.synchronizedList(mutableListOf<StremioSubtitleTrack>())

        fun processAndEmit(track: StremioSubtitleTrack) {
            if (!isLanguageAllowed(track.langCode)) return
            if (seenUrls.add(track.url)) {
                collectedTracks.add(track)
                emitCallback?.invoke(track)
            }
        }

        val kitsuTask = if (isKitsuEnabled) {
            async(Dispatchers.IO) {
                try {
                    resolveKitsuId(queryTitles)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logError(e)
                    null
                }
            }
        } else null

        val tasks = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

        // Pipeline 1: Kitsu Anime Subtitles
        if (isKitsuEnabled) {
            // 1a. MAL ID direct lookup
            if (malId != null) {
                tasks.add(async(Dispatchers.IO) {
                    try {
                        val tracks = fetchKitsuSubtitles("mal", malId.toString(), epNum)
                        tracks.forEach { processAndEmit(it) }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        logError(e)
                    }
                })
            }

            // 1b. Kitsu ID keyword lookup (shared resolution task also feeds IMDb fallback)
            tasks.add(async(Dispatchers.IO) {
                try {
                    val resolution = kitsuTask?.await()
                    if (resolution != null) {
                        val tracks = fetchKitsuSubtitles("kitsu", resolution.kitsuId, epNum)
                        tracks.forEach { processAndEmit(it) }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    logError(e)
                }
            })
        }

        // Pipeline 2 & 3: OpenSubtitles v3, SubSense & Custom Addons via resolved IMDb ID
        if (isOpenSubtitlesEnabled || isSubSenseEnabled || customAddonUrls.isNotEmpty()) {
            tasks.add(async(Dispatchers.IO) {
                try {
                    var imdbId = resolveImdbId(queryTitles, year)
                    if (imdbId == null) {
                        imdbId = withTimeoutOrNull(2000) { kitsuTask?.await() }?.imdbId
                    }
                    val finalImdbId = imdbId ?: return@async
                    coroutineScope {
                        val subTasks = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

                        fun launchSubtask(block: suspend () -> Unit) {
                            subTasks.add(async(Dispatchers.IO) {
                                try {
                                    block()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    logError(e)
                                }
                            })
                        }

                        if (isOpenSubtitlesEnabled) {
                            launchSubtask {
                                val tracks = fetchOpenSubtitles(finalImdbId, seasonNum, epNum)
                                tracks.forEach { processAndEmit(it) }
                            }
                        }

                        if (isSubSenseEnabled) {
                            launchSubtask {
                                val tracks = fetchCustomAddonSubtitles(subsenseBaseUrl(), finalImdbId, seasonNum, epNum, "subsense")
                                tracks.forEach { processAndEmit(it) }
                            }
                        }

                        for (addon in customAddonUrls) {
                            launchSubtask {
                                val tracks = fetchCustomAddonSubtitles(addon, finalImdbId, seasonNum, epNum)
                                tracks.forEach { processAndEmit(it) }
                            }
                        }

                        subTasks.awaitAll()
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    logError(e)
                }
            })
        }

        tasks.awaitAll()
        Log.i(TAG, "Scraping complete for '$title': yielded ${collectedTracks.size} unique subtitles.")
        collectedTracks
    }
}
