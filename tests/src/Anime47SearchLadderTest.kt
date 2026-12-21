package tests.anime47

import com.anime47.enricher.Anime47Matcher
import com.anime47.enricher.models.AlternativeTitle
import com.anime47.enricher.models.SearchResult

private fun assertTrue(msg: String, condition: Boolean) {
    if (!condition) {
        System.err.println("  [FAIL] $msg")
        throw AssertionError("Assertion failed: $msg")
    }
    println("  [PASS] $msg")
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) {
        System.err.println("  [FAIL] $msg - Expected '$expected', but got '$actual'")
        throw AssertionError("Assertion failed: $msg - Expected '$expected', but got '$actual'")
    }
    println("  [PASS] $msg")
}

fun testBuildSearchQueries() {
    println("\n>>> testBuildSearchQueries")
    val long = "Mezametara Saikyou Soubi to Uchuusen-mochi datta node, Ikkodate Mezashite Youhei to shite Jiyuu ni Ikitai"
    val q = Anime47Matcher.buildSearchQueries(long)
    assertTrue("long title yields queries", q.isNotEmpty())
    assertTrue("every query <= 100 chars", q.all { it.length <= 100 })
    assertTrue("no duplicates", q.size == q.distinct().size)
    assertTrue("last query has 2 words", q.last().trim().split(Regex("\\s+")).size == 2)
    assertTrue("first query keeps the leading words", q.first().startsWith("Mezametara Saikyou Soubi"))

    assertEquals("short title kept as-is", listOf("Frieren"), Anime47Matcher.buildSearchQueries("Frieren"))
    assertTrue("blank title yields empty list", Anime47Matcher.buildSearchQueries("   ").isEmpty())

    val capped = Anime47Matcher.buildSearchQueries(long, maxLen = 20)
    assertTrue("custom maxLen respected", capped.all { it.length <= 20 })

    val limited = Anime47Matcher.buildSearchQueries(long, maxQueries = 2)
    assertTrue("custom maxQueries respected", limited.size <= 2)

    val punct = Anime47Matcher.buildSearchQueries("Magical★Explorer: Eroge no Yuujin Chara ni Tensei")
    assertTrue("punctuation never sticks to words", punct.none { q -> q.any { it == ':' || it == '★' || it == '-' || it == ',' } })
    assertTrue("all queries are token clean", punct.all { q -> q.split(" ").all { w -> w.all { c -> c.isLetterOrDigit() } } })
}

fun testRankSearchResults() {
    println("\n>>> testRankSearchResults")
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

fun main() {
    println("=== Anime47 Search Ladder Test Suite ===")
    testBuildSearchQueries()
    testRankSearchResults()
    println("ALL ANIME47 SEARCH LADDER TESTS PASSED")
}
