# Anime47 Timeout/Breadcrumbs + Boot-Window Defense Implementation Plan

> **For agentic workers:** Same conventions as earlier plans: TDD per task, one commit per task, ledger in `.superpowers/sdd/`.
> The user explicitly asked to skip the whole-branch review step this round; suites stay mandatory.

**Goal:** Make Anime47 subtitles appear reliably when it is the only source (or slow), and narrow the silent-death window after `handoff:done` with evidence and lite-mode load reduction.

**Architecture:** Evidence from the v3 TV run: (1) `anime47:api-fail episodes` - the episode list call returned empty (token / HTTP / parse are indistinguishable today); (2) `src:timeout anime47` at the 2 s lite source timeout while every Anime47 HTTP call allows 10 s, so a slow-but-healthy scrape is killed, and the cancelled block keeps running until its IO call returns (the `src:done n=0` printed after the timeout mark); (3) the crash log still ends at `handoff:done` with no Java exception - a process kill or native crash during player boot - so this round records what happens in that window and lowers lite-mode boot load.

**Tech Stack:** Kotlin 2.1.0 (CLI kotlinc), CloudStream plugin API 4.9, OkHttp, Android Handler/Looper.

**Spec / evidence:** prior plans `docs/superpowers/plans/2026-12-21-low-ram-stability-and-switches.md`, `docs/superpowers/plans/2026-12-22-handoff-crash-followup.md`, `docs/superpowers/plans/2026-12-22-a9-crash-anime47-headers.md`. New TV log (v3): `sources:done 4933ms -> handoff:done` then nothing; Anime47-only runs with `anime47:0 tracks`, `src:timeout anime47`, `anime47:api-fail episodes`, and one `anime47:2 tracks` success at 1187 ms.

## Global Constraints

- Strong devices keep today's behavior; every new knob is a no-op when lite mode is off.
- Anything that deepens behavior gets a switch in `SuiteConfig` + `SuiteSwitchesDialog`, or is a budget knob under lite mode.
- `SubtitleSuitePlugin` work stays on `Dispatchers.IO`; main-thread runnables are fully guarded.
- No new dependencies. Kotlin 2.1.0, jvm-target 11, min API 21.
- Work continues on `feat/handoff-crash-followup`.
- `compile_all_kt.py`, `run_suite_switches_test.py`, `run_kotlin_e2e.py` must stay green after every task; `run_cache_adversarial_stress.py`, packaging and audit run before the release task.
- No whole-branch reviewer subagent this round (user request); self-review the diff.

## Review Focus

- Source timeout shorter than the source's own HTTP timeout -> healthy scrape killed; cancellation not propagated by blocking IO.
- Empty episode list for one anime but not another -> token vs HTTP vs parse.
- Silent death after handoff: what is recorded between `handoff:done` and the first emitted track.
- Lite mode reducing player-boot load without changing strong behavior.

---

## Task 1: Anime47-only lite budget is not shorter than one HTTP call

**Why:** The lite scrape budget is 2000 ms while every Anime47 HTTP call allows 10 s; `src:timeout anime47` then `src:done anime47 n=0` proves the block was killed and kept running. The total budget must still cap the whole scrape, but it must exceed one HTTP timeout or every slow call is guaranteed to be cut.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt` (`sourceTimeoutMs` call site)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.sourceTimeoutMs(scrapeBudgetMs: Long, liteMode: Boolean): Long` = `if (liteMode) maxOf(scrapeBudgetMs, 6000L) else scrapeBudgetMs`.
  (One HTTP call may take up to 10 s in the worst case, but the outer join still caps the total scrape; 6 s covers a search + episodes round trip on a slow TV.)

- [ ] **Step 1: Write the failing test** - replace `testSourceTimeout`:

```kotlin
private fun testSourceTimeout() {
    println("\n>>> testSourceTimeout")
    check("strong = budget", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(4500L, liteMode = false) == 4500L)
    check("lite keeps a full HTTP window", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(2000L, liteMode = true) >= 6000L)
    check("lite never shortens a bigger budget", com.subtitlesuite.config.LowRamPolicy.sourceTimeoutMs(8000L, liteMode = true) == 8000L)
}
```

- [ ] **Step 2: Run to verify it fails** - `python3 tests/run_suite_switches_test.py` -> compile error (arity mismatch).

- [ ] **Step 3: Implement** the two-arg `sourceTimeoutMs`; at the call site pass `liteMode = SuiteConfig.liteModeEnabled`.

- [ ] **Step 4: Run tests + compile** - switches suite 0 FAILED; `compile_all_kt.py` exit 0.

- [ ] **Step 5: Commit** `fix(scrape): give a slow source one full HTTP window on lite devices`

---

## Task 2: Anime47 early returns say why they are empty

**Why:** `anime47:api-fail episodes` is one mark for token-missing, HTTP error, and parse failure. The next TV report must localize it without logcat.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt` (`getEpisodes`, `getEpisodeSubtitles`)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt` (`scrapeStageOrder`)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.scrapeStageOrder()` also lists `"anime47:no-token"`, `"anime47:http-"`, `"anime47:parse-fail"`, `"anime47:watch-empty"`.
- Marks: `getEpisodes` -> `anime47:no-token` when `getValidToken()` is null; on non-success `anime47:http-<code> episodes`; when the parsed list is empty `anime47:parse-fail episodes`; `getEpisodeSubtitles` -> `anime47:no-token`, `anime47:http-<code> watch`, `anime47:watch-empty` when the payload has no streams.

- [ ] **Step 1: Write the failing test** - `testScrapeStageOrder` already reads every stage from `scrapeStageOrder()`; add the four new prefixes there and run: fails because the sources do not contain them.
- [ ] **Step 2: Run to verify it fails** - switches suite fails on the first missing mark.
- [ ] **Step 3: Implement** the marks (each is a one-line `SuiteDiagnostics.mark` before the existing `return emptyList()`), keeping the old `anime47:api-fail episodes` mark for compatibility.
- [ ] **Step 4: Run tests + compile**.
- [ ] **Step 5: Commit** `feat(diag): localize Anime47 empty results to token, HTTP or parse`

---

## Task 3: The boot window is recorded until the first track or the guard end

**Why:** Every crash log ends at `handoff:done`. Nothing records whether the player fragment ever appeared, whether the deferred drain ran, or whether an AI track was emitted. A process kill then leaves no trace of what was in flight.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt` (watchdog loop)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt` (`gatedSubtitleCallback`)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.watchdogVerdict(...)` unchanged, plus `decodeStageOrder()` also lists `"drain:run"`, `"drain:drop"`, `"player:seen"`.
- Marks: the watchdog records `player:seen` once when the player fragment first becomes active during a boot window; the drain records `drain:run n=<size>` before delivering and `drain:drop` when discarding.

- [ ] **Step 1: Write the failing test** - extend `testDecodeStageOrder`'s list source check to the three new marks (the existing source-scan test covers them once added to `decodeStageOrder`).
- [ ] **Step 2: Run to verify it fails**.
- [ ] **Step 3: Implement** the marks (guarded one-liners), keep the watchdog transition de-duplication (`lastVerdict`).
- [ ] **Step 4: Run tests + compile**.
- [ ] **Step 5: Commit** `feat(diag): record player appearance and deferred drain inside the boot window`

---

## Task 4: Lite mode never reloads the player for track preference during boot

**Why:** The player-boot crash has no stack trace; the one action CloudStream and this extension both perform in that window is `reloadPlayer` (release + rebuild ExoPlayer) right after the first decode starts. On a 1 GB A9 that rebuild is the largest allocation spike we control. Strong devices keep auto-switch; lite devices only add the track to the list and never prefer/reload while the boot guard is open (a later manual selection still works).

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/PlayerSubtitleBridge.kt` (`addAndPrefer`)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.mayPreferTrackDuringBoot(liteMode: Boolean, bootGuardActive: Boolean): Boolean` = `!(liteMode && bootGuardActive)`.

- [ ] **Step 1: Write the failing test**:

```kotlin
private fun testMayPreferDuringBoot() {
    println("\n>>> testMayPreferDuringBoot")
    check("strong unchanged", com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = false, bootGuardActive = true))
    check("lite defers during boot", !com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = true, bootGuardActive = true))
    check("lite after boot", com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(liteMode = true, bootGuardActive = false))
}
```

- [ ] **Step 2: Run to verify it fails**.
- [ ] **Step 3: Implement**: in `addAndPrefer`, after the track is added to the subtitle list (`prefer:add`), if `!mayPreferTrackDuringBoot(lite, bootGuardActive())` record `prefer:deferred` and return without setActiveSubtitles/setPreferredSubtitles/reloadPlayer.
- [ ] **Step 4: Run tests + compile**.
- [ ] **Step 5: Commit** `fix(player): no track preference reload during boot on lite devices`

---

## Task 5: Rebuild the TV repo (version 4)

- [ ] `PLUGIN_VERSION = 4` in `SubtitleSuiteEnricher/build_plugin.py`.
- [ ] `bash make_feat_test_repo.sh` -> prints version 4.
- [ ] Full gates: `compile_all_kt.py`, `run_kotlin_e2e.py`, `run_suite_switches_test.py`, `run_cache_adversarial_stress.py`, `test_packaging_boundary.py`, `audit_packaging_and_parity.py`.
- [ ] Commit and push `feat/handoff-crash-followup`.

## What to tell the user after installing v4

1. Anime47-only: the log now says whether the episode call had no token, an HTTP error (with code), a parse failure, or an empty watch payload, and the 6 s source window no longer cuts one HTTP call.
2. If it still dies after `handoff:done`, the log now shows `player:seen` / `drain:run n=..` when they happened; the last mark is the exact stage.
3. Lite mode no longer reloads the player during boot, so the first seconds after handoff are much lighter on the A9.
