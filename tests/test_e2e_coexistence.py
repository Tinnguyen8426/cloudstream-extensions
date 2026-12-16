#!/usr/bin/env python3
"""
E2E Unified SubtitleSuiteEnricher Coexistence and Packaging Test Suite.
Verifies the single-artifact packaging contract and executes the Kotlin JVM chain tests.
"""
import os
import sys
import json
import zipfile
import hashlib
import subprocess
import unittest

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from suite_paths import (
    ROOT_DIR, SUITE_DIR, SUITE_DIST, SUITE_CS3, SUITE_PLUGINS_JSON, SUITE_REPO_JSON,
    ROOT_CS3, ROOT_PLUGINS_JSON, ROOT_REPO_JSON,
    PLUGIN_CLASS, PLUGIN_NAME, PLUGIN_VERSION, PLUGIN_DISPLAY_NAME, LEGACY_CS3_NAMES,
)

TEST_DIR = os.path.join(ROOT_DIR, "tests")


def compute_sha256(filepath):
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


class TestUnifiedPackagingAndIntegrity(unittest.TestCase):
    """Verifies build_plugin.py outputs for the single unified SubtitleSuiteEnricher."""

    def test_suite_package_contents_and_metadata(self):
        self.assertTrue(os.path.exists(SUITE_CS3), f"Missing {SUITE_CS3}")
        filesize = os.path.getsize(SUITE_CS3)
        self.assertGreater(filesize, 5000, "Package size suspiciously small")

        with zipfile.ZipFile(SUITE_CS3, "r") as zf:
            namelist = zf.namelist()
            self.assertEqual(sorted(namelist), ["classes.dex", "manifest.json"])
            manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
            self.assertEqual(manifest["name"], PLUGIN_NAME)
            self.assertEqual(manifest["pluginClassName"], PLUGIN_CLASS)
            self.assertEqual(manifest["version"], PLUGIN_VERSION)
            self.assertFalse(manifest.get("requiresResources", True))

        with open(SUITE_PLUGINS_JSON, "r", encoding="utf-8") as f:
            plugins_data = json.load(f)
        self.assertEqual(len(plugins_data), 1)
        p_entry = plugins_data[0]
        self.assertEqual(p_entry["name"], PLUGIN_DISPLAY_NAME)
        self.assertEqual(p_entry["internalName"], PLUGIN_NAME)
        self.assertEqual(p_entry["version"], PLUGIN_VERSION)
        self.assertEqual(p_entry["status"], 1)
        self.assertTrue(p_entry["url"].endswith(f"/builds/{PLUGIN_NAME}.cs3"))

        with open(SUITE_REPO_JSON, "r", encoding="utf-8") as f:
            repo_data = json.load(f)
        self.assertIn("pluginLists", repo_data)
        self.assertTrue(any(pl.endswith("/plugins.json") for pl in repo_data["pluginLists"]))

        calculated_hash = compute_sha256(SUITE_CS3)
        self.assertEqual(p_entry["fileHash"], calculated_hash, "plugins.json hash mismatch")
        self.assertEqual(p_entry["fileSize"], filesize, "plugins.json filesize mismatch")

    def test_root_repo_points_to_single_unified_plugin(self):
        for path in (ROOT_PLUGINS_JSON, ROOT_REPO_JSON, ROOT_CS3):
            self.assertTrue(os.path.exists(path), f"Missing {path}")

        with open(ROOT_PLUGINS_JSON, "r", encoding="utf-8") as f:
            root_plugins = json.load(f)
        self.assertEqual([p["internalName"] for p in root_plugins], [PLUGIN_NAME])

        with open(ROOT_REPO_JSON, "r", encoding="utf-8") as f:
            root_repo = json.load(f)
        self.assertTrue(root_repo.get("pluginLists"), "root repo.json missing pluginLists")

        self.assertEqual(compute_sha256(ROOT_CS3), compute_sha256(SUITE_CS3),
                         "root dist cs3 differs from module dist")
        self.assertEqual(open(ROOT_CS3, "rb").read(), open(SUITE_CS3, "rb").read())

        dist_entries = os.listdir(os.path.join(ROOT_DIR, "dist"))
        for legacy in LEGACY_CS3_NAMES:
            self.assertNotIn(legacy, dist_entries, f"Legacy artifact still present: {legacy}")


class TestKotlinJvmSuiteChain(unittest.TestCase):
    """Executes tests/run_kotlin_e2e.py which runs UnifiedSuiteChainTest on host JVM."""

    def test_execute_kotlin_jvm_chain_suite(self):
        script_path = os.path.join(TEST_DIR, "run_kotlin_e2e.py")
        ret = subprocess.run([sys.executable, script_path], capture_output=True, text=True,
                             encoding="utf-8", errors="replace")
        print("\n--- Kotlin E2E Test Output ---")
        print(ret.stdout)
        if ret.stderr:
            print("--- STDERR ---")
            print(ret.stderr)

        self.assertEqual(ret.returncode, 0, f"Kotlin test harness failed with exit code {ret.returncode}")
        self.assertIn("0 FAILED", ret.stdout)
        self.assertIn("ALL UNIFIED SUITE CHAIN TESTS PASSED SUCCESSFULLY!", ret.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
