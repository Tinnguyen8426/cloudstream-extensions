# Anime47 Search Improvement Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make both long-titled shows (`Magical★Explorer: Eroge...` and `Mezametara Saikyou Soubi to Uchuusen-mochi...`) resolve to their Anime47 anime entry and episode, even when the title exceeds the API's 100-character keyword cap, contains `★`/commas/hyphens, or differs in punctuation from Anime47's own title.

**Architecture:** Add two pure functions to `Anime47Matcher`: `buildSearchQueries` (progressive shortening ladder that respects the API's 100-char limit) and `rankSearchResults` (ranks candidates against the full original titles, falling back to the first result). `Anime47Scraper.fetchSubtitlesForMedia` uses the ladder instead of the current single blind search.

**Tech Stack:** Kotlin 2.1.0, CloudStream 3 plugin API, existing `tests/compile_all_kt.py` kotlinc harness.

**Spec:** docs/superpowers/plans/2026-12-21-anime47-search-improvement.md (this plan; the user-approved design is in conversation: progressive ladder + ranked pick + first-result fallback, Anime47 source only)

## Global Constraints

- Animevui search API rejects keywords longer than 100 characters: `Search keyword must not exceed 100 characters`.
- The API matches ALL words (AND): more words = more likely zero results.
- Only modify `com.anime47.enricher.*` sources. Do not touch Kitsunekko, Stremio, or `UnifiedMediaResolver`.
- User-approved behavior: when nothing matches well, take the first search result.
- Do not change `fetchSubtitlesForMedia`'s public signature.
- Tests run on JVM via kotlinc 2.1.0 without network: pure matcher functions only.

## Review Focus

- Titles longer than 100 chars (Mezametara is 127 chars) must never be sent verbatim.
- Special characters `★`, commas, and intra-word hyphens (`Uchuusen-mochi`) must survive parsing.
- Titles cut short by episode markers ("Show - 05") leaving 1-2 word titles.
- Multiple candidates sharing a prefix ("Magical Explorer: Reborn..." vs "Magical★Explorer").
- An irrelevant first result must not win when a better candidate exists.

---

### Task 1: Progressive search query ladder (`buildSearchQueries`)

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
- Test: `tests/src/Anime47SearchLadderTest.kt`

**Interfaces:**
- Consumes: nothing.
- Produces: `fun buildSearchQueries(title: String, maxLen: Int = 100, maxQueries: Int = 5): List<String>` in `Anime47Matcher`.

- [ ] **Step 1: Write the failing test**

In `tests/src/Anime47SearchLadderTest.kt` with local `assertTrue`/`assertEquals`

```kotlin
fun testBuildSearchQueries() {
    val long = "Mezametara Saikyou Soubi to Uchuusen-mochi datta node, Ikkodate Mezashite Youhei to shite Jiyuu ni Ikitai"
    val q = Anime47Matcher.buildSearchQueries(long)
    assertTrue("long title yields queries", q.isNotEmpty())
    assertTrue("every query <= 100 chars", q.all { it.length <= 100 })
    assertTrue("no duplicates", q.size == q.distinct().size)
    assertTrue("last query has 2 words", q.last().trim().split(Regex("\\s+")).size == 2)
    assertTrue("first query is a prefix of the original", long.startsWith(q.first().trim()))

    assertEquals("short title kept as-is", listOf("Frieren"), Anime47Matcher.buildSearchQueries("Frieren"))
    assertTrue("blank title yields empty list", Anime47Matcher.buildSearchQueries("   ").isEmpty())

    val capped = Anime47Matcher.buildSearchQueries(long, maxLen = 20)
    assertTrue("custom maxLen respected", capped.all { it.length <= 20 })

    val limited = Anime47Matcher.buildSearchQueries(long, maxQueries = 2)
    assertTrue("custom maxQueries respected", limited.size <= 2)
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `grep -c "fun buildSearchQueries" SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
Expected: `0` (function does not exist yet)

- [ ] **Step 3: Implement `buildSearchQueries` in `Anime47Matcher.kt`**

Split the title on whitespace into `words`. If `words.size <= 2`, return `listOf(title.trim())` (truncated to `maxLen` if needed). Otherwise try word counts `n, n/2, n/4, ..., 2` (dedup counts, keep order). For each count `k`, join the first `k` words; if longer than `maxLen`, drop trailing words until it fits. Drop empty/duplicate strings, keep order, and `take(maxQueries)`.

- [ ] **Step 4: Run test to verify it passes**

Run: `grep -c "fun buildSearchQueries" SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
Expected: `1` (and the JVM test run in Task 4 must print `[PASS]` for each assertion)

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt tests/src/Anime47SearchLadderTest.kt
git commit -m "feat(anime47): progressive search query ladder"
```

---

### Task 2: Rank candidates against the full title (`rankSearchResults`)

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
- Test: `tests/src/Anime47SearchLadderTest.kt`

**Interfaces:**
- Consumes: `normalizeString(input: String): String`, `calculateSimilarity(s1: String, s2: String): Double` (already in `Anime47Matcher`).
- Produces: `fun rankSearchResults(originalTitles: List<String>, candidates: List<SearchResult>): SearchResult?` in `Anime47Matcher`. `findBestAnimeMatch` delegates to it.

- [ ] **Step 1: Write the failing test**

Add to `tests/src/Anime47SearchLadderTest.kt`

```kotlin
fun testRankSearchResults() {
    val magical = SearchResult(
        id = 11287, title = "Magical★Explorer",
        titles = listOf(
            AlternativeTitle("English", "Magical★Explorer"),
            AlternativeTitle("Synonyms", "Magical Explorer: Reborn as a Side Character in a Fantasy Dating Sim")
        )
    )
    val other = SearchResult(id = 1, title = "Some Random Anime")
    val query = "Magical★Explorer: Eroge no Yuujin Chara ni Tensei Shitakedo, Game Chishiki Tsukatte Jiyuu ni Ikiru"

    assertEquals("ranks Magical★Explorer first", magical, Anime47Matcher.rankSearchResults(listOf(query), listOf(other, magical)))
    assertEquals("falls back to first result", other, Anime47Matcher.rankSearchResults(listOf(query), listOf(other)))
    assertEquals("empty candidates -> null", null, Anime47Matcher.rankSearchResults(listOf(query), emptyList()))
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `grep -c "fun rankSearchResults" SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
Expected: `0`

- [ ] **Step 3: Implement `rankSearchResults` in `Anime47Matcher.kt`**

For each candidate compute `score = max over (candidate.title + candidate.titles) of max(calculateSimilarity(queryNorm, candNorm), tokenRecall(queryNorm, candNorm))` for every original title, keeping the best. `tokenRecall` = fraction of query words found in the candidate string. If a candidate's normalized title starts with the first three normalized query words, floor its score at 0.9. Return the highest-scoring candidate when `score >= 0.35`, else `candidates.first()`. Rewrite `findBestAnimeMatch` to `return rankSearchResults(listOf(cleanQuery), candidates)`.

- [ ] **Step 4: Run test to verify it passes**

Run: `grep -c "fun rankSearchResults" SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt`
Expected: `1` (and the JVM test run in Task 4 prints `[PASS]` for each assertion)

- [ ] **Step 5: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Matcher.kt tests/src/Anime47SearchLadderTest.kt
git commit -m "feat(anime47): rank search candidates against full title with first-result fallback"
```

---

### Task 3: Wire the ladder into the scraper

**Files:**
- Modify: `SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt`

**Interfaces:**
- Consumes: `buildSearchQueries`, `rankSearchResults`, `searchAnime`, `getEpisodes`, `getEpisodeSubtitles`.
- Produces: unchanged `fetchSubtitlesForMedia(rawTitle: String, targetEpisodeNum: Int? = null, alternativeTitles: List<String> = emptyList()): List<SubtitleTrack>`.

- [ ] **Step 1: Rewrite the search section of `fetchSubtitlesForMedia`**

Build the ladder: `buildSearchQueries(parsed.cleanTitle)` followed by the ladder of each parsed alternative title, `distinct()`, `take(MAX_SEARCH_ATTEMPTS)` with `private const val MAX_SEARCH_ATTEMPTS = 6`. Replace the current "search primary title / try alternatives" blocks with a loop over the ladder calling `searchAnime(query)`, stopping at the first non-empty result and remembering the query that produced it. Then call `rankSearchResults(listOf(originalCleanTitle) + parsedAlternativeTitles, searchResults)`; `null` -> `emptyList()`. Keep the cache key `"${originalCleanTitle.lowercase()}_ep_${episodeNum}"`, episode mapping and subtitle fetch unchanged.

- [ ] **Step 2: Compile the whole project**

Run: `python tests/compile_all_kt.py`
Expected: `[+] kotlinc full compilation SUCCEEDED with code 0!`

- [ ] **Step 3: Commit**

```bash
git add SubtitleSuiteEnricher/src/main/kotlin/com/anime47/enricher/Anime47Scraper.kt
git commit -m "feat(anime47): use progressive search ladder in subtitle fetch"
```

---

### Task 4: Test runner + live API verification

**Files:**
- Create: `tests/run_anime47_search_test.py`
- Test: `tests/src/Anime47SearchLadderTest.kt`

**Interfaces:**
- Consumes: `buildSearchQueries`, `rankSearchResults`.
- Produces: `tests/run_anime47_search_test.py` runnable via `python tests/run_anime47_search_test.py`.

- [ ] **Step 1: Complete the test main and create the runner**

Add to `tests/src/Anime47SearchLadderTest.kt`:

```kotlin
fun main() {
    println("=== Anime47 Search Ladder Test Suite ===")
    testBuildSearchQueries()
    testRankSearchResults()
    println("ALL ANIME47 SEARCH LADDER TESTS PASSED")
}
```

Create `tests/run_anime47_search_test.py` modeled on `tests/run_milestone1_tests.py` but using `-cp` jars from `SubtitleSuiteEnricher/.build_cache` (same list as `compile_all_kt.py`), compiling all suite sources plus `tests/src/Anime47SearchLadderTest.kt` with `java -cp <kotlin-compiler.jar> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`, then running `java -cp <out>:<jars> tests.Anime47SearchLadderTestKt`.

- [ ] **Step 2: Run the test suite**

Run: `python tests/run_anime47_search_test.py`
Expected: all assertions print `[PASS]`, last line `ALL ANIME47 SEARCH LADDER TESTS PASSED`, exit 0.

- [ ] **Step 3: Full compile check**

Run: `python tests/compile_all_kt.py`
Expected: `[+] kotlinc full compilation SUCCEEDED with code 0!`

- [ ] **Step 4: Live API verification of the ladder**

For the Magical title, run each ladder query through `curl "https://animevui.com/api/search/full/?keyword=<q>&page=1"` and confirm at least one returns `Magical★Explorer` (id 11287). For the Mezametara title confirm every query is <= 100 chars and at least one returns id 11282. Expected: both shows found.

- [ ] **Step 5: Commit**

```bash
git add tests/run_anime47_search_test.py tests/src/Anime47SearchLadderTest.kt
git commit -m "test(anime47): search ladder test runner and live-API verification"
```
