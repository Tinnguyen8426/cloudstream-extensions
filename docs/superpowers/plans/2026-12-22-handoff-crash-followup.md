# Handoff-Window Crash (vẫn văng sau lần fix đầu) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Stop the process death that now happens between `handoff` and player boot (no `player:reload` breadcrumb), and make the next diagnosis on the TV conclusive even without logcat.

**Architecture:** Two fronts. (1) Evidence: harness CloudStream's own crash record (`filesDir/last_error` + in-memory `MainActivity.lastError`) into the diagnostics viewer, add fine-grained breadcrumbs across the handoff window, and add a post-boot watchdog that detects "player never started". (2) Prevention: after the provider's `loadLinks` returns, hold back every subtitle track emission for the boot window (one gated callback instead of N LiveData posts into CloudStream's synchronized `modifyState` while it boots), stop the AI poller and skip the AI start on weak devices until the player is actually playing, tighten the scrape phase that ran 11.7 s past a 4.5 s budget, and bound the remaining unbounded reads.

**Tech Stack:** Kotlin 2.1.0 (CLI kotlinc), CloudStream plugin API 4.9, OkHttp, Jackson, Android Handler/Looper. Tests: plain Kotlin mains compiled by Python runners on the JVM.

**Spec:** This plan is the follow-up to `docs/superpowers/plans/2026-12-21-low-ram-stability-and-switches.md` (executed, branch `feat/low-ram-stability-and-switches`). New evidence: TV breadcrumbs `loadLinks:start → sources:start → sources:done elapsed=11769ms → handoff`, then process death with no `player:reload`, reopened at `plugin:load`. Root-cause investigation (CLOUDSTREAM bytecode) findings are inlined in the tasks below.

## Global Constraints

- Strong devices keep current behavior: every new gate must be a no-op when lite mode is off and the player is booted. Defaults must preserve the old behavior exactly.
- Anything that changes behavior deeply gets an on/off switch in `SuiteConfig` + `SuiteSwitchesDialog`.
- `SubtitleSuitePlugin` runs its own `Dispatchers.IO` scope; a crash there does NOT kill the app, but an uncaught exception on the Android main thread does. Every main-thread runnable must be fully try/catch guarded.
- No new dependencies. Kotlin 2.1.0, jvm-target 11, Android min API 21.
- All work on branch `feat/handoff-crash-followup`, created from `feat/low-ram-stability-and-switches`.
- Production runners that compile the suite sources (compile_all_kt, run_suite_switches_test, run_kotlin_e2e) must stay green after every task.
- Never claim success without the runner output shown (verification-before-completion).

## Review Focus

- A subtitle track emitted while the player is mid-boot (CallbackForSubtitles → `addAndSelectSubtitles` → `reloadPlayer` → `releasePlayer` while the first decode is running) on a 1 GB device.
- A crash during `reloadPlayer`/first decode leaves no breadcrumb, so the log cannot distinguish "our code" from "player" without the watchdog and the `last_error` capture.
- Processes killed by OOM/LMK leave no `last_error`; the plan must still produce a useful breadcrumb trail in that case.
- An AI translation session still running (pollers, chunk bursts, fallback discovery) while the player boots.
- Threads that survive teardown (server pools, extenders) accumulating across episodes on a low-RAM device.

---

## Task 1: Crash evidence capture (`last_error` + in-memory error)

**Why:** CloudStream's `ExceptionHandler` (verified in `cloudstream.jar`: `CloudStreamApp.onCreate` installs it with `File(filesDir, "last_error")`) writes the full stack trace of the last uncaught exception, and `MainActivity.Companion.getLastError()` keeps it in memory for the safe-mode dialog. This is the only way to get the real stack trace from the TV without logcat.

**Files:**
- Create: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/CrashEvidence.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/ui/SuiteSwitchesDialog.kt` (diagnostics viewer)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`, run by `tests/run_suite_switches_test.py`

**Interfaces:**
- Produces: `object CrashEvidence` with
  - `fun errorFile(filesDir: java.io.File): java.io.File` → `File(filesDir, "last_error")`
  - `fun summarize(text: String?, maxLines: Int = 12): List<String>` → trimmed non-blank lines, first line always kept, `maxLines` cap, empty list for null/blank
  - `fun readInMemory(): String?` → reflective `Class.forName("com.lagradost.cloudstream3.MainActivity").getDeclaredMethod("access\$getLastError\$cp")` invoked on null; any failure → null
  - `fun readFromDisk(ctx: android.content.Context): String?` → bounded read of `errorFile(ctx.filesDir)` (1 MB), null when missing/unreadable

- [ ] **Step 1: Write the failing test** in `tests/src/SuiteSwitchesAndLowRamTest.kt`

```kotlin
private fun testCrashEvidenceSummary() {
    println("\n>>> testCrashEvidenceSummary")
    val trace = "java.lang.OutOfMemoryError: Failed to allocate\n    at com.x.Player.decode(Player.kt:10)\n\n    at com.y.Z.run(Z.kt:3)"
    val sum = CrashEvidence.summarize(trace)
    check("keeps first line", sum.first().contains("OutOfMemoryError"), sum.first())
    check("keeps stack frames", sum.size >= 3, sum.toString())
    check("drops blanks", sum.none { it.isBlank() })
    check("respects cap", CrashEvidence.summarize((1..50).joinToString("\n") { "line$it" }, maxLines = 5).size == 5)
    check("null is empty", CrashEvidence.summarize(null).isEmpty())
    check("error file path", CrashEvidence.errorFile(java.io.File("/tmp/base")).path.endsWith("last_error"))
}
```

Add `testCrashEvidenceSummary()` to `main()`'s try-block list.

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'CrashEvidence'`.

- [ ] **Step 3: Implement `CrashEvidence.kt`**

```kotlin
package com.subtitlesuite.config

import android.content.Context
import com.subtitlesuite.util.BoundedReads
import java.io.File

object CrashEvidence {
    private const val MAX_READ_BYTES = 1024 * 1024

    fun errorFile(filesDir: File): File = File(filesDir, "last_error")

    fun summarize(text: String?, maxLines: Int = 12): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val lines = text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return emptyList()
        return listOf(lines.first()) + lines.drop(1).take((maxLines - 1).coerceAtLeast(0))
    }

    fun readInMemory(): String? = try {
        val cls = Class.forName("com.lagradost.cloudstream3.MainActivity")
        val getter = cls.getDeclaredMethod("access\$getLastError\$cp")
        getter.isAccessible = true
        getter.invoke(null) as? String
    } catch (_: Throwable) {
        null
    }

    fun readFromDisk(ctx: Context): String? = try {
        val f = errorFile(ctx.filesDir)
        if (!f.exists() || !f.isFile) null
        else BoundedReads.readAtMost(f, MAX_READ_BYTES)?.toString(Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }
}
```

- [ ] **Step 4: Wire it into the diagnostics viewer** in `SuiteSwitchesDialog`'s "Xem chẩn đoán" click handler: build the message as
  1. `"=== Breadcrumbs ===\n" + lines.joinToString("\n")` (existing),
  2. `"=== Last app crash (in memory) ===\n" + (CrashEvidence.readInMemory() ?: "không có")`,
  3. `"=== Last app crash (disk) ===\n" + CrashEvidence.summarize(CrashEvidence.readFromDisk(context))?.joinToString("\n")` when disk text is non-null and different from the in-memory text.

  Keep the whole click handler inside its existing try/catch.

- [ ] **Step 5: Run tests**

Run: `python3 tests/run_suite_switches_test.py`
Expected: `=== SUMMARY: <n+6> PASSED, 0 FAILED ===` (the 6 new checks included).
Then `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 6: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/CrashEvidence.kt \
        SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/ui/SuiteSwitchesDialog.kt \
        tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "feat(diag): capture CloudStream last_error in the diagnostics viewer"
```

---

## Task 2: Phase breadcrumbs across the handoff window

**Why:** Current breadcrumbs stop at `handoff`; `player:reload` is only written after `reloadPlayer` returns, so a crash inside reload/decode is invisible. Add marks at every boundary the extension controls between `handoff` and player boot, so the next report pinpoints the phase.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/PlayerSubtitleBridge.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Consumes: `SuiteDiagnostics.mark(stage: String)` (existing).
- Produces: `LowRamPolicy.decodeStageOrder(): List<String>` → `listOf("handoff", "gate:open", "emit:track", "prefer:start", "prefer:add", "prefer:reload", "player:reload")`, used only by tests to document the expected order.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testDecodeStageOrder() {
    println("\n>>> testDecodeStageOrder")
    val stages = LowRamPolicy.decodeStageOrder()
    check("handoff first", stages.first() == "handoff")
    check("reload last", stages.last() == "player:reload")
    check("prefer phases before reload", stages.indexOf("prefer:start") < stages.indexOf("prefer:reload"))
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'decodeStageOrder'`.

- [ ] **Step 3: Implement**

  - `LowRamPolicy.decodeStageOrder()` as above (plain list).
  - `SubtitleEnrichedMainAPI.loadLinks`: right after the existing `mark("handoff")` block, add `SuiteDiagnostics.mark("handoff:done")` (proves the method actually returns).
  - `AITranslationSession.endLoadLinksWindowDeferred`: mark `"gate:open"` immediately before `gate.complete(Unit)` in both the `d == 0L` branch and the delayed coroutine's `finally`.
  - `AITranslationSession.emitTrack`: mark `"emit:track"` at the start of the `emittedUrls.add(key)` block.
  - `PlayerSubtitleBridge.addAndPrefer` (inside `runOnMain`): mark `"prefer:start"` as its first statement, `"prefer:add"` right after the `addSubtitles` invocation block, and `"prefer:reload"` immediately before `invokeOne(player, "reloadPlayer", activity)`.
  - Keep every mark O(1): `SuiteDiagnostics.mark` is a no-op unless diagnostics are enabled.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "feat(diag): breadcrumb the handoff-to-player-boot window"
```

---

## Task 3: Post-boot watchdog (player never started after reload)

**Why:** If the process survives but the player never starts (black screen), or if a reload happened and the player stayed dead, nothing records it today. A watchdog running on the plugin scope records `player:silent` / `player:alive` so the log distinguishes "player died" from "process died".

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt` (pure decision)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/ui/PlayerSubtitleBridge.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt` (start watchdog on plugin load)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Consumes: `PlayerSubtitleBridge.readPlayerUiStateCached()` (existing, returns `PlayerUiState(active, uiVisible)`).
- Produces:
  - `LowRamPolicy.watchdogVerdict(bootGuardActive: Boolean, playerActive: Boolean, reloadRequested: Boolean): String` → `"wait"` while the guard is active; `"player:alive"` when the player is active; `"player:silent"` when a reload was requested but the player is not active; `"idle"` otherwise.
  - `PlayerSubtitleBridge.reloadRequestedSinceBoot(): Boolean` (true once a reload happened after the last `markNewMediaGeneration`), and `PlayerSubtitleBridge.clearReloadRequested()`.
  - `SubtitleSuitePlugin.startBootWatchdog(appCtx)` launches a loop on `pluginScope`: every 3 s calls the verdict and marks only on transitions (`player:silent`, `player:alive`), stopping after the first verdict.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testWatchdogVerdict() {
    println("\n>>> testWatchdogVerdict")
    check("waits during boot", LowRamPolicy.watchdogVerdict(bootGuardActive = true, playerActive = false, reloadRequested = true) == "wait")
    check("alive when player up", LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = true, reloadRequested = true) == "player:alive")
    check("silent when reload but no player", LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = false, reloadRequested = true) == "player:silent")
    check("idle without reload", LowRamPolicy.watchdogVerdict(bootGuardActive = false, playerActive = false, reloadRequested = false) == "idle")
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'watchdogVerdict'`.

- [ ] **Step 3: Implement**

  - `LowRamPolicy.watchdogVerdict` exactly per the Interface block (pure `when`).
  - `PlayerSubtitleBridge`: `@Volatile private var reloadRequested = false`; set it to true right after `recentReloads[subFile.url] = now` in `addAndPrefer`; reset it in `markNewMediaGeneration()`. Public accessors as specified.
  - `SubtitleSuitePlugin`: in `load()`, after `UnifiedSubtitleHook.attach(...)`, call `startBootWatchdog(appCtx)`. The loop:

```kotlin
private fun startBootWatchdog(ctx: Context) {
    pluginScope.launch {
        try {
            while (isActive) {
                delay(3000L)
                val active = try { PlayerSubtitleBridge.readPlayerUiStateCached().active } catch (_: Throwable) { false }
                val verdict = com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(
                    bootGuardActive = PlayerSubtitleBridge.bootGuardActive(),
                    playerActive = active,
                    reloadRequested = PlayerSubtitleBridge.reloadRequestedSinceBoot()
                )
                if (verdict == "wait" || verdict == "idle") continue
                com.subtitlesuite.config.SuiteDiagnostics.mark(verdict)
                PlayerSubtitleBridge.clearReloadRequested()
                return@launch
            }
        } catch (_: Throwable) {}
    }
}
```

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "feat(diag): boot watchdog records player:silent vs player:alive"
```

---

## Task 4: Defer every subtitle emission past the boot window (strong devices unaffected after boot)

**Why:** `CallbackForSubtitles` (CloudStream) turns each emitted subtitle into `viewModel.addSubtitles` → `modifyState` (synchronized) → `setActiveSubtitles` on the booting player, and `addAndSelectSubtitles`/`autoSelectFromSettings` call `player.reloadPlayer` → `releasePlayer` + rebuild. Emitting 1–4 tracks (pre-announce, interim, final, fallback) while the first decode is starting is the highest-risk action in the crash window, and the boot guard only covers our own `addAndPrefer`, not CloudStream's auto-select or the LiveData cascade.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt` (the `subtitleCallback` passed into `AISubtitleInterceptor.create` and the plain `emitSubtitle` path)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/SuiteConfig.kt` (new switch `deferSubtitleEmissionEnabled`, default true)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/ui/SuiteSwitchesDialog.kt` (toggle)
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Consumes: `PlayerSubtitleBridge.markPlayerBootWindow(ms)` (already called at handoff) and `bootGuardActive()`.
- Produces: `LowRamPolicy.shouldDeferEmission(bootGuardActive: Boolean, switchEnabled: Boolean): Boolean` = `switchEnabled && bootGuardActive`; and a private `gatedSubtitleCallback(raw: (SubtitleFile) -> Unit): (SubtitleFile) -> Unit` in `SubtitleEnrichedMainAPI` that, while `shouldDeferEmission` is true, enqueues into a thread-safe list and schedules one `Handler(Looper.getMainLooper()).postDelayed` that drains the queue after the guard; after the guard it calls `raw` directly. The queue is bounded (`MAX_DEFERRED_TRACKS = 6`, drop oldest) and the whole runnable is try/catch guarded.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testShouldDeferEmission() {
    println("\n>>> testShouldDeferEmission")
    check("defers during boot", LowRamPolicy.shouldDeferEmission(bootGuardActive = true, switchEnabled = true))
    check("no defer after boot", !LowRamPolicy.shouldDeferEmission(bootGuardActive = false, switchEnabled = true))
    check("switch off never defers", !LowRamPolicy.shouldDeferEmission(bootGuardActive = true, switchEnabled = false))
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'shouldDeferEmission'`.

- [ ] **Step 3: Implement**

  - `LowRamPolicy.shouldDeferEmission` exactly as specified.
  - `SuiteConfig`: `private const val KEY_DEFER_EMISSION = "defer_subtitle_emission_enabled"`; `@Volatile var deferSubtitleEmissionEnabled: Boolean = true`; load/save it in `init`/`save`.
  - `SuiteSwitchesDialog`: toggle `"Hoãn phụ đề tới khi player sẵn sàng"` bound to it.
  - `SubtitleEnrichedMainAPI.loadLinks`: wrap the callback that goes to `AISubtitleInterceptor.create(playerSubtitleCallback = ...)` and the `else subtitleCallback(sf)` branch through `gatedSubtitleCallback`. The gate decision is evaluated at call time. On drain, invoke `raw` for each queued track inside try/catch and clear the queue. Also mark `SuiteDiagnostics.mark("emit:deferred n=<count>")` when a drain happens.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(player): hold subtitle emissions until the player finishes booting"
```

---

## Task 5: No AI poller / no AI start before the player is playing (weak devices)

**Why:** The `ManualTranslationButton.sync()` poller runs every 1 s (strong) / 2.5 s (lite) and each tick posts to the main thread, walks the fragment tree and touches views while the player boots. On lite devices the AI session should not start at all until the player is actually playing; the existing `readPlayerUiStateCached` tells us that cheaply.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/SubtitleSuitePlugin.kt` (poller loop)
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.shouldPollManualButton(liteMode: Boolean, bootGuardActive: Boolean, playerActive: Boolean): Boolean` → always true on strong devices; on lite devices only after the guard has elapsed AND the player is active (so a manual-mode button can still appear once playback starts).
- `SubtitleSuitePlugin`'s poller: before each `ManualTranslationButton.sync()`, compute `val ui = try { PlayerSubtitleBridge.readPlayerUiStateCached() } catch (_: Throwable) { PlayerSubtitleBridge.PlayerUiState(false, true) }` and `if (!LowRamPolicy.shouldPollManualButton(lite, PlayerSubtitleBridge.bootGuardActive(), ui.active)) { delay(profile.pollIntervalMs); continue }`.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testShouldPollManualButton() {
    println("\n>>> testShouldPollManualButton")
    check("strong always polls", LowRamPolicy.shouldPollManualButton(liteMode = false, bootGuardActive = true, playerActive = false))
    check("lite waits during boot", !LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = true, playerActive = true))
    check("lite waits for player", !LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = false, playerActive = false))
    check("lite polls once playing", LowRamPolicy.shouldPollManualButton(liteMode = true, bootGuardActive = false, playerActive = true))
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'shouldPollManualButton'`.

- [ ] **Step 3: Implement** the policy function and the poller guard exactly as in the Interfaces block.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(lite): stop the AI poller from running during player boot"
```

---

## Task 6: Scrape phase can no longer overrun its budget (11.7 s vs 4.5 s)

**Why:** `sources:done elapsed=11769ms` shows the scrape phase ran ~2.6x its budget. `loadLinks` joins source jobs only for `remainingMs = budget - elapsed`, but the inner `baseApi.loadLinks` call and per-source network calls have no cooperative timeout, and `sourceScope` uses an unbounded `Dispatchers.IO` pool. More importantly the elapsed time comes from a non-cancellable source; the fix is to (a) give each source job a hard `withTimeout`, and (b) cap the per-source timeout from the profile.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/hook/SubtitleEnrichedMainAPI.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt`

**Interfaces:**
- Produces: `LowRamPolicy.sourceTimeoutMs(scrapeBudgetMs: Long): Long` = `scrapeBudgetMs` (each source may use at most the whole budget; the outer join still caps the total).
- `startSource`'s launched block runs inside `withTimeoutOrNull(LowRamPolicy.sourceTimeoutMs(scrapeBudgetMs())) { ... } ?: emptyList()` so a hung source can never outlive the budget.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testSourceTimeout() {
    println("\n>>> testSourceTimeout")
    check("strong = budget", LowRamPolicy.sourceTimeoutMs(4500L) == 4500L)
    check("lite = budget", LowRamPolicy.sourceTimeoutMs(2000L) == 2000L)
    check("never negative", LowRamPolicy.sourceTimeoutMs(-5L) == 0L)
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'sourceTimeoutMs'`.

- [ ] **Step 3: Implement** `sourceTimeoutMs` = `scrapeBudgetMs.coerceAtLeast(0L)` and wrap the source block in `startSource` with `withTimeoutOrNull(...)`.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(scrape): hard per-source timeout bounded by the scrape budget"
```

---

## Task 7: Bound the remaining unbounded reads and Kitsunekko HTML cache

**Why:** The previous review left these as minors; on the target device they are exactly the kind of allocation that turns a tight heap into an LMK kill: loopback server serves whole files with `readBytes()`, character profiles are read whole, and Kitsunekko keeps 16 folder HTML pages in RAM. Bound the server read (files are extension-written but can be big interim SRTs), bound profile reads, and shrink the Kitsunekko folder LRU to the lite profile.

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/server/AITranslatorLocalServer.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/lagradost/cloudstream3/subtitles/ai/profile/CharacterProfileManager.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/kitsunekko/enricher/KitsunekkoScraper.kt`
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/subtitlesuite/config/LowRamPolicy.kt`
- Test: `tests/src/SuiteSwitchesAndLowRamTest.kt` (policy only)

**Interfaces:**
- Produces: `LowRamPolicy.kitsunekkoFolderCacheSize(liteMode: Boolean): Int` → 16 (strong) / 6 (lite). In `KitsunekkoScraper.init(context)`, when the cache has not been populated yet, set the LRU max from `kitsunekkoFolderCacheSize(SuiteConfig.liteModeEnabled)`.

- [ ] **Step 1: Write the failing test**

```kotlin
private fun testFolderCacheSize() {
    println("\n>>> testFolderCacheSize")
    check("strong 16", LowRamPolicy.kitsunekkoFolderCacheSize(false) == 16)
    check("lite 6", LowRamPolicy.kitsunekkoFolderCacheSize(true) == 6)
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `python3 tests/run_suite_switches_test.py`
Expected: compile error, `unresolved reference 'kitsunekkoFolderCacheSize'`.

- [ ] **Step 3: Implement**

  - `kitsunekkoFolderCacheSize` as specified; make `FolderLruCache.max` mutable (`var max: Int`) and set it in `init`.
  - `AITranslatorLocalServer.handleClient`: replace `val fileBytes = fileToServe.readBytes()` with a bounded read: `val fileBytes = try { BoundedReads.readAtMost(fileToServe, LowRamPolicy.profileFor(SuiteConfig.liteModeEnabled).maxSubtitleBytes * 2) } catch (_: Throwable) { null }`; when null send `500` and return. (2x cap because a full SRT of a 4 MB source can grow.)
  - `CharacterProfileManager.getProfile`: replace `file.readText(Charsets.UTF_8)` with `BoundedReads.readAtMost(file, 2 * 1024 * 1024)?.toString(Charsets.UTF_8) ?: return null`.

- [ ] **Step 4: Run tests + compile**

Run: `python3 tests/run_suite_switches_test.py` → 0 FAILED.
Run: `python3 tests/compile_all_kt.py` → succeeds.

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin tests/src/SuiteSwitchesAndLowRamTest.kt
git commit -m "fix(lite): bound server/profile reads and shrink the Kitsunekko folder cache"
```

---

## Task 8: Rebuild the feat-test artifact and republish the TV repo (version bump)

**Why:** The TV installs from `feat-test/`, but the `.cs3` there is the old build (same `version: 1` as the already-installed plugin, so CloudStream may not even offer an update). Rebuild, bump the version, and regenerate the manifest with correct size/hash.

**Files:**
- Modify: `SubtitleSuiteEnricher/build_plugin.py` (`PLUGIN_VERSION = 2`)
- Regenerate: `dist/`, `plugins.json`, `repo.json`, `feat-test/` (script `make_feat_test_repo.sh`, new)

**Interfaces:**
- Produces: `make_feat_test_repo.sh` at the repo root: runs `python3 SubtitleSuiteEnricher/build_plugin.py`, `python3 make_repo.py`, copies `SubtitleSuiteEnricher/dist/SubtitleSuiteEnricher.cs3` to `feat-test/`, and rewrites `feat-test/plugins.json` with the raw URL, `version` read from the built manifest, `fileSize` and `fileHash` from the artifact.

- [ ] **Step 1: Bump the version** in `build_plugin.py`: `PLUGIN_VERSION = 2`.
- [ ] **Step 2: Write `make_feat_test_repo.sh`** (bash, `set -euo pipefail`) doing the steps in the Interface block; `fileHash` is `sha256-$(sha256sum ... | cut -d' ' -f1)`, `fileSize` is `stat -c %s`.
- [ ] **Step 3: Run it**

Run: `bash make_feat_test_repo.sh`
Expected: prints the feat-test URL; `feat-test/plugins.json` shows `"version": 2`.

- [ ] **Step 4: Verify packaging**

Run: `python3 tests/test_packaging_boundary.py && python3 tests/audit_packaging_and_parity.py`
Expected: both exit 0.

- [ ] **Step 5: Commit and push**

```bash
git add -A feat-test dist plugins.json repo.json SubtitleSuiteEnricher
git commit -m "chore(release): bump to v2 and publish the feat-test TV repo"
git push origin feat/handoff-crash-followup
```

---

## Task 9: Full verification gate

- [ ] **Step 1:** `python3 tests/compile_all_kt.py` → exit 0
- [ ] **Step 2:** `python3 tests/run_kotlin_e2e.py` → `=== SUMMARY: 26 PASSED, 0 FAILED ===` (or more)
- [ ] **Step 3:** `python3 tests/run_suite_switches_test.py` → 0 FAILED
- [ ] **Step 4:** `python3 tests/run_cache_adversarial_stress.py` → `36 PASSED, 0 FAILED`
- [ ] **Step 5:** `python3 tests/test_packaging_boundary.py` → exit 0
- [ ] **Step 6:** `python3 tests/audit_packaging_and_parity.py` → exit 0
- [ ] **Step 7:** `python3 SubtitleSuiteEnricher/build_plugin.py` → exit 0
- [ ] **Step 8:** Commit any regenerated artifacts: `git add -A && git commit -m "chore: regenerate artifacts after verification"` (skip when clean).

---

## What to ask the user after installing v2

1. Reproduce once. If it crashes, reopen CloudStream: if the safe-mode dialog appears, tap "crash info" and send the text; otherwise open Settings → extension → "Công tắc & chế độ nhẹ" → "Xem chẩn đoán" and send the lines.
2. Then, one variable at a time: turn on "Chế độ nhẹ", turn off "Tự chuyển sang bản dịch AI", turn off "AI Translator".
3. Expected improvement even before the true culprit is confirmed: no subtitle emission during boot, no AI poller during boot, no source overrun.
