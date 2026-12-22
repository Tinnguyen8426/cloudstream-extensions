# Boot-Window Kill: Memory-Pressure Evidence and Lite Boot Load Implementation Plan

> Same conventions: TDD per task, one commit per task, no whole-branch reviewer this round (user request).

**Evidence (v5 TV run, A9 1 GB, lite=true, all switches on):**
`loadLinks:start 00:41:27.871` -> `poll:on 00:41:28.553` -> `sources:done 2240ms` -> `handoff:done 00:41:30.142` -> `anime47:cancelled 00:41:30.263` -> `player:seen 00:41:32.026` -> process gone (next `plugin:load 00:42:19.989`). No `gate:open` (the 10 s boot guard would open at ~40 s), no `drain:run`, no `player:alive`, no Java exception. The user reports the **launcher itself reloads** after each crash. `heap=34/512 MB` when the viewer reopened (Java heap only).

**Root-cause reading:**
1. Death happens ~2 s after `player:seen` and before `gate:open`: inside the boot guard, while the player decodes its first frames. No `last_error` + launcher restart = the whole device was under memory pressure (LMK), not a Java exception in this app.
2. The Java heap reading cannot see native allocations (codec buffers), so we cannot yet say how much headroom existed at the moment of death. The system tells us through `onTrimMemory` and `ActivityManager.MemoryInfo` - we just never recorded it.
3. Between handoff and gate: the poller walks the fragment tree every 2.5 s, the watchdog every 3 s, and an `AITranslationSession` that has nothing to translate still keeps its scope, gate coroutine and server registration for 10 s. Every one of those is our own, avoidable load in the exact window that kills the TV.

**Tasks:**
1. Record memory pressure: `onTrimMemory` levels and available system memory at handoff and at gate open.
2. Lite: no fragment scan during the boot guard (poller).
3. Local AI server starts only when it can serve; lite caps its worker pool.
4. Lite auto mode: an idle session (no accepted candidate, no translation job) is cancelled at handoff.
5. v6 release.

## Task 1: memory pressure is evidence, not a guess

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- `LowRamPolicy.memoryLine(availMb: Long, lowMemory: Boolean, thresholdMb: Long): String` = `"mem:avail=$availMb MB low=$lowMemory threshold=$thresholdMb MB"`.
- `LowRamPolicy.trimLine(level: Int): String` = `"trim:$level"`.

- [ ] **Step 1 (RED):** tests: `memoryLine(120, true, 192) == "mem:avail=120 MB low=true threshold=192 MB"`; `trimLine(15) == "trim:15"`; source scan: `SubtitleSuitePlugin.kt` registers `ComponentCallbacks2` and `decodeStageOrder()` (or a new `memoryStageOrder()`) lists `"trim:"` and `"mem:avail="`.
- [ ] **Step 2:** run -> FAIL.
- [ ] **Step 3:** implement both pure functions; in `SubtitleSuitePlugin.load` register `appCtx.registerComponentCallbacks(object : ComponentCallbacks2 { override fun onTrimMemory(level: Int) { SuiteDiagnostics.mark(LowRamPolicy.trimLine(level)) }; ... })` (all callbacks guarded); add a helper `SuiteDiagnostics.memory(activityManager)` that marks `memoryLine(availMb, lowMemory, threshold)` via `ActivityManager.MemoryInfo`; call it at `handoff` and at `gate:open`.
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `feat(diag): record memory pressure and trim levels around the boot window`.

## Task 2: no fragment scan during the boot guard on lite

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `pollNeedsUiScan(liteMode, sessionActive, manualButtonVisible, bootGuardActive)` - lite returns false whenever `bootGuardActive`.

- [ ] **Step 1 (RED):** extend `testPollNeedsUiScan`: `pollNeedsUiScan(true, sessionActive = true, manualButtonVisible = true, bootGuardActive = true)` false; `pollNeedsUiScan(false, false, false, bootGuardActive = true)` true.
- [ ] **Step 2:** run -> FAIL (arity).
- [ ] **Step 3:** add the parameter and pass `PlayerSubtitleBridge.bootGuardActive()` in the poller.
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `perf(poller): no fragment scan during the boot guard on lite`.

## Task 3: the local AI server starts only when it can serve

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/server/AITranslatorLocalServer.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `LowRamPolicy.shouldStartLocalServer(aiEnabled: Boolean, hasApiKey: Boolean, hasCustomUrl: Boolean): Boolean` = `aiEnabled && (hasApiKey || hasCustomUrl)`; `LowRamPolicy.localServerWorkerThreads(liteMode: Boolean): Int` = 8 / 2.

- [ ] **Step 1 (RED):** `shouldStartLocalServer(true,false,false)` false; `(true,true,false)` true; `(false,true,true)` false; `localServerWorkerThreads(false)==8`; `localServerWorkerThreads(true)==2`.
- [ ] **Step 2:** run -> unresolved.
- [ ] **Step 3:** implement; plugin passes the three booleans from `TranslatorConfig`; server uses the thread count instead of the literal 8.
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `perf(server): start the local AI server only when it can serve`.

## Task 4: lite auto mode cancels an idle session at handoff

**Files:** `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`, `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`, `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:** `LowRamPolicy.shouldCancelIdleSession(liteMode: Boolean, manualMode: Boolean, acceptedCandidates: Int, translationActive: Boolean): Boolean` = `liteMode && !manualMode && acceptedCandidates == 0 && !translationActive`.

- [ ] **Step 1 (RED):** true for `(true,false,0,false)`; false for strong, manual, with candidates, or active translation.
- [ ] **Step 2:** run -> unresolved.
- [ ] **Step 3:** before `handoff`, if the rule is true: mark `session:idle-cancel` and `ai.cancel()` (the interceptor nulls `activeSession`); the gate coroutine's `finally` still marks `gate:open`.
- [ ] **Step 4:** suites + compile green.
- [ ] **Step 5:** commit `perf(session): cancel an idle AI session at handoff on lite`.

## Task 5: v6 release

- [ ] `PLUGIN_VERSION = 6`; `bash make_feat_test_repo.sh`; gates (`compile_all_kt`, `run_kotlin_e2e`, `run_suite_switches_test`, `run_cache_adversarial_stress`, `test_packaging_boundary`, `audit_packaging_and_parity`); commit and push.
