#!/usr/bin/env python3
"""
Live-API verification of the Anime47 search ladder using the real production matcher.
Compiles the suite sources with a small Kotlin harness that prints the ladder for the two
known-broken long titles, then queries the real Anime47 search API for each ladder step.
"""
import json
import os
import subprocess
import sys
import urllib.parse
import urllib.request

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SUITE_DIR = os.path.join(ROOT_DIR, "SubtitleSuiteEnricher")
CACHE = os.path.join(SUITE_DIR, ".build_cache")
OUT_DIR = os.path.join(ROOT_DIR, "tests", "build", "anime47_live_ladder")
HARNESS = os.path.join(OUT_DIR, "Anime47LadderHarness.kt")
MAIN_CLASS = "tests.anime47.live.Anime47LadderHarnessKt"

CASES = [
    (
        "Magical Explorer (expect id 11287)",
        "Magical★Explorer: Eroge no Yuujin Chara ni Tensei Shitakedo, Game Chishiki Tsukatte Jiyuu ni Ikiru",
        11287,
    ),
    (
        "Mezametara (expect id 11282)",
        "Mezametara Saikyou Soubi to Uchuusen-mochi datta node, Ikkodate Mezashite Youhei to shite Jiyuu ni Ikitai",
        11282,
    ),
]

HARNESS_SRC = '''
package tests.anime47.live

import com.anime47.enricher.Anime47Matcher
import com.anime47.enricher.models.AlternativeTitle
import com.anime47.enricher.models.SearchResult

fun main(args: Array<String>) {
    val parsed = Anime47Matcher.parseMediaInfo(args[0])
    val ladder = Anime47Matcher.buildSearchQueries(parsed.cleanTitle)
    println("CLEAN=" + parsed.cleanTitle)
    for (q in ladder) println("Q=" + q)
    // Rank the candidates exactly like production does, using id|title lines on stdin.
    val candidates = generateSequence(::readLine).filter { it.isNotBlank() }.map { line ->
        val id = line.substringBefore("|").toInt()
        val title = line.substringAfter("|")
        SearchResult(id = id, title = title, titles = emptyList<AlternativeTitle>())
    }.toList()
    println("RANKED=" + (Anime47Matcher.rankSearchResults(listOf(parsed.cleanTitle), candidates)?.id ?: "null"))
}
'''


def compile_harness():
    os.makedirs(OUT_DIR, exist_ok=True)
    os.environ["JAVA_TOOL_OPTIONS"] = "-Dfile.encoding=UTF-8"
    with open(HARNESS, "w", encoding="utf-8") as f:
        f.write(HARNESS_SRC)
    compiler_jar = os.path.join(CACHE, "kotlinc-2.1.0", "lib", "kotlin-compiler.jar")
    cp_jars = [
        os.path.join(CACHE, "android.jar"),
        os.path.join(CACHE, "cloudstream.jar"),
        os.path.join(CACHE, "okio.jar"),
        os.path.join(CACHE, "jackson-core.jar"),
        os.path.join(CACHE, "jackson-databind.jar"),
        os.path.join(CACHE, "jackson-module-kotlin.jar"),
        os.path.join(CACHE, "jackson-annotations.jar"),
        os.path.join(CACHE, "okhttp.jar"),
        os.path.join(CACHE, "nicehttp.jar"),
        os.path.join(CACHE, "gson.jar"),
        os.path.join(CACHE, "kotlinx-coroutines.jar"),
        os.path.join(CACHE, "kotlinx-serialization-core.jar"),
        os.path.join(CACHE, "kotlinx-serialization-json.jar"),
        os.path.join(CACHE, "kotlinc-2.1.0", "lib", "kotlin-stdlib.jar"),
        os.path.join(CACHE, "kotlinc-2.1.0", "lib", "kotlin-reflect.jar"),
    ]
    src_files = []
    for r, _, fs in os.walk(os.path.join(SUITE_DIR, "src", "main", "kotlin", "com", "anime47")):
        for f in fs:
            if f.endswith(".kt"):
                src_files.append(os.path.join(r, f))
    src_files.append(HARNESS)
    cmd = [
        "java", "-cp", compiler_jar,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-cp", os.pathsep.join(cp_jars),
        "-d", OUT_DIR,
        "-jvm-target", "11",
        "-Xskip-metadata-version-check",
        "-no-reflect",
    ] + src_files
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0:
        print(res.stdout)
        print(res.stderr)
        sys.exit(res.returncode)
    return cp_jars


def ladder_for(cp_jars, title, candidates):
    run_cp = os.pathsep.join([OUT_DIR] + cp_jars)
    stdin_text = "\n".join("%d|%s" % (cid, ctitle) for cid, ctitle in candidates)
    res = subprocess.run(
        ["java", "-Dfile.encoding=UTF-8", "-cp", run_cp, MAIN_CLASS, title],
        input=stdin_text, capture_output=True, text=True,
    )
    if res.returncode != 0:
        print(res.stderr)
        sys.exit(res.returncode)
    clean = None
    ranked = None
    queries = []
    for line in res.stdout.splitlines():
        if line.startswith("CLEAN="):
            clean = line[len("CLEAN="):]
        elif line.startswith("Q="):
            queries.append(line[len("Q="):])
        elif line.startswith("RANKED="):
            ranked = line[len("RANKED="):]
    return clean, queries, ranked


def search_api(query):
    url = "https://animevui.com/api/search/full/?keyword=%s&page=1" % urllib.parse.quote(query)
    req = urllib.request.Request(url, headers={
        "Accept": "application/json",
        "Origin": "https://anime47.best",
        "Referer": "https://anime47.best/",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    })
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main():
    cp_jars = compile_harness()
    failures = 0
    for label, title, expected_id in CASES:
        print("\n== " + label)
        clean, queries, _ = ladder_for(cp_jars, title, [])
        print("  clean title: " + str(clean))
        hit = False
        for q in queries:
            if len(q) > 100:
                print("  [FAIL] query over 100 chars: " + q)
                failures += 1
                continue
            data = search_api(q)
            results = data.get("results") or []
            ids = [r.get("id") for r in results]
            mark = "HIT" if expected_id in ids else "miss"
            print("  [%s] (%d chars) '%s' -> %s" % (mark, len(q), q, ids[:5]))
            if expected_id in ids:
                print("  [%s] first result is the expected anime" % ("PASS" if ids[0] == expected_id else "WARN"))
                candidates = [(r.get("id"), r.get("title") or "") for r in results if r.get("id") is not None]
                _, _, ranked = ladder_for(cp_jars, title, candidates)
                print("  ranking picked: %s (expected %d)" % (ranked, expected_id))
                if ranked == str(expected_id):
                    print("  [PASS] %s resolved and ranked correctly" % label)
                    hit = True
                else:
                    print("  [FAIL] %s found but ranking picked the wrong entry" % label)
                break
        if not hit:
            print("  [FAIL] %s not resolved by any ladder step" % label)
            failures += 1
    if failures:
        print("\nLIVE VERIFICATION FAILED: %d failure(s)" % failures)
        sys.exit(1)
    print("\nLIVE VERIFICATION PASSED")


if __name__ == "__main__":
    main()
