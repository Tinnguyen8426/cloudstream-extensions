#!/usr/bin/env bash
# Rebuilds the extension, syncs the root repo metadata, and republishes the
# feat-test/ TV repository (artifact + plugins.json with size/hash/version).
#
# Usage: bash make_feat_test_repo.sh [branch]
#   branch defaults to the current git branch.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"

BRANCH="${1:-$(git branch --show-current)}"
if [ -z "$BRANCH" ]; then
    echo "[!] Detached HEAD: pass the branch name explicitly, e.g. bash make_feat_test_repo.sh feat/my-branch" >&2
    exit 1
fi
REPO_SLUG="Tinnguyen8426/cloudstream-extensions"
RAW_BASE="https://raw.githubusercontent.com/${REPO_SLUG}/${BRANCH}/feat-test"

echo "[*] Building extension..."
python3 SubtitleSuiteEnricher/build_plugin.py > /dev/null
python3 make_repo.py > /dev/null

CS3_SRC="SubtitleSuiteEnricher/dist/SubtitleSuiteEnricher.cs3"
CS3_DST="feat-test/SubtitleSuiteEnricher.cs3"
mkdir -p feat-test
cp "$CS3_SRC" "$CS3_DST"

SIZE=$(stat -c %s "$CS3_DST")
HASH="sha256-$(sha256sum "$CS3_DST" | cut -d' ' -f1)"
VERSION=$(python3 -c "import json;print(json.load(open('SubtitleSuiteEnricher/.build_cache/manifest.json'))['version'])")

cat > feat-test/plugins.json <<EOF
[
    {
        "url": "${RAW_BASE}/SubtitleSuiteEnricher.cs3",
        "status": 1,
        "version": ${VERSION},
        "name": "Subtitle Suite Enricher (feat test)",
        "internalName": "SubtitleSuiteEnricher",
        "authors": ["Subtitle Suite"],
        "description": "Bản test nhánh ${BRANCH}: chẩn đoán crash trên TV, hoãn phụ đề tới khi player sẵn sàng, giới hạn tài nguyên cho máy yếu.",
        "fileSize": ${SIZE},
        "fileHash": "${HASH}"
    }
]
EOF

cat > feat-test/repo.json <<EOF
{
    "name": "Subtitle Suite - Feat Test",
    "iconUrl": "https://raw.githubusercontent.com/recloudstream/cloudstream/master/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
    "description": "Kho test nhánh ${BRANCH}",
    "manifestVersion": 1,
    "pluginLists": [
        "${RAW_BASE}/plugins.json"
    ]
}
EOF

echo "[+] feat-test repo updated for branch '${BRANCH}' (version ${VERSION}, ${SIZE} bytes, ${HASH})"
echo "    TV repo URL: ${RAW_BASE}/repo.json"
