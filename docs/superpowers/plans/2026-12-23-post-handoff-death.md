# Post-Handoff Death + Cancellation Bug Implementation Plan

> Same conventions: TDD per task, one commit per task, no whole-branch reviewer this round (user request).

**Evidence (v4 TV run, A9 1 GB, lite=true):**
`handoff:done 00:10:16.255` -> `player:seen 00:10:17.106` -> process gone (next `plugin:load` 00:11:02). No `drain:run`, `prefer:*` (no tracks existed: `anime47:0 tracks`), no `player:alive`, no Java exception, `heap=33/512 MB` when the viewer reopened.
Also: `anime47:parse-fail watch` followed by `JobCancellationException` - a cancelled scrape is recorded as a parse failure, and the block keeps running after cancellation.

**Root-cause reading:**
1. `Anime47Scraper` catches `Throwable` (including `CancellationException`) and converts it into an empty result with a misleading mark; cooperative cancellation is swallowed.
2. After `player:seen` the process dies silently. In that window the extension keeps doing periodic main-thread work (poller 2.5 s + watchdog 3 s, each a full FragmentManager/view walk that can be posted twice while one scan is in flight), exactly while the player decodes. Heap numbers exclude the native codec, so an LMK/native OOM kill cannot be excluded; every unnecessary main-thread allocation in that window is a candidate.

**Tasks:**
1. `Anime47Scraper`: rethrow `CancellationException`; cancellation is never a `parse-fail` mark. Mark `anime47:cancelled` instead (in `scrapeStageOrder`).
2. `PlayerSubtitleBridge.readPlayerUiStateCooperative`: in-flight `AtomicBoolean` so at most one main-thread scan is pending.
3. Poller: on lite, skip the UI scan entirely when no AI session/HUD/manual button is active; record `poll:on`/`poll:off` transitions only. Strong devices unchanged.
4. Watchdog: record `player:left` when the player fragment disappears after `player:seen`.
5. Build v5, run full gates, push.

## Task 1: cancellation is not a parse failure

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `scrapeStageOrder()` adds `"anime47:cancelled"`.

- [ ] **Step 1:** add the prefix to `testScrapeStageOrder`'s expected list (via `scrapeStageOrder`) - RED.
- [ ] **Step 2:** run `python3 tests/run_suite_switches_test.py` -> FAIL on `anime47:cancelled`.
- [ ] **Step 3:** in both `getEpisodes` and `getEpisodeSubtitles` add `catch (e: CancellationException) { SuiteDiagnostics.mark("anime47:cancelled"); throw e }` before `catch (e: Throwable)`; import `kotlinx.coroutines.CancellationException`.
- [ ] **Step 4:** suites + `compile_all_kt.py` green.
- [ ] **Step 5:** commit `fix(anime47): never swallow cancellation as a parse failure`.

## Task 2: at most one pending UI scan

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/PlayerSubtitleBridge.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `PlayerSubtitleBridge.tryBeginUiScan(state: AtomicBoolean): Boolean` = `state.compareAndSet(false, true)` (pure helper, tested on a plain `AtomicBoolean`).

- [ ] **Step 1:** test: first `tryBeginUiScan` true, second false, after `set(false)` true again - RED.
- [ ] **Step 2:** run -> unresolved reference.
- [ ] **Step 3:** add `private val uiScanInFlight = AtomicBoolean(false)`; implement `UiScanFlag`-style helper as a top-level `fun tryBeginUiScan(state: java.util.concurrent.atomic.AtomicBoolean): Boolean = state.compareAndSet(false, true)` in `com.subtitlesuite.util` (`UiScanGate.kt`); in `readPlayerUiStateCooperative` post only when `tryBeginUiScan`, and reset it inside the posted runnable (`finally { uiScanInFlight.set(false) }`).
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `perf(player): never queue two UI scans at once`.

## Task 3: lite poller is idle without an AI session

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `LowRamPolicy.pollNeedsUiScan(liteMode: Boolean, sessionActive: Boolean, manualButtonVisible: Boolean): Boolean` = `!liteMode || sessionActive || manualButtonVisible`.

- [ ] **Step 1:** tests: strong always true; lite idle false; lite with session true; lite with manual button true - RED.
- [ ] **Step 2:** run -> unresolved.
- [ ] **Step 3:** in the poller loop compute `sessionActive = AISubtitleInterceptor.activeSession != null || TranslationProgressHUD` is showing (add `TranslationProgressHUD.isShowing()` reading `hudViewRef?.get() != null`) and `manualButtonVisible = ManualTranslationButton.isFastPollNeeded()`; when `!pollNeedsUiScan(...)` skip `readPlayerUiStateCooperative()` and `sync()`, record a `poll:off` mark only on transition (remember last state), `poll:on` on the other transition, then `delay(profile.pollIntervalMs)`.
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `perf(poller): skip UI scans on lite devices without an active AI session`.

## Task 4: the log records the player leaving

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

- [ ] **Step 1:** extend `testWatchdogKeepsWatching`: the watchdog body must contain `"player:left"` after `"player:seen"` handling - RED.
- [ ] **Step 2:** run -> FAIL.
- [ ] **Step 3:** in the watchdog, when `playerSeen && !active && guardActive` record `player:left` once (and reset `playerSeen`).
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `feat(diag): record the player disappearing after it was seen`.

## Task 5: v5 release

- [ ] `PLUGIN_VERSION = 5`; `bash make_feat_test_repo.sh`; all gates (`compile_all_kt`, `run_kotlin_e2e`, `run_suite_switches_test`, `run_cache_adversarial_stress`, `test_packaging_boundary`, `audit_packaging_and_parity`); commit and push.
