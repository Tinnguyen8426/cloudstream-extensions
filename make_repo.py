#!/usr/bin/env python3
import os
import json
import hashlib
import shutil

REPO_OWNER = "Tinnguyen8426"
REPO_NAME = "cloudstream-extensions"
BASE_URL = f"https://raw.githubusercontent.com/{REPO_OWNER}/{REPO_NAME}/builds"

ROOT_DIR = os.path.dirname(os.path.abspath(__file__))
MODULE_DIR = os.path.join(ROOT_DIR, "SubtitleSuiteEnricher")
MODULE_DIST = os.path.join(MODULE_DIR, "dist")
CS3_NAME = "SubtitleSuiteEnricher.cs3"
CS3_PATH = os.path.join(MODULE_DIST, CS3_NAME)


def compute_sha256(filepath):
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


if not os.path.exists(CS3_PATH):
    raise SystemExit(f"Missing built package: {CS3_PATH}. Run python SubtitleSuiteEnricher/build_plugin.py first.")

file_size = os.path.getsize(CS3_PATH)
file_hash = compute_sha256(CS3_PATH)

# Single source of truth for the version: the manifest packaged in the artifact.
plugin_version = None
try:
    import zipfile
    with zipfile.ZipFile(CS3_PATH) as _zf:
        plugin_version = int(json.loads(_zf.read("manifest.json").decode("utf-8"))["version"])
except Exception:
    plugin_version = None
if plugin_version is None:
    # Loud, not silent: a wrong version makes CloudStream never offer the update.
    raise SystemExit("Cannot read version from the packaged manifest.json; rebuild with build_plugin.py.")

plugins = [
    {
        "url": f"{BASE_URL}/{CS3_NAME}",
        "status": 1,
        "version": plugin_version,
        "name": "Subtitle Suite Enricher",
        "internalName": "SubtitleSuiteEnricher",
        "authors": [
            "Subtitle Suite"
        ],
        "description": "Bộ phụ đề tổng hợp cho CloudStream: tự động trích xuất và nhúng phụ đề tiếng Việt (Anime47), tiếng Nhật (Kitsunekko), đa ngôn ngữ (Stremio: Kitsu, OpenSubtitles v3, SubSense, Cinemeta, Custom Addons) và dịch phụ đề tự động bằng AI (Gemini, OpenAI, Claude).",
        "fileSize": file_size,
        "repositoryUrl": f"https://github.com/{REPO_OWNER}/{REPO_NAME}",
        "language": "vi",
        "tvTypes": [
            "Anime",
            "AnimeMovie",
            "OVA",
            "Movie",
            "TvSeries",
            "AsianDrama",
            "Live"
        ],
        "iconUrl": "https://translate.google.com/favicon.ico",
        "apiVersion": 1,
        "fileHash": file_hash
    }
]

repo_data = {
    "name": "CloudStream Subtitle Suite",
    "iconUrl": "https://raw.githubusercontent.com/recloudstream/cloudstream/master/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
    "description": "Kho tiện ích mở rộng phụ đề tổng hợp cho CloudStream (Anime47, Kitsunekko, Stremio, AI Translator)",
    "manifestVersion": 1,
    "pluginLists": [
        f"{BASE_URL}/plugins.json"
    ]
}

# Write root repo.json & plugins.json
with open(os.path.join(ROOT_DIR, "plugins.json"), "w", encoding="utf-8") as f:
    json.dump(plugins, f, indent=4, ensure_ascii=False)

with open(os.path.join(ROOT_DIR, "repo.json"), "w", encoding="utf-8") as f:
    json.dump(repo_data, f, indent=4, ensure_ascii=False)

# Update module dist jsons
with open(os.path.join(MODULE_DIST, "plugins.json"), "w", encoding="utf-8") as f:
    json.dump(plugins, f, indent=4, ensure_ascii=False)

sub_repo = {
    "name": "Subtitle Suite Repo",
    "iconUrl": plugins[0]["iconUrl"],
    "description": plugins[0]["description"],
    "manifestVersion": 1,
    "pluginLists": [
        f"{BASE_URL}/plugins.json"
    ]
}
with open(os.path.join(MODULE_DIST, "repo.json"), "w", encoding="utf-8") as f:
    json.dump(sub_repo, f, indent=4, ensure_ascii=False)

# Synchronize root dist/ directory with the single unified extension
root_dist = os.path.join(ROOT_DIR, "dist")
os.makedirs(root_dist, exist_ok=True)
for old in os.listdir(root_dist):
    if old.endswith(".cs3") and old != CS3_NAME:
        old_path = os.path.join(root_dist, old)
        if os.path.isfile(old_path):
            os.remove(old_path)
shutil.copy2(CS3_PATH, os.path.join(root_dist, CS3_NAME))

with open(os.path.join(root_dist, "plugins.json"), "w", encoding="utf-8") as f:
    json.dump(plugins, f, indent=4, ensure_ascii=False)

with open(os.path.join(root_dist, "repo.json"), "w", encoding="utf-8") as f:
    json.dump(sub_repo, f, indent=4, ensure_ascii=False)

print("[+] Successfully generated plugins.json, repo.json and dist/ for SubtitleSuiteEnricher!")
