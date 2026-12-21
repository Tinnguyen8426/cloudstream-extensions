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
    assertTrue("last query is the shortest", q.last().length <= q.first().length)
    assertTrue("first query keeps the leading words", q.first().startsWith("Mezametara Saikyou Soubi"))

    assertEquals("short title kept as-is", listOf("Frieren"), Anime47Matcher.buildSearchQueries("Frieren"))
    assertTrue("blank title yields empty list", Anime47Matcher.buildSearchQueries("   ").isEmpty())

    val capped = Anime47Matcher.buildSearchQueries(long, maxLen = 20)
    assertTrue("custom maxLen respected", capped.all { it.length <= 20 })

    val limited = Anime47Matcher.buildSearchQueries(long, maxQueries = 2)
    assertTrue("custom maxQueries respected", limited.size <= 2)

    val punct = Anime47Matcher.buildSearchQueries("Magical★Explorer: Eroge no Yuujin Chara ni Tensei")
    assertTrue("de-punctuated variant exists", punct.any { query -> query.split(" ").all { w -> w.all { c -> c.isLetterOrDigit() } } })
    assertTrue("ladder interleaves both spellings", punct.first().contains(":") && punct.drop(1).any { !it.contains(":") })

    // Regression: titles stored with ':' '.' '\'' must still be tried in their punctuated form first,
    // because the API only matches "Re:Zero" / "Dr. Stone" / "JoJo's", not their de-punctuated variants.
    val reZero = Anime47Matcher.buildSearchQueries("Re:Zero kara Hajimeru Isekai Seikatsu")
    assertTrue("Re:Zero punctuated form tried first", reZero.first() == "Re:Zero kara Hajimeru Isekai Seikatsu")
    assertTrue("Re:Zero has a de-punctuated step", reZero.any { it == "Re Zero kara Hajimeru Isekai Seikatsu" })
    assertTrue("Dr. Stone punctuated form tried", Anime47Matcher.buildSearchQueries("Dr. Stone").first() == "Dr. Stone")
    assertTrue("JoJo's punctuated form tried", Anime47Matcher.buildSearchQueries("JoJo's Bizarre Adventure").first() == "JoJo's Bizarre Adventure")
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

    // Exact show must beat its sequels/movies regardless of API order.
    val naruto = SearchResult(id = 20, title = "Naruto")
    val shippuden = SearchResult(id = 21, title = "Naruto Shippuden")
    assertEquals("Naruto beats Shippuden (order A)", naruto, Anime47Matcher.rankSearchResults(listOf("Naruto"), listOf(shippuden, naruto)))
    assertEquals("Naruto beats Shippuden (order B)", naruto, Anime47Matcher.rankSearchResults(listOf("Naruto"), listOf(naruto, shippuden)))
    val onePiece = SearchResult(id = 30, title = "One Piece")
    val filmRed = SearchResult(id = 31, title = "One Piece Film: Red")
    assertEquals("One Piece beats Film Red", onePiece, Anime47Matcher.rankSearchResults(listOf("One Piece"), listOf(filmRed, onePiece)))
    val frieren = SearchResult(id = 40, title = "Sousou no Frieren")
    val frieren2 = SearchResult(id = 41, title = "Sousou no Frieren 2nd Season")
    assertEquals("Frieren beats 2nd Season", frieren, Anime47Matcher.rankSearchResults(listOf("Sousou no Frieren"), listOf(frieren2, frieren)))
}

fun main() {
    println("=== Anime47 Search Ladder Test Suite ===")
    testBuildSearchQueries()
    testRankSearchResults()
    println("ALL ANIME47 SEARCH LADDER TESTS PASSED")
}
