# A9 Crash Under Full Switches + Anime47 Subtitles Missing Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the Android 9 / 1 GB TV survive playback with every switch on, and make Anime47 subtitles actually reach the player when only that source is on.

**Architecture:** Three fronts. (1) Evidence: the A9 crash produced no safe-mode dialog and no `last_error`, so it is a process kill (LMK/OOM) or a native crash, not a Kotlin exception - the diagnostics must now distinguish those, and every memory holder in the plugin gets a lite budget. (2) Deferred-emission correctness: tracks queued during scraping are currently discarded because the media generation is bumped at handoff; the generation is captured when the queue starts, and the drain re-checks it. (3) Anime47: subtitle tracks are emitted without the Origin/Referer headers the scraper itself uses, and the scrape chain has no breadcrumbs, so a failed download is invisible.

**Tech Stack:** Kotlin 2.1.0 (CLI kotlinc), CloudStream plugin API 4.9, OkHttp, Jackson, Android Handler/Looper. Tests: plain Kotlin mains compiled by Python runners on the JVM.

**Spec:** This plan is the third round on `feat/handoff-crash-followup`. Prior plans: `docs/superpowers/plans/2026-12-21-low-ram-stability-and-switches.md`, `docs/superpowers/plans/2026-12-22-handoff-crash-followup.md`. New evidence: full-switch run on the A9 TV logs `loadLinks:start -> sources:start -> sources:done 4579ms -> handoff -> handoff:done` then process death with **no safe-mode dialog and an empty crash record**; an Android 14 / 2 GB box runs the same APK smoothly; Anime47 alone plays the video but shows no subtitles.

## Global Constraints

- Strong devices keep current behavior: every new gate is a no-op when lite mode is off and the player is booted.
- Anything that deepens behavior gets a switch in `SuiteConfig` + `SuiteSwitchesDialog` (reuse the existing "Chế độ nhẹ" switch for budget knobs).
- Never touch FragmentManager or Views off the main thread.
- `SubtitleSuitePlugin` runs on its own `Dispatchers.IO` scope; every main-thread runnable is fully try/catch guarded.
- No new dependencies. Kotlin 2.1.0, jvm-target 11, Android min API 21.
- All work continues on `feat/handoff-crash-followup`.
- Runners `compile_all_kt.py`, `run_suite_switches_test.py`, `run_kotlin_e2e.py` must stay green after every task; never claim success without their output.

## Review Focus

- A media generation bumped at handoff while a drain for tracks queued during scraping is pending -> queued Anime47 tracks silently dropped.
- Anime47 subtitle URLs served by a CDN that requires the same Origin/Referer the API uses -> 403 and "no subtitles".
- Memory held between episodes on a 1 GB device: per-session OkHttp clients, Anime47/Stremio/Kitsunekko caches, the character-profile core cache, the base64 media payload copies.
- A process killed by LMK leaves no `last_error`; diagnostics must say so instead of showing nothing.
- Native codec death (hardware HEVC on A9) is invisible to the JVM; the log must distinguish "player started" from "player never started".
- Exceptions thrown on main by the overlay/HUD while the player boots.

---

## Task 1: Anime47 tracks carry the headers CloudStream needs to download them

**Why:** `Anime47Provider.loadLinks` and `Anime47Scraper.getEpisodeSubtitles` emit `SubtitleFile(lang, url)` with no headers. CloudStream turns `SubtitleFile.headers` into the media3 `HttpDataSource` headers of the subtitle source (`CS3IPlayer.getSubSources` reads `SubtitleData.getHeaders()`), so a CDN that checks Origin/Referer rejects the download and the track never appears. The scraper already sends `Anime47Auth.defaultHeaders()` to the API; the subtitle CDN needs the same.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt` (`startSourcesFor`, the anime47 branch)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Provider.kt` (its own `loadLinks`)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `Anime47Auth.subtitleHeaders(): Map<String, String>` = `defaultHeaders()` (Origin, Referer; no Authorization - the CDN does not need the bearer token and it must not leak to it).

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testAnime47SubtitleHeaders() {
    println("\n>>> testAnime47SubtitleHeaders")
    val headers = com.anime47.enricher.Anime47Auth.subtitleHeaders()
    check("has referer", headers.keys.any { it.equals("Referer", ignoreCase = true) }, headers.toString())
    check("has origin", headers.keys.any { it.equals("Origin", ignoreCase = true) }, headers.toString())
    check("no bearer token", headers.keys.none { it.equals("Authorization", ignoreCase = true) }, headers.toString())
}
```

Add `testAnime47SubtitleHeaders()` to `main()`.

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'subtitleHeaders'`.

- [ ] **Step 3: Implement**

  - `Anime47Auth.subtitleHeaders()` returns `defaultHeaders()` (which already omits Authorization when `token` is null).
  - In `SubtitleEnrichedMainAPI.startSourcesFor`, the anime47 branch becomes:
    ```kotlin
    ).map { track -> SubtitleFile(lang = track.label, url = track.url).apply { headers = Anime47Auth.subtitleHeaders() } }
    ```
  - In `Anime47Provider.loadLinks`, pass `.apply { headers = Anime47Auth.subtitleHeaders() }` on the emitted `SubtitleFile`.
  - Mark the chain: `SuiteDiagnostics.mark("anime47:${tracks.size} tracks")` right after the fetch returns in the anime47 branch.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(anime47): pass Origin/Referer headers with subtitle tracks"
```

---

## Task 2: Deferred emission never drops tracks that belong to the current video

**Why:** `gatedSubtitleCallback` captures `generationAtSchedule` from `PlayerSubtitleBridge.currentGeneration()`, but `markNewMediaGeneration()` runs at handoff - *after* the sources settle. A track queued during scraping (the normal Anime47 case) is therefore paired with the old generation and the drain discards it as "belongs to a finished video". The generation must be captured when the queue starts filling for the current media, not at drain time.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt` (pure decision)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Replaces `drainAction(bootGuardActive, capturedGeneration, currentGeneration)` with:
  `deferDecision(bootGuardActive: Boolean, queuedGeneration: Long, currentGeneration: Long, pendingNewMedia: Boolean): String`
  - `"repost"` when `bootGuardActive`
  - `"drain"` when `pendingNewMedia` (the handoff for the same video bumps the generation after queueing; queued tracks are still current)
  - `"drop"` when `queuedGeneration != currentGeneration`
  - `"drain"` otherwise
- `SubtitleEnrichedMainAPI` captures `generationAtSchedule` once when the first track is queued for a drain cycle, and passes `pendingNewMedia = bootGuardActive()`'s sibling flag `deferringForCurrentMedia` (true while the boot guard for this handoff is still open).

- [ ] **Step 1: Write the failing test** (replace `testDrainAction`)

```kotlin
private fun testDeferDecision() {
    println("\n>>> testDeferDecision")
    check("reposts while guard active", LowRamPolicy.deferDecision(bootGuardActive = true, queuedGeneration = 3, currentGeneration = 4, pendingNewMedia = false) == "repost")
    check("drains across the handoff bump", LowRamPolicy.deferDecision(bootGuardActive = false, queuedGeneration = 3, currentGeneration = 4, pendingNewMedia = true) == "drain")
    check("drops stale media", LowRamPolicy.deferDecision(bootGuardActive = false, queuedGeneration = 3, currentGeneration = 5, pendingNewMedia = false) == "drop")
    check("drains same generation", LowRamPolicy.deferDecision(bootGuardActive = false, queuedGeneration = 3, currentGeneration = 3, pendingNewMedia = false) == "drain")
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'deferDecision'`.

- [ ] **Step 3: Implement**

  - `LowRamPolicy.deferDecision` exactly as the Interfaces block (delete `drainAction`).
  - In `gatedSubtitleCallback`: `generationAtSchedule` is set only when `queue.size == 0` before the offer (i.e. a new batch starts), and the drain calls `deferDecision(bootGuardActive = PlayerSubtitleBridge.bootGuardActive(), queuedGeneration = generationAtSchedule.get(), currentGeneration = PlayerSubtitleBridge.currentGeneration(), pendingNewMedia = deferRequestedForCurrentHandoff())`.
  - Add `PlayerSubtitleBridge.deferRequestedForCurrentHandoff(): Boolean` = `bootGuardActive()` (the handoff guard is open exactly while the current video is still booting).

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(player): keep tracks queued during scraping for the current video"
```

---

## Task 3: Diagnostics that explain a silent kill

**Why:** After the A9 crash the viewer showed "không có" for the crash record. A process killed by LMK/OOM or a native codec crash writes no `last_error`, so the viewer must say that explicitly and include the runtime facts that separate the cases (heap max/used, lite mode, switches, guard state, whether the player ever came up). Without it, every report is ambiguous.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/CrashEvidence.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/ui/SuiteSwitchesDialog.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `CrashEvidence.runtimeSummary(maxHeapMb: Long, usedHeapMb: Long, liteMode: Boolean, diagnosticsEnabled: Boolean, bootGuardActive: Boolean): String` → one line each, `"heap=$usedHeapMb/$maxHeapMb MB"`, `"lite=$liteMode"`, `"diag=$diagnosticsEnabled"`, `"bootGuard=$bootGuardActive"`.
- Produces: `CrashEvidence.explainMissing(text: String?): String` → `"không có (process bị kill hoặc crash native - không phải exception Java)"` when `text` is null/blank, else `summarize(text).joinToString("\n")`.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testCrashEvidenceExplain() {
    println("\n>>> testCrashEvidenceExplain")
    check("missing says killed/native", com.subtitlesuite.config.CrashEvidence.explainMissing(null).contains("kill"))
    check("blank says killed/native", com.subtitlesuite.config.CrashEvidence.explainMissing("  ").contains("native"))
    check("present is summarized", com.subtitlesuite.config.CrashEvidence.explainMissing("java.lang.IllegalStateException: x\n  at a.b(C.kt:1)").startsWith("java.lang.IllegalStateException"))
    val summary = com.subtitlesuite.config.CrashEvidence.runtimeSummary(192, 130, true, true, false)
    check("summary has heap", summary.contains("130/192"), summary)
    check("summary has lite", summary.contains("lite=true"), summary)
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'explainMissing'`.

- [ ] **Step 3: Implement** both functions (pure string work) and in the diagnostics viewer replace the crash section body with `CrashEvidence.explainMissing(inMemory)` plus a first line `CrashEvidence.runtimeSummary(Runtime.getRuntime().maxMemory() / 1048576, (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576, SuiteConfig.liteModeEnabled, SuiteConfig.diagnosticsEnabled, PlayerSubtitleBridge.bootGuardActive())`.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "feat(diag): explain silent process kills and show runtime facts"
```

---

## Task 4: One shared OkHttp client for the session's network work

**Why:** Each `AITranslationSession` builds its own `OkHttpClient` (fallback client) and `AITranslationClient` builds more per call; every OkHttp client owns a connection pool and a dispatcher executor. Across episodes on a 1 GB device that is several thread/MB leaks invisible to the JVM heap. Share one client for the session-level fetches.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession.kt` (the lazy `fallbackClient`)
- Create: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/util/SharedHttp.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `object SharedHttp { fun client(readTimeoutSec: Long): okhttp3.OkHttpClient }` - one cached client per distinct read timeout (keyed map, max 4 entries), each with `connectTimeout(15s)`, `followRedirects(true)`, `followSslRedirects(true)`.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testSharedHttpReusesClients() {
    println("\n>>> testSharedHttpReusesClients")
    val a = com.subtitlesuite.util.SharedHttp.client(20)
    val b = com.subtitlesuite.util.SharedHttp.client(20)
    val c = com.subtitlesuite.util.SharedHttp.client(60)
    check("same timeout same client", a === b)
    check("different timeout different client", a !== c)
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'SharedHttp'`.

- [ ] **Step 3: Implement** `SharedHttp` (synchronized `LinkedHashMap<Long, OkHttpClient>` with `removeEldestEntry` at 4) and replace the session's `fallbackClient` lazy body with `SharedHttp.client(20)`.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "perf(session): share one OkHttp client per timeout"
```

---

## Task 5: Lite profile shrinks the source caches

**Why:** On a 1 GB TV the three scrapers keep up to 128 Anime47 subtitle lists, 64 search results, 64 episode lists, 16 Kitsunekko HTML pages, 128 Stremio results and the character-profile core cache in RAM at once - all while the player is booting. Lite mode must cap them; strong keeps today's sizes.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/stremio/subenricher/StremioSubScraper.kt` (result cache size constant)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/profile/CharacterProfileManager.kt` (core cache cap)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.sourceCacheScale(liteMode: Boolean): Int` → 1 (strong) / 3 (lite, i.e. divide by 3, never below 8 entries).
- Produces: `LowRamPolicy.cacheEntries(base: Int, liteMode: Boolean): Int` = `if (liteMode) (base / 3).coerceAtLeast(8) else base`; producers call it at init with 128/64/16/128.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testCacheEntries() {
    println("\n>>> testCacheEntries")
    check("strong unchanged", LowRamPolicy.cacheEntries(128, false) == 128)
    check("lite divides", LowRamPolicy.cacheEntries(128, true) == 42)
    check("lite floor", LowRamPolicy.cacheEntries(16, true) == 8)
    check("scale strong", LowRamPolicy.sourceCacheScale(false) == 1)
    check("scale lite", LowRamPolicy.sourceCacheScale(true) == 3)
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'cacheEntries'`.

- [ ] **Step 3: Implement** both policy functions; in `Anime47Scraper`/`StremioSubScraper`/`CharacterProfileManager` replace the hardcoded capacities with `LowRamPolicy.cacheEntries(base, SuiteConfig.liteModeEnabled)` where the map is constructed (or resize in `init`, only while empty, as done for Kitsunekko).

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "perf(lite): shrink source caches on constrained devices"
```

---

## Task 6: Breadcrumbs across the scrape chain

**Why:** The Anime47-only run showed a video but no subtitle and the log had nothing between `sources:start` and `sources:done`. Every source must record what it found (or why it found nothing) so the next TV report localizes the failure: search miss, episode miss, API failure, or track found.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt` (assert the marks exist in the sources, same technique as `testDecodeStageOrder`)

**Interfaces:**
- Produces: `LowRamPolicy.scrapeStageOrder(): List<String>` = `["anime47:", "kitsun:", "stremio:", "src:timeout", "src:fail"]`.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testScrapeStageOrder() {
    println("\n>>> testScrapeStageOrder")
    val srcRoot = java.io.File("SubtitleSuiteEnricher/src/main/kotlin")
    val allSrc = srcRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
        .joinToString("\n") { it.readText() }
    for (stage in LowRamPolicy.scrapeStageOrder()) {
        check("scrape stage emitted: $stage", allSrc.contains("\"$stage"))
    }
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: fails on the first missing mark (`kitsun:` / `stremio:` / `src:timeout` are not emitted yet).

- [ ] **Step 3: Implement** the marks:
  - `SubtitleEnrichedMainAPI.startSource`: on timeout `mark("src:timeout $sourceName")`, on failure `mark("src:fail $sourceName ${t.javaClass.simpleName}")`, after a successful block `mark("src:done $sourceName n=${tracks.size}")`.
  - Anime47 branch: `mark("anime47:${tracks.size}")`; `Anime47Scraper.fetchSubtitlesForMedia` marks `anime47:search-miss`, `anime47:ep-miss`, `anime47:api-fail` at its early returns (guard with `SuiteDiagnostics.mark` which is a no-op when disabled).
  - Kitsunekko branch: `mark("kitsun:${tracks.size}")`; Stremio branch: `mark("stremio:${tracks.size}")`.
  - `LowRamPolicy.scrapeStageOrder()` lists exactly the prefixes above.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "feat(diag): breadcrumb each subtitle source outcome"
```

---

## Task 7: HUD and overlay never crash the player

**Why:** `TranslationProgressHUD.show` and `ManualTranslationButton.ensureView` add views to the decor view and are called from IO coroutines while the player is booting; on the A9 they are the only main-thread UI mutation in the crash window. A `BadTokenException`/`IllegalStateException` thrown inside `runOnMainThread` is caught, but the *call site* in `AITranslationSession` multiplies the chances (every chunk updates the HUD). Everything must be guarded and the HUD must be throttled.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/TranslationProgressHUD.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/ManualTranslationButton.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession.kt` (HUD update call sites)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.hudUpdateIntervalMs(liteMode: Boolean): Long` → 0 (strong, every update) / 1000 (lite, at most one UI update per second).
- Produces: `TranslationProgressHUD.shouldAcceptUpdate(lastUpdateMs: Long, nowMs: Long, intervalMs: Long): Boolean` = `nowMs - lastUpdateMs >= intervalMs` (pure, testable).

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testHudThrottle() {
    println("\n>>> testHudThrottle")
    check("strong every update", LowRamPolicy.hudUpdateIntervalMs(false) == 0L)
    check("lite throttled", LowRamPolicy.hudUpdateIntervalMs(true) == 1000L)
    check("accepts after interval", com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD.shouldAcceptUpdate(1000, 2001, 1000))
    check("rejects inside interval", !com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD.shouldAcceptUpdate(1000, 1500, 1000))
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'hudUpdateIntervalMs'`.

- [ ] **Step 3: Implement**

  - `hudUpdateIntervalMs` and `shouldAcceptUpdate` as specified.
  - `TranslationProgressHUD.updateProgress`/`updateStatus`: keep `@Volatile private var lastUiUpdateMs`; return early unless `shouldAcceptUpdate(lastUiUpdateMs, SystemClock.uptimeMillis(), LowRamPolicy.hudUpdateIntervalMs(SuiteConfig.liteModeEnabled))`; set it when posting.
  - `ManualTranslationButton.ensureView`: wrap the whole body's view creation in the existing try/catch (already) and add `if (activity.isFinishing || activity.isDestroyed) return null` at the top.
  - `TranslationProgressHUD.show`: add `if (act.isDestroyed) return` next to the `isFinishing` check.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → exit 0.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(hud): throttle and guard overlay updates on lite devices"
```

---

## Task 8: Rebuild and republish the TV repo (version 3)

**Why:** The TV installs from `feat-test/`; the current artifact there is version 2.

**Files:**
- Modify: `SubtitleSuiteEnricher/build_plugin.py` (`PLUGIN_VERSION = 3`)
- Regenerate: `feat-test/` via `bash make_feat_test_repo.sh`

- [ ] **Step 1:** Set `PLUGIN_VERSION = 3`.
- [ ] **Step 2:** `bash make_feat_test_repo.sh` → prints `version 3`.
- [ ] **Step 3:** `python3 tests/test_packaging_boundary.py && python3 tests/audit_packaging_and_parity.py` → both exit 0.
- [ ] **Step 4:** Commit and push.

```bash
git add -A SubtitleSuiteEnricher feat-test dist plugins.json repo.json
git commit -m "chore(release): bump to v3 and republish the feat-test TV repo"
git push origin feat/handoff-crash-followup
```

---

## Task 9: Full verification gate

- [ ] `python3 tests/compile_all_kt.py` → exit 0
- [ ] `python3 tests/run_kotlin_e2e.py` → all passed
- [ ] `python3 tests/run_suite_switches_test.py` → 0 FAILED
- [ ] `python3 tests/run_cache_adversarial_stress.py` → 36 PASSED, 0 FAILED
- [ ] `python3 tests/test_packaging_boundary.py` → exit 0
- [ ] `python3 tests/audit_packaging_and_parity.py` → exit 0
- [ ] `python3 SubtitleSuiteEnricher/build_plugin.py` → exit 0
- [ ] Commit regenerated artifacts when the tree is not clean.

---

## What to tell the user after installing v3

1. On the A9: enable "Ghi chẩn đoán", reproduce once. Reopen the app: if safe mode appears, send the crash text; otherwise open the diagnostics viewer and send the whole block (it now includes heap and runtime facts plus per-source marks).
2. Test Anime47 alone again: the log should now show `anime47:<n>` (or a miss reason) and the track should appear with the correct headers.
3. If it still dies, the log now distinguishes: `player:silent` (player never started) vs no further mark at all (process killed) vs a `last_error` (Java exception).
