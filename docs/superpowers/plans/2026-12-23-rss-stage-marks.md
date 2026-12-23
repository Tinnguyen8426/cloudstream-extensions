# Plan: v7 - RSS stage marks on the Kitsunekko path

## Problem
On the Android 9 / Sony BRAVIA TV (feat-test v6), the app is SIGKILLed by
system-wide memory pressure only when Kitsunekko is enabled:

| Run | Switches | Result | Evidence |
|---|---|---|---|
| R0 | all sources off | stable 1 min | Native Heap ~42 MB |
| R1 | only Kitsunekko | killed 3/3 | VmRSS 245 MB -> 1.03 GB in ~15 s, Java heap only 30-90 MB |
| R2 | only Anime47 | stable, subs load | RSS ~347 MB flat |

Java heap numbers cannot explain the growth, and `/proc/<pid>/smaps` is
blocked by SELinux on the TV, so the next evidence must come from inside the
process.

## Change
1. `LowRamPolicy.parseVmRssKb(statusText)` - pure parser of `VmRSS` from a
   `/proc/<pid>/status` dump; `rssLine(stage, rssKb)` - one diagnostics line.
2. `SuiteDiagnostics.rss(stage)` - reads `/proc/self/status` and records the
   RSS mark (no-op unless diagnostics are enabled).
3. `KitsunekkoScraper` emits RSS marks at each step of its path:
   `kitsun:start`, `kitsun:fetch-start`, `kitsun:fetch-done`, `kitsun:root`,
   `kitsun:match`, `kitsun:folder`, `kitsun:zip`, `kitsun:zip-srt`,
   `kitsun:direct`.

## Tests (TDD)
- `testRssEvidence` in `tests/src/SuiteSwitchesAndLowRamTest.kt`:
  parser (valid / missing / garbage), line format, and a wiring guard that
  every stage string is emitted by production code.

## Gates
- `compile_all_kt`, `run_kotlin_e2e`, `run_suite_switches_test` (221),
  `run_cache_adversarial_stress`, `test_packaging_boundary`,
  `build_plugin.py`, `make_feat_test_repo.sh`.

## Expected next step
Reproduce R1 on the TV with v7 and read `suite_last_stage.txt`: the last
`kitsun:* rss=...` line before the kill names the step that explodes.
