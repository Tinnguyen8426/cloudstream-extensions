@file:Suppress("DEPRECATION")
package com.cloudstream.test.suite

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.subtitlesuite.hook.SubtitleEnrichedMainAPI
import com.subtitlesuite.hook.UnifiedSubtitleHook
import com.subtitlesuite.source.UnifiedMediaResolver
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList

/**
 * JVM chain tests for the unified SubtitleSuiteEnricher: hook reconcile/detach,
 * idempotency, legacy wrapper stripping, provider passthrough and resolver parsing.
 */
object UnifiedSuiteChainTest {
    private var passed = 0
    private var failed = 0
    private val failures = mutableListOf<String>()

    private fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) {
            println("  [PASS] $name")
            passed++
        } else {
            val msg = "  [FAIL] $name: $detail"
            System.err.println(msg)
            failures.add(msg)
            failed++
        }
    }

    open class FakeProvider(name: String, url: String) : MainAPI() {
        init {
            this.name = name
            this.mainUrl = url
        }

        override val supportedTypes: Set<TvType> get() = setOf(TvType.Anime, TvType.Movie)
        override val hasMainPage: Boolean get() = false
        override val hasQuickSearch: Boolean get() = false

        override suspend fun loadLinks(
            data: String,
            isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            subtitleCallback(SubtitleFile("English", "https://example.com/sub.srt"))
            subtitleCallback(SubtitleFile("English", "https://example.com/sub.srt"))
            callback(ExtractorLink(
                source = name,
                name = "$name Stream",
                url = "https://example.com/video.mp4",
                referer = "",
                quality = 1080,
                type = com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO
            ))
            return true
        }
    }

    /** Simulates a wrapper left behind by one of the 4 old extensions. */
    class AITranslatorEnrichedMainAPI(val baseApi: MainAPI) : MainAPI() {
        init {
            this.name = baseApi.name
            this.mainUrl = baseApi.mainUrl
        }

        override val supportedTypes: Set<TvType> get() = baseApi.supportedTypes
    }

    @JvmStatic
    fun main(args: Array<String>) {
        println("=== Unified SubtitleSuite Chain Tests ===")
        try {
            testReconcileIdempotentAndSingleWrapper()
            testAnime47NativeNotWrapped()
            testLegacyWrapperStripped()
            testDetachRestoresProviders()
            testLoadLinksPassthroughAndDedupe()
            testAllSourcesOffSkipsScraping()
            testResolverParsing()
        } catch (t: Throwable) {
            failures.add("UNCAUGHT: ${t.javaClass.name}: ${t.message}")
            failed++
            t.printStackTrace()
        }

        println("=== SUMMARY: $passed PASSED, $failed FAILED ===")
        if (failed > 0) {
            failures.forEach { System.err.println(it) }
            System.exit(1)
        }
        println("ALL UNIFIED SUITE CHAIN TESTS PASSED SUCCESSFULLY!")
        System.exit(0)
    }

    private fun reset() {
        try { UnifiedSubtitleHook.detach() } catch (_: Throwable) {}
        val all = APIHolder.allProviders
        all.withLock {
            all.clear()
            APIHolder.apis.withLock { APIHolder.apis = APIHolder.apis.filter { false } }
        }
    }

    private fun testReconcileIdempotentAndSingleWrapper() {
        println("\n>>> reconcile idempotency & dedupe")
        reset()
        val base = FakeProvider("Torrentio", "https://torrentio.strem.fun")
        APIHolder.allProviders.add(base)
        APIHolder.addPluginMapping(base)

        UnifiedSubtitleHook.reconcile()
        val first = APIHolder.allProviders[0]
        check("Provider wrapped by SubtitleEnrichedMainAPI", first is SubtitleEnrichedMainAPI)
        check("Wrapper delegates name", first.name == "Torrentio")

        repeat(4) { UnifiedSubtitleHook.reconcile() }
        val again = APIHolder.allProviders[0]
        check("Repeated reconcile keeps wrapper identity", again === first)
        check("AllProviders still has single provider", APIHolder.allProviders.size == 1)
        check("Leaf base preserved", (again as SubtitleEnrichedMainAPI).baseApi === base)
        check("APIHolder.apis has single entry", APIHolder.apis.count { it.name == "Torrentio" } == 1)

        // Duplicate provider names are deduped
        APIHolder.allProviders.add(FakeProvider("Torrentio", "https://dup.example"))
        UnifiedSubtitleHook.reconcile()
        check("Duplicate provider name removed", APIHolder.allProviders.size == 1)
    }

    private fun testAnime47NativeNotWrapped() {
        println("\n>>> native Anime47 provider skipped")
        reset()
        val native = FakeProvider("Anime47", "https://anime47.example")
        APIHolder.allProviders.add(native)
        UnifiedSubtitleHook.reconcile()
        check("Anime47 provider is not wrapped", APIHolder.allProviders[0] === native)
    }

    private fun testLegacyWrapperStripped() {
        println("\n>>> legacy wrapper stripped")
        reset()
        val base = FakeProvider("LegacyBase", "https://legacy.example")
        val legacy = AITranslatorEnrichedMainAPI(base)
        APIHolder.allProviders.add(legacy)
        UnifiedSubtitleHook.reconcile()
        val now = APIHolder.allProviders[0]
        check("Legacy wrapper replaced by unified wrapper", now is SubtitleEnrichedMainAPI)
        check("Unified wrapper delegates to leaf base", now is SubtitleEnrichedMainAPI && now.baseApi === base)
        check("No nested legacy wrapper remains", now !is AITranslatorEnrichedMainAPI)
    }

    private fun testDetachRestoresProviders() {
        println("\n>>> detach restores base providers")
        reset()
        val base = FakeProvider("RestoreMe", "https://restore.example")
        APIHolder.allProviders.add(base)
        APIHolder.addPluginMapping(base)
        UnifiedSubtitleHook.reconcile()
        check("Wrapped before detach", APIHolder.allProviders[0] is SubtitleEnrichedMainAPI)
        UnifiedSubtitleHook.detach()
        check("Base restored after detach", APIHolder.allProviders[0] === base)
    }

    private fun testLoadLinksPassthroughAndDedupe() {
        println("\n>>> loadLinks passthrough & subtitle dedupe (AI disabled)")
        reset()
        val prevEnabled = TranslatorConfig.isEnabled
        TranslatorConfig.isEnabled = false
        try {
            val base = FakeProvider("FastBase", "https://fast.example")
            val wrapper = SubtitleEnrichedMainAPI(base)
            val subs = CopyOnWriteArrayList<String>()
            val links = CopyOnWriteArrayList<String>()
            // Blank data has no resolvable media title, so no network scrapers launch.
            val result = runBlocking {
                wrapper.loadLinks(
                    data = "",
                    isCasting = false,
                    subtitleCallback = { subs.add(it.url) },
                    callback = { links.add(it.url) }
                )
            }
            check("loadLinks returns base result", result)
            check("Video link passed through", links == listOf("https://example.com/video.mp4"))
            check("Duplicate subtitle URL emitted once", subs.size == 1 && subs[0] == "https://example.com/sub.srt")
            check("Wrapper delegates name", wrapper.name == "FastBase")
        } finally {
            TranslatorConfig.isEnabled = prevEnabled
        }
    }

    private fun testAllSourcesOffSkipsScraping() {
        println("\n>>> all subtitle sources off -> no scraping")
        reset()
        val prevAi = TranslatorConfig.isEnabled
        val prevAnime = com.subtitlesuite.config.SuiteConfig.anime47SubtitlesEnabled
        val prevKitsu = com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled
        val prevStremio = com.subtitlesuite.config.SuiteConfig.stremioEnabled
        TranslatorConfig.isEnabled = false
        com.subtitlesuite.config.SuiteConfig.anime47SubtitlesEnabled = false
        com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled = false
        com.subtitlesuite.config.SuiteConfig.stremioEnabled = false
        try {
            val base = FakeProvider("FastBase", "https://fast.example")
            val wrapper = SubtitleEnrichedMainAPI(base)
            val subs = CopyOnWriteArrayList<String>()
            val started = System.nanoTime()
            val result = runBlocking {
                wrapper.loadLinks(
                    data = "Sousou no Frieren S01E02",
                    isCasting = false,
                    subtitleCallback = { subs.add(it.url) },
                    callback = {}
                )
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            check("loadLinks returns base result", result)
            check("No source scrapers enabled", wrapper.enabledSourceNames().isEmpty(), wrapper.enabledSourceNames().toString())
            check("Only the base provider's own subtitle", subs.all { it == "https://example.com/sub.srt" }, subs.toString())
            check("Returns fast (< 2000ms)", elapsedMs < 2000, "${elapsedMs}ms")
        } finally {
            TranslatorConfig.isEnabled = prevAi
            com.subtitlesuite.config.SuiteConfig.anime47SubtitlesEnabled = prevAnime
            com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled = prevKitsu
            com.subtitlesuite.config.SuiteConfig.stremioEnabled = prevStremio
        }
    }

    private fun testResolverParsing() {
        println("\n>>> UnifiedMediaResolver parsing")
        val anime = UnifiedMediaResolver.parseText("Sousou no Frieren S01E02")
        check("Parses title", anime != null && anime.title.contains("Frieren", ignoreCase = true), anime.toString())
        check("Parses episode", anime?.episode == 2, anime?.episode.toString())
        check("Rejects URL", UnifiedMediaResolver.parseText("https://example.com/a.mkv") == null)
        check("Rejects magnet", UnifiedMediaResolver.parseText("magnet:?xt=urn:btih:abc") == null)
        check("Rejects blank", UnifiedMediaResolver.parseText("   ") == null)
    }
}
