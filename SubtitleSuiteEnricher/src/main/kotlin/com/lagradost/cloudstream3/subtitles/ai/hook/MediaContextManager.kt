package com.lagradost.cloudstream3.subtitles.ai.hook

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.subtitles.ai.models.MediaContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Singleton managing media metadata captured from CloudStream LoadResponse.
 */
object MediaContextManager {
    private const val MAX_EPISODE_CACHE = 300

    @Volatile
    var currentContext: MediaContext? = null

    @Volatile
    var currentImdbId: String? = null

    private val episodeCache = ConcurrentHashMap<String, Pair<Int?, Int?>>()

    @Volatile
    private var latestEpisode: Pair<Int?, Int?>? = null

    private fun cacheEpisode(data: String?, season: Int?, episode: Int?) {
        if (data.isNullOrBlank() || episode == null) return
        if (episodeCache.size >= MAX_EPISODE_CACHE) episodeCache.clear()
        val pair = season to episode
        episodeCache[data] = pair
        latestEpisode = pair
    }

    private fun cacheEpisodes(response: LoadResponse) {
        try {
            when (response) {
                is AnimeLoadResponse -> response.episodes?.values?.forEach { list ->
                    list.forEach { ep -> cacheEpisode(ep.data, ep.season, ep.episode) }
                }
                is TvSeriesLoadResponse -> response.episodes?.forEach { ep ->
                    cacheEpisode(ep.data, ep.season, ep.episode)
                }
                is MovieLoadResponse -> cacheEpisode(response.dataUrl, 1, 1)
            }
        } catch (_: Throwable) {}
    }

    /**
     * Resolves (season, episode) for a loadLinks payload: cache hit first, then URL regex heuristics.
     */
    fun resolveEpisode(data: String): Pair<Int?, Int?> {
        episodeCache[data]?.let { return it }
        val match = try {
            Regex("""(?::|/|ep|episode|\b)(\d{1,4})\b""", RegexOption.IGNORE_CASE).findAll(data).lastOrNull()
        } catch (_: Throwable) {
            null
        }
        val parsedEpisode = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        val season = latestEpisode?.first ?: 1
        return season to (parsedEpisode ?: latestEpisode?.second)
    }

    /**
     * Stable per-media identity (survives session keys and query-token rotation):
     * SHA256("<provider>|<data without query>|S<s>E<e>|<targetLang>|<provider>|<model>").
     */
    fun buildAliasKey(provider: String, data: String, targetLang: String, model: String): String? {
        return try {
            val (season, episode) = resolveEpisode(data)
            val base = data.substringBefore("?").trim()
            val raw = "$provider|$base|S${season ?: "-"}E${episode ?: "-"}|$targetLang|$provider|$model"
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            null
        }
    }

    fun setContext(response: LoadResponse) {
        val actorsList = try {
            response.actors ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val actorNames = actorsList.mapNotNull {
            try { it.actor.name.takeIf { n -> n.isNotBlank() } } catch (_: Throwable) { null }
        }
        val charActors = LinkedHashMap<String, String>()
        for (ad in actorsList) {
            val actorName = try { ad.actor.name.trim() } catch (_: Throwable) { "" }
            val roleName = try { ad.roleString?.trim().orEmpty() } catch (_: Throwable) { "" }
            if (actorName.isNotEmpty() && roleName.isNotEmpty()) {
                charActors[actorName] = roleName
            }
        }
        val mediaTypeStr = try {
            val t = response.type
            t?.name ?: ""
        } catch (_: Throwable) {
            ""
        }
        val mediaYear = try { response.year } catch (_: Throwable) { null }
        val tagList = try { response.tags ?: emptyList() } catch (_: Throwable) { emptyList() }
        currentImdbId = try {
            val comp = LoadResponse.Companion
            comp.javaClass.getMethod("getImdbId", LoadResponse::class.java).invoke(comp, response) as? String
        } catch (_: Throwable) {
            null
        }

        currentContext = MediaContext(
            title = response.name,
            plot = response.plot ?: "",
            actors = actorNames,
            tags = tagList,
            mediaType = mediaTypeStr,
            year = mediaYear,
            genres = tagList,
            characterActors = charActors
        )

        cacheEpisodes(response)
    }

    fun setDirectContext(context: MediaContext?) {
        currentContext = context
    }

    fun clear() {
        currentContext = null
        currentImdbId = null
        episodeCache.clear()
        latestEpisode = null
    }
}
