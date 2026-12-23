package tests.suite

import com.subtitlesuite.config.LowRamPolicy
import com.subtitlesuite.config.SuiteConfig
import com.subtitlesuite.config.SuiteDiagnostics
import com.subtitlesuite.util.BoundedReads
import com.subtitlesuite.util.AiJson
import com.subtitlesuite.util.OomGuarded
import com.subtitlesuite.util.TtlValue
import java.io.ByteArrayInputStream

private var passed = 0
private var failed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        println("  [PASS] $name")
        passed++
    } else {
        val m = "  [FAIL] $name${if (detail.isBlank()) "" else " - $detail"}"
        System.err.println(m)
        failures.add(m)
        failed++
    }
}

private fun testProfileStrongDefaults() {
    println("\n>>> testProfileStrongDefaults")
    val p = LowRamPolicy.profileFor(liteMode = false)
    check("poll 1000", p.pollIntervalMs == 1000L, p.pollIntervalMs.toString())
    check("fast poll 250", p.fastPollIntervalMs == 250L, p.fastPollIntervalMs.toString())
    check("scrape budget 4500", p.scrapeBudgetMs == 4500L, p.scrapeBudgetMs.toString())
    check("workers 4", p.translationWorkers == 4, p.translationWorkers.toString())
    check("semaphore 3", p.sceneSemaphore == 3, p.sceneSemaphore.toString())
    check("chunk 45", p.maxChunkCues == 45, p.maxChunkCues.toString())
    check("context 12", p.contextWindowSize == 12, p.contextWindowSize.toString())
    check("hls 500", p.hlsMaxSegments == 500, p.hlsMaxSegments.toString())
    check("auto switch allowed", p.allowAutoTrackSwitch)
    check("fallback allowed", p.allowFallbackDiscovery)
    check("profiling allowed", p.allowCharacterProfiling)
}

private fun testProfileLite() {
    println("\n>>> testProfileLite")
    val p = LowRamPolicy.profileFor(liteMode = true)
    check("poll 2500", p.pollIntervalMs == 2500L, p.pollIntervalMs.toString())
    check("fast poll 1000", p.fastPollIntervalMs == 1000L, p.fastPollIntervalMs.toString())
    check("scrape budget 2000", p.scrapeBudgetMs == 2000L, p.scrapeBudgetMs.toString())
    check("workers 1", p.translationWorkers == 1, p.translationWorkers.toString())
    check("semaphore 1", p.sceneSemaphore == 1, p.sceneSemaphore.toString())
    check("chunk 25", p.maxChunkCues == 25, p.maxChunkCues.toString())
    check("context 6", p.contextWindowSize == 6, p.contextWindowSize.toString())
    check("hls 150", p.hlsMaxSegments == 150, p.hlsMaxSegments.toString())
    check("boot guard 10000", p.playerBootGuardMs == 10000L, p.playerBootGuardMs.toString())
    check("auto switch off", !p.allowAutoTrackSwitch)
    check("fallback off", !p.allowFallbackDiscovery)
    check("profiling off", !p.allowCharacterProfiling)
    check("subtitle cap 4MB", p.maxSubtitleBytes == 4 * 1024 * 1024, p.maxSubtitleBytes.toString())
    check("zip cap 8MB", p.maxZipEntryBytes == 8 * 1024 * 1024, p.maxZipEntryBytes.toString())
}

private fun testSuggestLiteMode() {
    println("\n>>> testSuggestLiteMode")
    check("low-ram device suggests", LowRamPolicy.shouldSuggestLiteMode(true, 512, 512))
    check("192MB class suggests", LowRamPolicy.shouldSuggestLiteMode(false, 192, 1024))
    check("192MB heap suggests", LowRamPolicy.shouldSuggestLiteMode(false, 1024, 192))
    check("193MB class is fine", !LowRamPolicy.shouldSuggestLiteMode(false, 193, 1024))
    check("strong device is fine", !LowRamPolicy.shouldSuggestLiteMode(false, 512, 512))
}

private fun testBoundedReadsCaps() {
    println("\n>>> testBoundedReadsCaps")
    val big = ByteArray(10 * 1024 * 1024) { (it % 251).toByte() }
    val capped = BoundedReads.readAtMost(ByteArrayInputStream(big), maxBytes = 1024 * 1024)
    check("caps at 1MB", capped.size == 1024 * 1024, capped.size.toString())
    check("preserves prefix", capped[0] == big[0] && capped[capped.size - 1] == big[capped.size - 1])

    val small = ByteArray(500) { it.toByte() }
    val whole = BoundedReads.readAtMost(ByteArrayInputStream(small), maxBytes = 1024 * 1024)
    check("small stream returned whole", whole.contentEquals(small), whole.size.toString())

    val tmp = java.io.File.createTempFile("bounded", ".bin")
    try {
        tmp.writeBytes(small)
        val fromFile = BoundedReads.readAtMost(tmp, maxBytes = 100)
        check("file variant caps", fromFile != null && fromFile.size == 100, fromFile?.size.toString())
        check("missing file is null", BoundedReads.readAtMost(java.io.File(tmp, "nope")) == null)
    } finally {
        tmp.delete()
    }
}

private fun testBoundedReadsEmpty() {
    println("\n>>> testBoundedReadsEmpty")
    check("empty stream", BoundedReads.readAtMost(ByteArrayInputStream(ByteArray(0))).isEmpty())
}

private fun testSuiteConfigDefaults() {
    println("\n>>> testSuiteConfigDefaults")
    check("anime47 default on", SuiteConfig.anime47SubtitlesEnabled)
    check("kitsunekko default on", SuiteConfig.kitsunekkoEnabled)
    check("stremio default on", SuiteConfig.stremioEnabled)
    check("kitsu default on", SuiteConfig.stremioKitsuEnabled)
    check("opensubtitles default on", SuiteConfig.stremioOpenSubtitlesEnabled)
    check("custom addons default on", SuiteConfig.stremioCustomAddonsEnabled)
    check("auto switch default on", SuiteConfig.autoSwitchToAiTrackEnabled)
    check("fallback discovery default on", SuiteConfig.fallbackDiscoveryEnabled)
    check("lite mode default off", !SuiteConfig.liteModeEnabled)
    check("diagnostics default off", !SuiteConfig.diagnosticsEnabled)
}

private fun testAnySubtitleSourceEnabled() {
    println("\n>>> testAnySubtitleSourceEnabled")
    val saved = listOf(
        SuiteConfig.anime47SubtitlesEnabled, SuiteConfig.kitsunekkoEnabled, SuiteConfig.stremioEnabled
    )
    try {
        SuiteConfig.anime47SubtitlesEnabled = false
        SuiteConfig.kitsunekkoEnabled = false
        SuiteConfig.stremioEnabled = false
        check("all off -> none enabled", !SuiteConfig.anySubtitleSourceEnabled())
        SuiteConfig.stremioEnabled = true
        check("stremio on -> enabled", SuiteConfig.anySubtitleSourceEnabled())
    } finally {
        SuiteConfig.anime47SubtitlesEnabled = saved[0]
        SuiteConfig.kitsunekkoEnabled = saved[1]
        SuiteConfig.stremioEnabled = saved[2]
    }
    check("restored defaults enabled", SuiteConfig.anySubtitleSourceEnabled())
}

private fun testOomGuardReturnsNull() {
    println("\n>>> testOomGuardReturnsNull")
    var cleanupRan = false
    val result: String? = OomGuarded.run(cleanup = { cleanupRan = true }) {
        throw OutOfMemoryError("simulated")
    }
    check("OOM -> null", result == null, result.toString())
    check("cleanup ran", cleanupRan)

    val ok = OomGuarded.run(cleanup = {}) { "value" }
    check("normal value passes through", ok == "value", ok.toString())

    var rethrown = false
    try {
        OomGuarded.run(cleanup = {}) { throw IllegalStateException("boom") }
    } catch (_: IllegalStateException) {
        rethrown = true
    }
    check("non-OOM throwable rethrown", rethrown)
}

private fun testShouldReloadPlayer() {
    println("\n>>> testShouldReloadPlayer")
    check("normal -> reload", LowRamPolicy.shouldReloadPlayer(nowMs = 20_000, bootGuardUntilMs = 10_000, autoSwitchEnabled = true, recentlyReloaded = false))
    check("boot guard active -> no reload", !LowRamPolicy.shouldReloadPlayer(nowMs = 8_000, bootGuardUntilMs = 10_000, autoSwitchEnabled = true, recentlyReloaded = false))
    check("auto switch off -> no reload", !LowRamPolicy.shouldReloadPlayer(nowMs = 20_000, bootGuardUntilMs = 10_000, autoSwitchEnabled = false, recentlyReloaded = false))
    check("recently reloaded -> no reload", !LowRamPolicy.shouldReloadPlayer(nowMs = 20_000, bootGuardUntilMs = 10_000, autoSwitchEnabled = true, recentlyReloaded = true))
    check("guard boundary is exclusive", LowRamPolicy.shouldReloadPlayer(nowMs = 10_000, bootGuardUntilMs = 10_000, autoSwitchEnabled = true, recentlyReloaded = false))
}

private fun testBootWindowDeferral() {
    println("\n>>> testBootWindowDeferral")
    check("strong deferral equals boot guard", LowRamPolicy.deferralFor(liteMode = false) == LowRamPolicy.profileFor(false).playerBootGuardMs)
    check("lite deferral equals boot guard", LowRamPolicy.deferralFor(liteMode = true) == LowRamPolicy.profileFor(true).playerBootGuardMs)
    check("fallback runs on strong", LowRamPolicy.shouldRunFallback(liteMode = false, userSwitchEnabled = true))
    check("fallback blocked when user switch off", !LowRamPolicy.shouldRunFallback(liteMode = false, userSwitchEnabled = false))
    check("fallback blocked in lite", !LowRamPolicy.shouldRunFallback(liteMode = true, userSwitchEnabled = true))
}

private fun testUiStateCacheTtl() {
    println("\n>>> testUiStateCacheTtl")
    val clock = longArrayOf(0L)
    val cache = TtlValue<String>(ttlMs = 1000L, now = { clock[0] })
    var loads = 0
    val load: () -> String = { loads++; "state-$loads" }

    check("first read loads", cache.get(load) == "state-1", "loads=$loads")
    clock[0] = 500
    check("within ttl returns cached", cache.get(load) == "state-1" && loads == 1, "loads=$loads")
    clock[0] = 1001
    check("after ttl reloads", cache.get(load) == "state-2" && loads == 2, "loads=$loads")
    cache.invalidate()
    check("invalidate forces reload", cache.get(load) == "state-3" && loads == 3, "loads=$loads")

    check("getIfFresh never loads", cache.getIfFresh() == "state-3" && loads == 3, "loads=$loads")
    clock[0] = 3000
    check("getIfFresh is null when stale", cache.getIfFresh() == null)
    cache.put("external")
    check("put seeds the cache", cache.get(load) == "external" && loads == 3, "loads=$loads")
}

private fun testPruneSessions() {
    println("\n>>> testPruneSessions")
    val keys = mapOf(
        "a" to false,
        "b" to true,
        "c" to false,
        "d" to true,
        "e" to false
    )
    val drop = LowRamPolicy.keysToDrop(keys, max = 3)
    check("drops cancelled first", drop.contains("b") && drop.contains("d"), drop.toString())
    check("keeps enough live keys", keys.keys.count { it !in drop } == 3, drop.toString())
    check("under limit drops nothing", LowRamPolicy.keysToDrop(keys, max = 10).isEmpty())
    check("over limit only cancelled", LowRamPolicy.keysToDrop(mapOf("x" to true), max = 0) == listOf("x"))
}

private fun testSharedMapperIsSingleton() {
    println("\n>>> testSharedMapperIsSingleton")
    check("mapper identity stable", AiJson.mapper === AiJson.mapper)
}

private fun testWatchdogKeepsWatching() {
    println("\n>>> testWatchdogKeepsWatching")
    val src = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt").readText()
    val fn = src.substringAfter("private fun startBootWatchdog").substringBefore("override fun beforeUnload")
    check("watchdog body found", fn.isNotBlank())
    // The watchdog must never exit the loop on an idle tick: at plugin load no boot
    // window exists yet, so exiting there kills it before the first playback.
    check("watchdog never exits the loop", !fn.contains("return@launch"), fn)
    // A player that appeared and then vanished is different from one that never
    // appeared; the log must say which.
    check("watchdog records player leaving", fn.contains("player:left"), fn)
}

private fun testHudThrottle() {
    println("\n>>> testHudThrottle")
    check("strong every update", com.subtitlesuite.config.LowRamPolicy.hudUpdateIntervalMs(false) == 0L)
    check("lite throttled", com.subtitlesuite.config.LowRamPolicy.hudUpdateIntervalMs(true) == 1000L)
    check("accepts after interval", com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD.shouldAcceptUpdate(1000, 2001, 1000))
    check("rejects inside interval", !com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD.shouldAcceptUpdate(1000, 1500, 1000))
    check("zero interval accepts all", com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD.shouldAcceptUpdate(1000, 1000, 0))
}

private fun testScrapeStageOrder() {
    println("\n>>> testScrapeStageOrder")
    val srcRoot = java.io.File("SubtitleSuiteEnricher/src/main/kotlin")
    // Exclude the policy file itself: it declares the literals, so scanning it
    // would make every entry trivially "found" (tautology).
    val allSrc = srcRoot.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".kt") && !it.path.contains("subtitlesuite/config") }
        .joinToString("\n") { it.readText() }
    for (stage in com.subtitlesuite.config.LowRamPolicy.scrapeStageOrder()) {
        check("scrape stage emitted: $stage", allSrc.contains("\"$stage"))
    }
}

private fun testCacheEntries() {
    println("\n>>> testCacheEntries")
    check("strong unchanged", com.subtitlesuite.config.LowRamPolicy.cacheEntries(128, false) == 128)
    check("lite divides", com.subtitlesuite.config.LowRamPolicy.cacheEntries(128, true) == 42)
    check("lite floor", com.subtitlesuite.config.LowRamPolicy.cacheEntries(16, true) == 8)
    check("scale strong", com.subtitlesuite.config.LowRamPolicy.sourceCacheScale(false) == 1)
    check("scale lite", com.subtitlesuite.config.LowRamPolicy.sourceCacheScale(true) == 3)
}

private fun testSharedHttpReusesClients() {
    println("\n>>> testSharedHttpReusesClients")
    val a = com.subtitlesuite.util.SharedHttp.client(20)
    val b = com.subtitlesuite.util.SharedHttp.client(20)
    val c = com.subtitlesuite.util.SharedHttp.client(60)
    check("same timeout same client", a === b)
    check("different timeout different client", a !== c)
}

private fun testCrashEvidenceExplain() {
    println("\n>>> testCrashEvidenceExplain")
    check("missing says killed/native", com.subtitlesuite.config.CrashEvidence.explainMissing(null).contains("kill"))
    check("blank says killed/native", com.subtitlesuite.config.CrashEvidence.explainMissing("  ").contains("native"))
    check("present is summarized", com.subtitlesuite.config.CrashEvidence.explainMissing("java.lang.IllegalStateException: x\n  at a.b(C.kt:1)").startsWith("java.lang.IllegalStateException"))
    val summary = com.subtitlesuite.config.CrashEvidence.runtimeSummary(192, 130, true, true, false)
    check("summary has heap", summary.contains("130/192"), summary)
    check("summary has lite", summary.contains("lite=true"), summary)
}

private fun testAnime47SubtitleHeaders() {
    println("\n>>> testAnime47SubtitleHeaders")
    val headers = com.anime47.enricher.Anime47Auth.subtitleHeaders()
    check("has referer", headers.keys.any { it.equals("Referer", ignoreCase = true) }, headers.toString())
    check("has origin", headers.keys.any { it.equals("Origin", ignoreCase = true) }, headers.toString())
    check("no bearer token", headers.keys.none { it.equals("Authorization", ignoreCase = true) }, headers.toString())
}

private fun testTrackQueueBound() {
    println("\n>>> testTrackQueueBound")
    val q = com.subtitlesuite.util.BoundedTrackQueue(max = 3)
    check("empty drain", q.drain().isEmpty())
    q.offer(com.lagradost.cloudstream3.SubtitleFile("a", "1"))
    q.offer(com.lagradost.cloudstream3.SubtitleFile("b", "2"))
    q.offer(com.lagradost.cloudstream3.SubtitleFile("c", "3"))
    check("drop oldest on overflow", q.offer(com.lagradost.cloudstream3.SubtitleFile("d", "4")))
    val drained = q.drain()
    check("keeps newest", drained.map { it.lang } == listOf("b", "c", "d"), drained.map { it.lang }.toString())
    check("drain clears", q.drain().isEmpty())
}

private fun testDeferDecision() {
    println("\n>>> testDeferDecision")
    check("reposts while guard active", com.subtitlesuite.config.LowRamPolicy.deferDecision(bootGuardActive = true, queuedToken = 3, currentToken = 3) == "repost")
    check("drains after the handoff bump", com.subtitlesuite.config.LowRamPolicy.deferDecision(bootGuardActive = false, queuedToken = 3, currentToken = 3) == "drain")
    check("drops stale media", com.subtitlesuite.config.LowRamPolicy.deferDecision(bootGuardActive = false, queuedToken = 3, currentToken = 4) == "drop")
    check("drops stale media even during guard", com.subtitlesuite.config.LowRamPolicy.deferDecision(bootGuardActive = true, queuedToken = 3, currentToken = 4) == "drop")
    // A track queued during scraping for video 3 must survive the handoff to the player.
    check("scrape-queued track is not dropped at handoff", com.subtitlesuite.config.LowRamPolicy.deferDecision(bootGuardActive = false, queuedToken = 3, currentToken = 3) != "drop")
}

private fun testDecodeStageOrder() {
    println("\n>>> testDecodeStageOrder")
    val stages = com.subtitlesuite.config.LowRamPolicy.decodeStageOrder()
    check("handoff first", stages.first() == "handoff")
    check("reload last", stages.last() == "player:reload")
    check("prefer phases before reload", stages.indexOf("prefer:start") < stages.indexOf("prefer:reload"))
    check("handoff done before gate", stages.indexOf("handoff:done") < stages.indexOf("gate:open"))
    // The crash window after handoff must be observable: a player that never
    // appeared vs one that appeared, and whether the deferred drain ran.
    check("records player appearance", com.subtitlesuite.config.LowRamPolicy.decodeObservationStages().contains("player:seen"))
    check("records drain delivery", stages.contains("drain:run"))
    check("records drain discard", stages.contains("drain:drop"))
    // Every documented stage must actually be emitted by production code,
    // so a renamed or removed mark fails here instead of silently vanishing.
    val srcRoot = java.io.File("SubtitleSuiteEnricher/src/main/kotlin")
    val allSrc = srcRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
        .joinToString("\n") { it.readText() }
    for (stage in stages + com.subtitlesuite.config.LowRamPolicy.decodeObservationStages()) {
        check("stage emitted: $stage", allSrc.contains("\"$stage"))
    }
}

private fun testFolderCacheSize() {
    println("\n>>> testFolderCacheSize")
    check("strong 16", com.subtitlesuite.config.LowRamPolicy.kitsunekkoFolderCacheSize(false) == 16)
    check("lite 6", com.subtitlesuite.config.LowRamPolicy.kitsunekkoFolderCacheSize(true) == 6)
}

private fun testShouldCancelIdleSession() {
    println("\n>>> testShouldCancelIdleSession")
    check("lite idle auto cancels", com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(liteMode = true, manualMode = false, acceptedCandidates = 0, translationActive = false))
    check("strong keeps session", !com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(liteMode = false, manualMode = false, acceptedCandidates = 0, translationActive = false))
    check("manual keeps session", !com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(liteMode = true, manualMode = true, acceptedCandidates = 0, translationActive = false))
    check("candidates keep session", !com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(liteMode = true, manualMode = false, acceptedCandidates = 1, translationActive = false))
    check("active translation keeps session", !com.subtitlesuite.config.LowRamPolicy.shouldCancelIdleSession(liteMode = true, manualMode = false, acceptedCandidates = 0, translationActive = true))
}

private fun testLocalServerPolicy() {
    println("\n>>> testLocalServerPolicy")
    check("no key no server", !com.subtitlesuite.config.LowRamPolicy.shouldStartLocalServer(aiEnabled = true, hasApiKey = false, hasCustomUrl = false))
    check("api key starts", com.subtitlesuite.config.LowRamPolicy.shouldStartLocalServer(aiEnabled = true, hasApiKey = true, hasCustomUrl = false))
    check("custom url starts", com.subtitlesuite.config.LowRamPolicy.shouldStartLocalServer(aiEnabled = true, hasApiKey = false, hasCustomUrl = true))
    check("ai off never starts", !com.subtitlesuite.config.LowRamPolicy.shouldStartLocalServer(aiEnabled = false, hasApiKey = true, hasCustomUrl = true))
    check("strong workers", com.subtitlesuite.config.LowRamPolicy.localServerWorkerThreads(liteMode = false) == 8)
    check("lite workers", com.subtitlesuite.config.LowRamPolicy.localServerWorkerThreads(liteMode = true) == 2)
}

private fun testMemoryEvidence() {
    println("\n>>> testMemoryEvidence")
    check("memory line", com.subtitlesuite.config.LowRamPolicy.memoryLine(120, true, 192) == "mem:avail=120 MB low=true threshold=192 MB")
    check("trim line", com.subtitlesuite.config.LowRamPolicy.trimLine(15) == "trim:15")
    val pluginSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt").readText()
    check("plugin registers trim listener", pluginSrc.contains("ComponentCallbacks2"), pluginSrc.take(200))
    val mainApiSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt").readText()
    check("handoff records memory", mainApiSrc.contains("SuiteDiagnostics.memory"), "handoff has no memory mark")
}

private fun testRssEvidence() {
    println("\n>>> testRssEvidence")
    val status = "Name:\tst.cloudstream\nVmPeak:\t 2117400 kB\nVmSize:\t 2117400 kB\nVmRSS:\t  301700 kB\nThreads:\t58\n"
    check("parses VmRSS", com.subtitlesuite.config.LowRamPolicy.parseVmRssKb(status) == 301700L, com.subtitlesuite.config.LowRamPolicy.parseVmRssKb(status).toString())
    check("missing VmRSS is null", com.subtitlesuite.config.LowRamPolicy.parseVmRssKb("Name: x\nThreads: 1\n") == null)
    check("garbage VmRSS is null", com.subtitlesuite.config.LowRamPolicy.parseVmRssKb("VmRSS:\t nope kB\n") == null)
    check("rss line format", com.subtitlesuite.config.LowRamPolicy.rssLine("kitsun:fetch", 301700) == "kitsun:fetch rss=294 MB", com.subtitlesuite.config.LowRamPolicy.rssLine("kitsun:fetch", 301700))
    val kitsunSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/kitsunekko/enricher/KitsunekkoScraper.kt").readText()
    for (stage in listOf("kitsun:start", "kitsun:root", "kitsun:fetch-start", "kitsun:fetch-done", "kitsun:match", "kitsun:folder", "kitsun:zip", "kitsun:direct")) {
        check("stage emitted: $stage", kitsunSrc.contains("\"$stage"))
    }
    val diagSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/SuiteDiagnostics.kt").readText()
    check("rss reads /proc/self/status", diagSrc.contains("/proc/self/status"), diagSrc.take(200))
    val pluginSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt").readText()
    check("anime47 token is warmed at load", pluginSrc.contains("anime47:token-ready"), "no pre-warm in plugin load")
}

private fun testKitsunMatchScales() {
    println("\n>>> testKitsunMatchScales")
    val titles = listOf("Doumo, Suki na Hito ni Horegusuri wo Irai sareta Majo desu", "Hello I am a Witch and My Crush Wants Me to Make a Love Potion")
    val folders = (1..2602).map { com.kitsunekko.enricher.KitsunekkoFolder("Dummy Anime $it", "/dirlist.php?dir=x$it") }
    val t0 = System.nanoTime()
    com.kitsunekko.enricher.KitsunekkoMatcher.rankFolders(folders, titles, limit = 2)
    val ms = (System.nanoTime() - t0) / 1_000_000
    check("2602 folders ranked under 300ms (took ${ms}ms)", ms < 300, "${ms}ms")
    check("exact match still wins", com.kitsunekko.enricher.KitsunekkoMatcher.rankFolders(
        listOf(com.kitsunekko.enricher.KitsunekkoFolder("Frieren", "/a"), com.kitsunekko.enricher.KitsunekkoFolder("Other", "/b")),
        listOf("Sousou no Frieren"), limit = 1
    ).firstOrNull()?.first?.name == "Frieren")
}

private fun testKitsunRootBounded() {
    println("\n>>> testKitsunRootBounded")
    val page = buildString {
        append("<html><body><h1>Index of /subtitles/japanese/</h1>\n")
        append("<a href=\"/dirlist.php?dir=subtitles%2Fjapanese%2FFrieren%2F\"><strong>Frieren</strong></a>\n")
        append("<a href=\"/dirlist.php?dir=subtitles%2Fjapanese%2FJujutsu%20Kaisen%2F\">Jujutsu Kaisen</a>\n")
        append("</body></html>")
    }
    val folders = com.kitsunekko.enricher.KitsunekkoScraper.parseRootFolders(page, maxFolders = 10)
    check("parses both folders", folders.size == 2, folders.toString())
    check("keeps name", folders.any { it.name == "Frieren" }, folders.toString())
    check("keeps href", folders.any { it.path.contains("Jujutsu") }, folders.toString())
    val many = buildString {
        repeat(25) { i -> append("<a href=\"/dirlist.php?dir=subtitles%2Fjapanese%2FAnime$i%2F\">Anime$i</a>\n") }
    }
    check("caps folder count", com.kitsunekko.enricher.KitsunekkoScraper.parseRootFolders(many, maxFolders = 10).size == 10)
    check("empty page no folders", com.kitsunekko.enricher.KitsunekkoScraper.parseRootFolders("", maxFolders = 10).isEmpty())
    check("root cap is bounded", com.subtitlesuite.config.LowRamPolicy.KITSUNEKKO_ROOT_MAX_BYTES in 1..(16 * 1024 * 1024), com.subtitlesuite.config.LowRamPolicy.KITSUNEKKO_ROOT_MAX_BYTES.toString())
    check("folder cap is bounded", com.subtitlesuite.config.LowRamPolicy.KITSUNEKKO_ROOT_MAX_FOLDERS in 1..10000, com.subtitlesuite.config.LowRamPolicy.KITSUNEKKO_ROOT_MAX_FOLDERS.toString())
}

private fun testAiPreAnnounceGate() {
    println("\n>>> testAiPreAnnounceGate")
    val p = com.subtitlesuite.config.LowRamPolicy
    check("no key no endpoint hides AI track", !p.mayPreAnnounceAiTrack(aiEnabled = true, hasApiKey = false, hasCustomUrl = false, hasCachedTranslation = false))
    check("key allows AI track", p.mayPreAnnounceAiTrack(aiEnabled = true, hasApiKey = true, hasCustomUrl = false, hasCachedTranslation = false))
    check("custom endpoint allows AI track", p.mayPreAnnounceAiTrack(aiEnabled = true, hasApiKey = false, hasCustomUrl = true, hasCachedTranslation = false))
    check("cached translation allows AI track", p.mayPreAnnounceAiTrack(aiEnabled = true, hasApiKey = false, hasCustomUrl = false, hasCachedTranslation = true))
    check("ai disabled hides AI track", !p.mayPreAnnounceAiTrack(aiEnabled = false, hasApiKey = true, hasCustomUrl = true, hasCachedTranslation = true))
    val sessionSrc = java.io.File("SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession.kt").readText()
    check("pre-announce is gated", sessionSrc.contains("mayPreAnnounceAiTrack"), "preAnnounceIfNeeded must consult the gate")
    check("missing key cancels the session", sessionSrc.contains("API key is missing") && sessionSrc.contains("cancelSession()"), "a key-less session must be cancelled so the player gets 404 instead of a 60s wait")
}

private fun testPollNeedsUiScan() {
    println("\n>>> testPollNeedsUiScan")
    check("strong always scans", com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = false, sessionActive = false, manualButtonVisible = false, bootGuardActive = false))
    check("lite idle skips", !com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = true, sessionActive = false, manualButtonVisible = false, bootGuardActive = false))
    check("lite session scans", com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = true, sessionActive = true, manualButtonVisible = false, bootGuardActive = false))
    check("lite manual button scans", com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = true, sessionActive = false, manualButtonVisible = true, bootGuardActive = false))
    // During the boot guard nothing may walk the fragment tree on lite, even with a session:
    // that walk is the only main-thread work of ours left in the crash window.
    check("lite boot guard blocks scan", !com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = true, sessionActive = true, manualButtonVisible = true, bootGuardActive = true))
    check("strong boot guard keeps scan", com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(liteMode = false, sessionActive = false, manualButtonVisible = false, bootGuardActive = true))
}

private fun testUiScanGate() {
    println("\n>>> testUiScanGate")
    val flag = java.util.concurrent.atomic.AtomicBoolean(false)
    check("first scan starts", com.subtitlesuite.util.UiScanGate.tryBegin(flag))
    check("second scan refused", !com.subtitlesuite.util.UiScanGate.tryBegin(flag))
    flag.set(false)
    check("starts again after finish", com.subtitlesuite.util.UiScanGate.tryBegin(flag))
}

private fun testMayPreferDuringBoot() {
    println("\n>>> testMayPreferDuringBoot")
    check("strong unchanged", com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = false, bootGuardActive = true))
    check("lite defers during boot", !com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = true, bootGuardActive = true))
    check("lite after boot", com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = true, bootGuardActive = false))
}

private fun testSourceTimeout() {
    println("\n>>> testSourceTimeout")
    check("strong = budget", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(4500L, liteMode = false) == 4500L)
    check("lite keeps a full HTTP window", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(2000L, liteMode = true) >= 6000L)
    check("lite never shortens a bigger budget", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(8000L, liteMode = true) == 8000L)
    check("never negative", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(-5L, liteMode = false) == 0L)
    check("join survives many sources in lite", com.subtitlesuite.config.LowRamPolicy.scrapeJoinBudgetMs(2000L, liteMode = true, sourceCount = 3) >= 6000L)
    check("join covers the source window", com.subtitlesuite.config.LowRamPolicy.scrapeJoinBudgetMs(2000L, liteMode = true, sourceCount = 3) >= com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(2000L, liteMode = true))
    check("join gives the only source its window", com.subtitlesuite.config.LowRamPolicy.scrapeJoinBudgetMs(2000L, liteMode = true, sourceCount = 1) >= 6000L)
    check("join strong unchanged", com.subtitlesuite.config.LowRamPolicy.scrapeJoinBudgetMs(4500L, liteMode = false, sourceCount = 1) == 4500L)
}

private fun testShouldPollManualButton() {
    println("\n>>> testShouldPollManualButton")
    check("strong always polls", com.subtitlesuite.config.LowRamPolicy.shouldPollManualButton(liteMode = false, bootGuardActive = true, playerActive = false))
    check("lite waits during boot", !com.subtitlesuite.config.LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = true, playerActive = true))
    check("lite waits for player", !com.subtitlesuite.config.LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = false, playerActive = false))
    check("lite polls once playing", com.subtitlesuite.config.LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = false, playerActive = true))
}

private fun testShouldDeferEmission() {
    println("\n>>> testShouldDeferEmission")
    check("defers during boot", com.subtitlesuite.config.LowRamPolicy.shouldDeferEmission(bootGuardActive = true, switchEnabled = true))
    check("no defer after boot", !com.subtitlesuite.config.LowRamPolicy.shouldDeferEmission(bootGuardActive = false, switchEnabled = true))
    check("switch off never defers", !com.subtitlesuite.config.LowRamPolicy.shouldDeferEmission(bootGuardActive = true, switchEnabled = false))
}

private fun testWatchdogVerdict() {
    println("\n>>> testWatchdogVerdict")
    check("waits during boot", com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(bootGuardActive = true, playerActive = false, reloadRequested = true) == "wait")
    check("alive when player up", com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = true, reloadRequested = true) == "player:alive")
    check("silent when reload but no player", com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = false, reloadRequested = true) == "player:silent")
    check("idle without reload", com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = false, reloadRequested = false) == "idle")
    check("alive even without reload", com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = true, reloadRequested = false) == "player:alive")
}

private fun testCrashEvidenceSummary() {
    println("\n>>> testCrashEvidenceSummary")
    val trace = "java.lang.OutOfMemoryError: Failed to allocate\n    at com.x.Player.decode(Player.kt:10)\n\n    at com.y.Z.run(Z.kt:3)"
    val sum = com.subtitlesuite.config.CrashEvidence.summarize(trace)
    check("keeps first line", sum.first().contains("OutOfMemoryError"), sum.first())
    check("keeps stack frames", sum.size >= 3, sum.toString())
    check("drops blanks", sum.none { it.isBlank() })
    check("respects cap", com.subtitlesuite.config.CrashEvidence.summarize((1..50).joinToString("\n") { "line$it" }, maxLines = 5).size == 5)
    check("zero cap is empty", com.subtitlesuite.config.CrashEvidence.summarize("a\nb", maxLines = 0).isEmpty())
    check("null is empty", com.subtitlesuite.config.CrashEvidence.summarize(null).isEmpty())
    check("error file path", com.subtitlesuite.config.CrashEvidence.errorFile(java.io.File("/tmp/base")).path.endsWith("last_error"))
}

private fun testRingTrim() {
    println("\n>>> testRingTrim")
    val lines = (1..50).map { "line-$it" }
    val trimmed = SuiteDiagnostics.trimLines(lines, max = 40)
    check("keeps max lines", trimmed.size == 40, trimmed.size.toString())
    check("keeps newest", trimmed.last() == "line-50", trimmed.last())
    check("drops oldest", trimmed.first() == "line-11", trimmed.first())
    check("short input untouched", SuiteDiagnostics.trimLines(listOf("a", "b"), max = 40) == listOf("a", "b"))
    check("empty stays empty", SuiteDiagnostics.trimLines(emptyList(), max = 40).isEmpty())
}

private fun testEffectiveLimits() {
    println("\n>>> testEffectiveLimits")
    check("strong keeps configured chunk", LowRamPolicy.effectiveChunkCues(45) == 45)
    check("lite caps chunk at 25", LowRamPolicy.effectiveChunkCues(45, liteMode = true) == 25)
    check("lite never raises a smaller config", LowRamPolicy.effectiveChunkCues(15, liteMode = true) == 15)
    check("strong keeps configured context", LowRamPolicy.effectiveContextWindow(12) == 12)
    check("lite caps context at 6", LowRamPolicy.effectiveContextWindow(12, liteMode = true) == 6)
}

private fun testDeferredRunnableGuard() {
    println("\n>>> testDeferredRunnableGuard")
    check("same generation runs", LowRamPolicy.shouldRunDeferred(capturedGeneration = 7, currentGeneration = 7, autoSwitchEnabled = true))
    check("new media cancels old deferred runnable", !LowRamPolicy.shouldRunDeferred(capturedGeneration = 7, currentGeneration = 8, autoSwitchEnabled = true))
    check("auto switch off cancels deferred runnable", !LowRamPolicy.shouldRunDeferred(capturedGeneration = 7, currentGeneration = 7, autoSwitchEnabled = false))
}

private fun testPruneNeverDropsLive() {
    println("\n>>> testPruneNeverDropsLive")
    val keys = mapOf("live1" to false, "dead1" to true, "live2" to false, "dead2" to true)
    val drop = LowRamPolicy.keysToDrop(keys, max = 1)
    check("only cancelled dropped", drop.toSet() == setOf("dead1", "dead2"), drop.toString())
    check("live sessions survive over-limit", keys.keys.count { it !in drop } == 2, drop.toString())
    check("no cancelled -> nothing dropped", LowRamPolicy.keysToDrop(mapOf("a" to false, "b" to false), max = 0).isEmpty())
}

private fun testReadAtMostDoesNotOverconsume() {
    println("\n>>> testReadAtMostDoesNotOverconsume")
    val data = ByteArray(100) { it.toByte() }
    val stream = ByteArrayInputStream(data)
    val read = BoundedReads.readAtMost(stream, maxBytes = 10)
    check("reads exactly cap", read.size == 10, read.size.toString())
    check("stream positioned at cap", stream.read() == data[10].toInt(), "next byte should be index 10")
}

fun main() {
    println("=== Suite Switches & Low-RAM Tests ===")
    try {
        testProfileStrongDefaults()
        testProfileLite()
        testSuggestLiteMode()
        testEffectiveLimits()
        testDeferredRunnableGuard()
        testPruneNeverDropsLive()
        testReadAtMostDoesNotOverconsume()
        testSuiteConfigDefaults()
        testAnySubtitleSourceEnabled()
        testBoundedReadsCaps()
        testBoundedReadsEmpty()
        testOomGuardReturnsNull()
        testShouldReloadPlayer()
        testBootWindowDeferral()
        testUiStateCacheTtl()
        testPruneSessions()
        testSharedMapperIsSingleton()
        testRingTrim()
        testCrashEvidenceSummary()
        testDecodeStageOrder()
        testWatchdogVerdict()
        testShouldDeferEmission()
        testShouldPollManualButton()
        testSourceTimeout()
        testMayPreferDuringBoot()
        testUiScanGate()
        testPollNeedsUiScan()
        testMemoryEvidence()
        testRssEvidence()
        testKitsunRootBounded()
        testKitsunMatchScales()
        testAiPreAnnounceGate()
        testLocalServerPolicy()
        testShouldCancelIdleSession()
        testFolderCacheSize()
        testAnime47SubtitleHeaders()
        testCrashEvidenceExplain()
        testSharedHttpReusesClients()
        testCacheEntries()
        testScrapeStageOrder()
        testHudThrottle()
        testWatchdogKeepsWatching()
        testTrackQueueBound()
        testDeferDecision()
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
    println("ALL SUITE SWITCHES & LOW RAM TESTS PASSED")
    System.exit(0)
}
