# Low-RAM Stability & Feature Switches

**Goal:** Stop the extension from killing CloudStream on a 1 GB Android 9 TV at the
`loadLinks` → player handoff, and add per-source / per-feature on-off switches so
disabled features are never loaded at all. Strong devices keep current behavior.

**Evidence:** The crash happens right after the last subtitle source finishes
(loading button disappears): black screen, no spinner, app drops to launcher.
That window contains: AI pipeline unblocking, fallback discovery, translation
chunk burst, and `PlayerSubtitleBridge.addAndPrefer` → `reloadPlayer` during
player boot. No logcat available from the device.

**Architecture:** All new policy lives in pure, testable objects
(`LowRamPolicy`, `BoundedReads`, `SuiteConfig`), wired into the existing
pipeline at the few call sites named per task. No new dependencies.

## Global Constraints

- Min SDK 21 / Kotlin 2.1.0; no new third-party dependencies.
- Defaults on a strong device reproduce today's behavior exactly.
- A disabled feature must not be initialized, started, or called.
- All new code must compile under the existing `tests/compile_all_kt.py` harness.
- Vietnamese UI labels.
- No unbounded `readBytes()` / `body.string()` on subtitle or manifest input.

---

## Task 1: LowRamPolicy runtime profile

**Files:** create `src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`;
test `tests/src/SuiteSwitchesAndLowRamTest.kt`; runner `tests/run_suite_switches_test.py`.

- Produces:

```kotlin
data class RuntimeProfile(
    val pollIntervalMs: Long,
    val fastPollIntervalMs: Long,
    val scrapeBudgetMs: Long,
    val maxSubtitleBytes: Int,
    val maxZipEntryBytes: Int,
    val translationWorkers: Int,
    val sceneSemaphore: Int,
    val maxChunkCues: Int,
    val contextWindowSize: Int,
    val hlsMaxSegments: Int,
    val playerBootGuardMs: Long,
    val allowAutoTrackSwitch: Boolean,
    val allowFallbackDiscovery: Boolean,
    val allowCharacterProfiling: Boolean,
)

object LowRamPolicy {
    fun shouldSuggestLiteMode(isLowRamDevice: Boolean, memoryClassMb: Int, maxHeapMb: Long): Boolean
    fun profileFor(liteMode: Boolean): RuntimeProfile
}
```

- `profileFor(false)` MUST equal today's constants: poll 1000, fast 250, budget 4500,
  workers 4, semaphore 3, chunk 45, context 12, segments 500, all allows true.
- `profileFor(true)`: poll 2500, fast 1000, budget 2000, 4 MB, 8 MB, workers 1,
  semaphore 1, chunk 25, context 6, segments 150, boot guard 10000, all allows false.
- `shouldSuggestLiteMode` true when `isLowRamDevice`, or `memoryClassMb <= 192`,
  or `maxHeapMb <= 192`.

**TDD steps**
1. Write `SuiteSwitchesAndLowRamTest.kt` with `testProfileStrongDefaults`,
   `testProfileLite`, `testSuggestLiteMode` (incl. boundary 192/193) and local
   `check()` that exits non-zero on failure.
2. `python3 tests/run_suite_switches_test.py` → expected: compilation fails,
   `LowRamPolicy` unresolved.
3. Implement `LowRamPolicy.kt`.
4. Re-run → expected: `ALL SUITE SWITCHES & LOW RAM TESTS PASSED`.
5. Commit `feat(suite): add low-RAM runtime profile policy`.

## Task 2: Bounded, allocation-safe reads

**Files:** create `src/main/kotlin/com/subtitlesuite/util/BoundedReads.kt`;
modify `StreamSubtitleExtractor.kt:390-450`, `AITranslationSession.kt:2160-2280`,
`ZipSubtitleExtractor.kt` (entry read), `SubtitleCacheManager.kt:210-245`.

- Produces:

```kotlin
object BoundedReads {
    const val DEFAULT_MAX_BYTES: Int = 4 * 1024 * 1024
    fun readAtMost(input: InputStream, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray
    fun readAtMost(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray?
}
```

- Never allocates more than `maxBytes + one 8 KB chunk`; closes nothing it did not open.
- Stream extractor: check `body.contentLength()` against the profile cap, then
  `readAtMost(body.byteStream(), cap)` and decode UTF-8.
- Session: replace every `connection.inputStream.readBytes()`, `File.readBytes()`,
  `contentResolver.openInputStream(uri).readBytes()`, zip/gzip `readBytes()` with
  bounded reads using `LowRamPolicy.profileFor(SuiteConfig.liteModeEnabled)`.
- Zip extractor: check `ZipEntry.size` first; bounded read fallback.
- Cache manager: replace whole-file `readBytes`/double buffer with stream copy.

**TDD steps**
1. Add `testBoundedReadsCaps` (10 MB stream, cap 1 MB → exactly 1 MB; small stream
   returned whole; file variant) and `testBoundedReadsEmpty`.
2. Run → fails: unresolved `BoundedReads`.
3. Implement + wire call sites.
4. Run suite switches test + `python3 tests/compile_all_kt.py`.
5. Commit `feat(suite): bound subtitle and manifest reads`.

## Task 3: OOM containment

**Files:** modify `AITranslationSession.kt` (fetch/parse/decode boundaries),
`SubtitleCacheManager.kt`, `StreamSubtitleExtractor.kt`.

- Catch `OutOfMemoryError` (after rethrow-pattern for `CancellationException`) at
  subtitle fetch/parse points: log one line, clear transient cache, return null so
  video playback continues. Never swallow OOM around player/video code.
- Cache manager trims to its LRU budget on OOM before retrying once, then gives up.

**TDD steps**
1. Add `testOomGuardReturnsNull` using a fetch helper that throws `OutOfMemoryError`
   (`OomGuarded.run { ... }` small helper in `BoundedReads.kt`) → expected null.
2. Run → fails (helper missing).
3. Implement `OomGuarded.run` + wire.
4. Run tests + compile.
5. Commit `fix(suite): contain OOM to subtitle pipeline`.

## Task 4: Player boot guard & reload policy

**Files:** modify `PlayerSubtitleBridge.kt`; test in `SuiteSwitchesAndLowRamTest.kt`.

- Produces pure policy in `LowRamPolicy`:

```kotlin
fun shouldReloadPlayer(nowMs: Long, bootGuardUntilMs: Long, autoSwitchEnabled: Boolean, recentlyReloaded: Boolean): Boolean
```

  false when auto-switch disabled, boot guard active, or recently reloaded.
- `PlayerSubtitleBridge`:
  - `@Volatile private var bootGuardUntilMs` + `fun markPlayerBootWindow(ms)`.
  - `addAndPrefer`: always `addSubtitles`; when `!SuiteConfig.autoSwitchToAiTrackEnabled`
    return after add (track stays selectable). When inside boot guard, schedule one
    deferred `addAndPrefer` after the guard and return before `reloadPlayer`.
  - `recentReloads` bounded to 32 entries (drop oldest).
  - verify attempts cut to 4 and capped by the same guard.

**TDD steps**
1. Add `testShouldReloadPlayer` (guard active, auto off, recent, all clear → true).
2. Run → fails.
3. Implement policy + bridge wiring.
4. Run tests + compile.
5. Commit `fix(player): never reload during player boot`.

## Task 5: Keep AI work out of the player boot window

**Files:** modify `AISubtitleInterceptor.kt`, `AITranslationSession.kt`
(`begin/endLoadLinksWindow`, init profiling block), `SubtitleEnrichedMainAPI.kt`.

- `endLoadLinksWindow` schedules gate completion after
  `RuntimeProfile.playerBootGuardMs` on a session coroutine (cancel-safe, idempotent)
  instead of completing immediately; tests can call `endLoadLinksWindowNow()`.
- `onSourcesSettled` fallback discovery runs only when
  `SuiteConfig.fallbackDiscoveryEnabled` and `profile.allowFallbackDiscovery`;
  delay it until after the boot guard, and skip entirely when the session is cancelled.
- `SubtitleEnrichedMainAPI.loadLinks`, right before returning: call
  `PlayerSubtitleBridge.markPlayerBootWindow(profile.playerBootGuardMs)` and
  `SuiteDiagnostics.mark("handoff")`.
- AniList cast profiling moves out of `init` into `launchCastResolution()` called when
  the gate actually completes; skipped when `!profile.allowCharacterProfiling`.

**TDD steps**
1. Add `testBootWindowDeferral` using `LowRamPolicy.deferralFor` pure helper
   (returns `playerBootGuardMs` for strong/lite) and `shouldRunFallback`.
2. Run → fails.
3. Implement.
4. Run tests + compile + `python3 tests/run_kotlin_e2e.py`.
5. Commit `fix(ai): start translation after player boot`.

## Task 6: Cheap polling

**Files:** modify `SubtitleSuitePlugin.kt`, `ManualTranslationButton.kt`,
`PlayerSubtitleBridge.kt`.

- Plugin starts the poll job only when `TranslatorConfig.isEnabled`; interval from
  `LowRamPolicy.profileFor(SuiteConfig.liteModeEnabled)`.
- `ManualTranslationButton.sync()` returns before `postMain` when AI disabled and no
  overlay exists; adds `@Volatile private var overlayInstalled` maintained only on the
  main thread; `readPlayerUiState` caches its fragment scan for 1000 ms (strong ref
  held at most 1 s).
- No behavior change when the overlay is actually on screen.

**TDD steps**
1. Add `testPollIntervalSelection` on `LowRamPolicy.profileFor` values already covered
   in Task 1 plus `testUiStateCacheTtl` for a pure `TtlCache` helper in
   `BoundedReads.kt`? Use a small `TtlValue` class in `com.subtitlesuite.util`.
2. Run → fails.
3. Implement `TtlValue` + wiring.
4. Run tests + compile.
5. Commit `perf(player): cheap, low-frequency polling`.

## Task 7: SuiteConfig switches

**Files:** create `src/main/kotlin/com/subtitlesuite/config/SuiteConfig.kt`;
test in `SuiteSwitchesAndLowRamTest.kt`.

- Fields (all persisted in `subtitle_suite_prefs`, defaults true except lite false):

```kotlin
anime47SubtitlesEnabled, kitsunekkoEnabled, stremioEnabled,
stremioKitsuEnabled, stremioOpenSubtitlesEnabled, stremioCustomAddonsEnabled,
autoSwitchToAiTrackEnabled, fallbackDiscoveryEnabled, liteModeEnabled,
diagnosticsEnabled
```

- `init(context)`: loads; if `lite_mode` absent, uses `LowRamPolicy.shouldSuggestLiteMode`
  with ActivityManager values (guarded try/catch); persists the suggestion.
- `save(context)`, `set(key, value)` typed setters, `anySubtitleSourceEnabled()`,
  `anyFeatureEnabled()` (includes `TranslatorConfig.isEnabled` at call sites, not here).
- SubSense reuses `StremioConfig.subsenseEnabled` (ruling: no duplicate storage).

**TDD steps**
1. Add `testSuiteConfigDefaults` (object defaults in JVM: all true, lite false) and
   `testAnySubtitleSourceEnabled` toggling fields and restoring them in `finally`.
2. Run → fails.
3. Implement.
4. Run tests + compile.
5. Commit `feat(suite): persistent feature switches`.

## Task 8: Wire switches + settings UI

**Files:** modify `SubtitleSuitePlugin.kt`, `SubtitleEnrichedMainAPI.kt`,
`StremioConfig.kt`/`StremioSubScraper` apply path; create
`src/main/kotlin/com/subtitlesuite/ui/SuiteSwitchesDialog.kt`; modify
`SuiteSettingsDialog.kt`.

- Plugin: init configs always; `KitsunekkoScraper.init` + `KitsunekkoLocalServer.start`
  only when `kitsunekkoEnabled`; `AITranslatorLocalServer.start` only when
  `TranslatorConfig.isEnabled`; hook attach only when any source or AI enabled; poll only
  when AI enabled. `Anime47Provider` (content provider) and `openSettings` always.
- `startSourcesFor`: each `startSource` wrapped by its switch.
- `StremioConfig.applyToScraper`: applies kitsu/openSubtitles/custom-addons switches
  (SubSense stays in StremioConfig).
- Dialog: checkbox per switch + "Xem chẩn đoán" (added in Task 11) + hint when lite is
  auto-suggested; entry "Công tắc & chế độ nhẹ" in `SuiteSettingsDialog`.
- Gating test in `UnifiedSuiteChainTest`: all sources off → `loadLinks` with a resolvable
  title returns in < 2000 ms and emits no scraped subtitles.

**TDD steps**
1. Add gating test (set switches off in `try`, restore in `finally`).
2. Run → expected: fails because sources still launch (elapsed > 2000 ms or subtitles).
3. Implement wiring + dialog.
4. Run `tests/run_kotlin_e2e.py` + compile.
5. Commit `feat(suite): wire switches and settings UI`.

## Task 9: Local server hygiene

**Files:** `AITranslatorLocalServer.kt`, `KitsunekkoLocalServer.kt`.

- Replace cached thread pools with fixed pools (AI 4, Kitsunekko 2), daemon threads.
- `registerSession`: prune cancelled sessions and stale files when map > 8.
- `registerFile`: drop entries whose file no longer exists.
- `stop()` unchanged semantics; idempotent.

**TDD steps**
1. Add `testPruneSessions` for a pure `PrunePolicy.keysToDrop(keysToCancelled: Map<String, Boolean>, max: Int)`
   helper (put in `LowRamPolicy`), expected keep non-cancelled, newest first.
2. Run → fails.
3. Implement helper + server wiring.
4. Run tests + compile.
5. Commit `fix(server): bounded pools and pruned sessions`.

## Task 10: Shared JSON mapper + lazy profiling

**Files:** create `src/main/kotlin/com/subtitlesuite/util/AiJson.kt`; replace plain
`ObjectMapper().registerKotlinModule()` in session/parser/client/profile/cache classes.

- `AiJson.mapper` lazy singleton; classes with extra configuration keep theirs.
- Already-lazy AniList move is Task 5; this task only consolidates mappers.

**TDD steps**
1. Add `testSharedMapperIsSingleton` (`AiJson.mapper === AiJson.mapper`).
2. Run → fails.
3. Implement.
4. Run tests + compile.
5. Commit `perf(ai): share one JSON mapper`.

## Task 11: Breadcrumb diagnostics

**Files:** create `src/main/kotlin/com/subtitlesuite/config/SuiteDiagnostics.kt`;
modify plugin, `SubtitleEnrichedMainAPI`, `AISubtitleInterceptor`, `PlayerSubtitleBridge`,
`SuiteSwitchesDialog`.

- `mark(stage)`: no-op unless `SuiteConfig.diagnosticsEnabled` and context set; appends
  `HH:mm:ss.SSS stage` to `filesDir/suite_last_stage.txt`, keeps last 40 lines,
  synchronized, swallows all errors.
- Marks: `loadLinks:start`, `sources:start`, `sources:done`, `handoff`,
  `ai:create`, `ai:gate-open`, `ai:fallback`, `player:add`, `player:reload`, `player:verify`.
- Dialog button reads the file and shows it in an AlertDialog (monospace).

**TDD steps**
1. Add `testRingTrim` for a pure `trimLines(lines: List<String>, max: Int)` helper.
2. Run → fails.
3. Implement.
4. Run tests + compile.
5. Commit `feat(diag): last-stage breadcrumbs`.

## Task 12: Final verification

- `python3 tests/compile_all_kt.py`
- `python3 tests/run_kotlin_e2e.py`
- `python3 tests/run_suite_switches_test.py`
- `python3 tests/test_packaging_boundary.py`
- `python3 tests/audit_packaging_and_parity.py`
- `python3 tests/run_cache_adversarial_stress.py`
- `python3 SubtitleSuiteEnricher/build_plugin.py`
- Expected: all exit 0; artifact `dist/SubtitleSuiteEnricher.cs3` rebuilt.
