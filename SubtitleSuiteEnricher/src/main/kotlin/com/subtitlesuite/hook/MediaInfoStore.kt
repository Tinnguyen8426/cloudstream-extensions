package com.subtitlesuite.hook

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import java.util.concurrent.ConcurrentHashMap

data class ShowInfo(
    val title: String,
    val altTitles: List<String> = emptyList(),
    val episodeNum: Int? = null,
    val seasonNum: Int? = null,
    val year: Int? = null
)

/**
 * Shared show/episode metadata cache built from CloudStream LoadResponse objects.
 */
object MediaInfoStore {
    private const val MAX_EPISODES = 300

    private val infoByData = ConcurrentHashMap<String, ShowInfo>()

    @Volatile
    private var latestShow: ShowInfo? = null

    private fun cache(data: String?, info: ShowInfo) {
        if (data.isNullOrBlank()) return
        if (infoByData.size >= MAX_EPISODES) infoByData.clear()
        infoByData[data] = info
    }

    fun recordLoad(response: LoadResponse) {
        try {
            val showTitle = response.name
            val altTitles = mutableListOf<String>()
            var showYear: Int? = null
            var latestEp: Int? = 1
            var latestSeason: Int? = 1

            when (response) {
                is AnimeLoadResponse -> {
                    response.engName?.takeIf { it.isNotBlank() }?.let { altTitles.add(it) }
                    response.japName?.takeIf { it.isNotBlank() }?.let { altTitles.add(it) }
                    response.synonyms?.filter { it.isNotBlank() }?.let { altTitles.addAll(it) }
                    showYear = response.year
                    response.episodes?.values?.forEach { epList ->
                        epList.forEach { ep ->
                            val info = ShowInfo(showTitle, altTitles.toList(), ep.episode, ep.season, showYear)
                            cache(ep.data, info)
                            if (ep.episode != null) {
                                latestEp = ep.episode
                                latestSeason = ep.season ?: latestSeason
                            }
                        }
                    }
                }
                is TvSeriesLoadResponse -> {
                    showYear = response.year
                    response.episodes?.forEach { ep ->
                        val info = ShowInfo(showTitle, altTitles.toList(), ep.episode, ep.season, showYear)
                        cache(ep.data, info)
                        if (ep.episode != null) {
                            latestEp = ep.episode
                            latestSeason = ep.season ?: latestSeason
                        }
                    }
                }
                is MovieLoadResponse -> {
                    showYear = response.year
                    cache(response.dataUrl, ShowInfo(showTitle, altTitles.toList(), 1, 1, showYear))
                }
            }

            latestShow = ShowInfo(showTitle, altTitles.toList(), latestEp, latestSeason, showYear)
        } catch (_: Throwable) {}
    }

    fun findForData(data: String): ShowInfo? = infoByData[data]

    fun latest(): ShowInfo? = latestShow

    fun clear() {
        infoByData.clear()
        latestShow = null
    }
}
