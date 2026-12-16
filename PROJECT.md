# Project: CloudStream Subtitle Suite Enricher

## Architecture
- Single extension module `SubtitleSuiteEnricher`:
  - `com.subtitlesuite.SubtitleSuitePlugin` — single plugin entrypoint (`load`/`beforeUnload`), registers `Anime47Provider`, starts both local loopback servers, attaches `UnifiedSubtitleHook`, polls `ManualTranslationButton`.
  - `com.subtitlesuite.hook.UnifiedSubtitleHook` — idempotent 3s reconcile loop ensuring every external provider is wrapped once by `SubtitleEnrichedMainAPI`; dedupes provider names; skips native `Anime47Provider`; strips legacy wrappers from old extensions; restores providers on detach.
  - `com.subtitlesuite.hook.SubtitleEnrichedMainAPI` — single decorator; `load(url)` records `MediaContextManager` + `MediaInfoStore`; `loadLinks` runs 3 sources in parallel within a shared 4500ms budget, dedupes subtitles, intercepts for AI, passes video links through immediately.
  - `com.subtitlesuite.hook.AISubtitleInterceptor` — bridges `AITranslationSession` (interim/final tracks, manual mode, alias fallback, fallback discovery).
  - `com.subtitlesuite.hook.MediaInfoStore` + `com.subtitlesuite.source.UnifiedMediaResolver` — shared media metadata cache and title/episode/link parsing.
  - `com.subtitlesuite.ui.SuiteSettingsDialog` — settings hub with 4 entries (AI, Anime47, Kitsunekko, Stremio).
  - Feature packages preserved: `com.anime47.enricher.*`, `com.kitsunekko.enricher.*`, `com.stremio.subenricher.*`, `com.lagradost.cloudstream3.subtitles.ai.*`.
- Provider Chain:
  `BaseProvider` → `SubtitleEnrichedMainAPI` (wraps Anime47 + Kitsunekko + Stremio + AI interceptor).
- Build: `SubtitleSuiteEnricher/build_plugin.py` (kotlinc 2.1.0 → D8 min-api 21 → `dist/SubtitleSuiteEnricher.cs3`); `make_repo.py` syncs root `plugins.json`, `repo.json`, `dist/`.

## Code Layout
- `SubtitleSuiteEnricher/src/main/kotlin/`
  - `com/subtitlesuite/SubtitleSuitePlugin.kt`
  - `com/subtitlesuite/hook/UnifiedSubtitleHook.kt`, `SubtitleEnrichedMainAPI.kt`, `AISubtitleInterceptor.kt`, `MediaInfoStore.kt`
  - `com/subtitlesuite/source/UnifiedMediaResolver.kt`
  - `com/subtitlesuite/ui/SuiteSettingsDialog.kt`
  - `com/anime47/enricher/*`, `com/kitsunekko/enricher/*`, `com/stremio/subenricher/*`, `com/lagradost/cloudstream3/subtitles/ai/*`
- `tests/`
  - `suite_paths.py` — shared paths for the single artifact
  - `test_packaging_boundary.py`, `audit_packaging_and_parity.py`, `test_e2e_coexistence.py`
  - `compile_all_kt.py`, `run_kotlin_e2e.py` → `tests/src/UnifiedSuiteChainTest.kt`

## Migration Notes
- Old modules (`AiSubtitleTranslator`, `Anime47SubtitleEnricher`, `KitsunekkoSubtitleEnricher`, `StremioSubtitleEnricher`) removed; SharedPreferences/cache names preserved.
- Users must uninstall the 4 old extensions before installing `SubtitleSuiteEnricher`.
