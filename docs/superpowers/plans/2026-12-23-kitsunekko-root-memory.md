# Plan: v8 - the Kitsunekko root fetch must not load the whole page into memory

## Evidence (v7 run on the TV, adb probe + logcat)

| Time | RSS | Native Heap | Java Heap | MemAvailable |
|---|---|---|---|---|
| 19:39:42 | 297 MB | 34 MB | 29 MB | 399 MB |
| 19:39:46 | 540 MB | **341 MB** | 50 MB | 120 MB |
| 19:39:52 | 829 MB | **639 MB** | 49 MB | 52 MB |
| 19:40:03 | 907 MB | **713 MB** | 48 MB | 89 MB |
| 19:40:26 | 361 MB | ~40 MB | ~30 MB | 650 MB |

- Java heap never leaves its 20-45 MB band and each GC frees only a few MB,
  so the ~680 MB lives outside the Java heap.
- The only work in the window is the Kitsunekko root fetch
  (`KitsunekkoScraper: Fetching root directory...` at 19:39:34, cache saved at
  19:40:12) plus the player Cronet load (created 19:39:47, in R2 too).
- RSS falls back to baseline right after the fetch returns: whatever is
  allocated is transient, held for the duration of the download/parse.
- Earlier R1 runs were killed 3/3 at the same stage; this run survived with
  MemAvailable dipping to ~52 MB - the same bug, a thinner margin.

## Root cause (hypothesis with strong evidence)

`KitsunekkoScraper.fetchRootFolders` reads the ~619 KB root HTML with
`response.safeText()` (whole body into one String), keeps it alive while
`folderRegex.findAll(html)` parses it, then serializes the 2602 folders to
JSON. On this device the HTTP stack is Cronet (ARMv7 TV, Play Services), and
the string/regex/JSON work allocates large transient buffers. Native heap
(which on Android also holds the large-object/malloc arenas of these buffers)
grows ~680 MB while this runs and is only released when it ends.

Exact split between download buffering and regex/JSON is not yet proven;
the fix removes each unbounded copy anyway, which is the root-cause class:
"the whole page is held in RAM".

## Fix (small, bounded, lite-gated)

1. **Streamed download with a hard cap**: read the root HTML from the
   response byte stream into a `ByteArrayOutputStream` capped by a new
   `LowRamPolicy` constant (`KITSUNEKKO_ROOT_MAX_BYTES`, e.g. 4 MB), aborting
   and falling back to the stale disk cache beyond the cap. No whole-body
   `String` copy of an unbounded response.
2. **Line-by-line parse**: match folders per line instead of over the whole
   document, so the regex engine never sees one giant input.
3. **Cap folder count** (`KITSUNEKKO_ROOT_MAX_FOLDERS`, e.g. 3000) so the
   in-memory list and the JSON cache stay bounded.
4. Strong devices keep the same visible behavior (same folders parsed from
   the same page); only the memory shape changes.

## Tests (TDD first)

`testKitsunRootBounded` in `tests/src/SuiteSwitchesAndLowRamTest.kt`:
- a fake page with N folders parses all of them (same result as the old regex);
- a page above the byte cap is rejected (returns null/empty, no throw);
- folder list is capped at `KITSUNEKKO_ROOT_MAX_FOLDERS`;
- regex matches across the same markup shapes the old whole-document regex did.

## Gates

`compile_all_kt`, `run_kotlin_e2e`, `run_suite_switches_test`,
`run_cache_adversarial_stress`, `test_packaging_boundary`,
`build_plugin.py`, `make_feat_test_repo.sh`.

## Verification on the TV

Re-run R1 with v8: the `kitsun:fetch-done rss=` mark must stay near the
`fetch-start` value (instead of +695 MB), no SIGKILL, subtitles still load.
