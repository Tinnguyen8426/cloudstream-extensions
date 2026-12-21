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


def _read_plugin_version() -> int:
    """Single source of truth: the built module manifest, else the build script."""
    import json
    import re
    manifest = os.path.join(SUITE_CACHE, "manifest.json")
    try:
        with open(manifest, "r", encoding="utf-8") as f:
            return int(json.load(f)["version"])
    except Exception:
        pass
    try:
        with open(os.path.join(SUITE_DIR, "build_plugin.py"), "r", encoding="utf-8") as f:
            match = re.search(r"^PLUGIN_VERSION\s*=\s*(\d+)", f.read(), re.MULTILINE)
        if match:
            return int(match.group(1))
    except Exception:
        pass
    # Loud, not silent: a wrong version makes CloudStream never offer the update.
    import warnings
    warnings.warn("Could not read PLUGIN_VERSION from manifest.json or build_plugin.py; defaulting to 1")
    return 1


PLUGIN_VERSION = _read_plugin_version()
PLUGIN_DISPLAY_NAME = "Subtitle Suite Enricher"

LEGACY_CS3_NAMES = [
    "StremioSubEnricher.cs3",
    "KitsunekkoEnricher.cs3",
    "Anime47Enricher.cs3",
    "AiSubtitleTranslator.cs3",
]
