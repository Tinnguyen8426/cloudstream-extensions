package com.subtitlesuite.source

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.stremio.subenricher.StremioSubMatcher
import java.net.URLDecoder

data class MediaDescriptor(
    val title: String,
    val altTitles: List<String> = emptyList(),
    val episode: Int? = null,
    val season: Int? = null,
    val year: Int? = null
)

/**
 * Shared parser resolving media info from provider payloads and video links.
 */
object UnifiedMediaResolver {

    fun parseText(raw: String): MediaDescriptor? {
        if (raw.isBlank()) return null
        val parsed = try { StremioSubMatcher.parseMediaInfo(raw) } catch (_: Throwable) { return null }
        val clean = parsed.cleanTitle.trim()
        if (clean.length < 2) return null
        if (clean.equals("Torrentio", ignoreCase = true)) return null
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true) || clean.startsWith("magnet:", true)) return null
        if (clean.none { it.isLetter() }) return null
        return MediaDescriptor(
            title = clean,
            altTitles = emptyList(),
            episode = parsed.episodeNumber,
            season = parsed.seasonNumber,
            year = parsed.year
        )
    }

    fun parseLink(link: ExtractorLink): MediaDescriptor? {
        val url = link.url
        if (url.isBlank()) return null

        if (url.contains("dn=")) {
            try {
                val dnMatch = Regex("""[?&]dn=([^&]+)""").find(url)
                if (dnMatch != null) {
                    val decoded = URLDecoder.decode(dnMatch.groupValues[1], "UTF-8")
                    parseText(decoded)?.let { return it }
                }
            } catch (_: Throwable) {}
        }

        if (url.endsWith(".mkv", ignoreCase = true) || url.endsWith(".mp4", ignoreCase = true)) {
            try {
                val filename = url.substringAfterLast("/").substringBefore("?")
                val decoded = URLDecoder.decode(filename, "UTF-8")
                parseText(decoded)?.let { return it }
            } catch (_: Throwable) {}
        }

        if (link.name.isNotBlank()) {
            parseText(link.name)?.let { return it }
        }
        return null
    }
}
