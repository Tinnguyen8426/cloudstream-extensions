#!/usr/bin/env python3
"""Shared paths for the single unified SubtitleSuiteEnricher extension."""
import os

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SUITE_DIR = os.path.join(ROOT_DIR, "SubtitleSuiteEnricher")
SUITE_SRC = os.path.join(SUITE_DIR, "src", "main", "kotlin")
SUITE_CACHE = os.path.join(SUITE_DIR, ".build_cache")
SUITE_DIST = os.path.join(SUITE_DIR, "dist")
SUITE_CS3_NAME = "SubtitleSuiteEnricher.cs3"
SUITE_CS3 = os.path.join(SUITE_DIST, SUITE_CS3_NAME)
SUITE_PLUGINS_JSON = os.path.join(SUITE_DIST, "plugins.json")
SUITE_REPO_JSON = os.path.join(SUITE_DIST, "repo.json")
ROOT_CS3 = os.path.join(ROOT_DIR, "dist", SUITE_CS3_NAME)
ROOT_PLUGINS_JSON = os.path.join(ROOT_DIR, "plugins.json")
ROOT_REPO_JSON = os.path.join(ROOT_DIR, "repo.json")

PLUGIN_CLASS = "com.subtitlesuite.SubtitleSuitePlugin"
PLUGIN_NAME = "SubtitleSuiteEnricher"
PLUGIN_VERSION = 1
PLUGIN_DISPLAY_NAME = "Subtitle Suite Enricher"

LEGACY_CS3_NAMES = [
    "StremioSubEnricher.cs3",
    "KitsunekkoEnricher.cs3",
    "Anime47Enricher.cs3",
    "AiSubtitleTranslator.cs3",
]
