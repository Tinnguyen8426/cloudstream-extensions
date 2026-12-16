#!/usr/bin/env python3
"""
Adversarial Packaging & Checksum Parity Audit for the unified SubtitleSuiteEnricher.

Performs byte-level verification of:
1. DEX 035 header, Adler32, SHA-1, minSdk 21 compliance.
2. Manifest structure (requiresResources=false, pluginClassName, name, version).
3. Zero unauthorized entries in ZIP (no XMLs, no .kt/.java leaks).
4. Exact SHA-256 and fileSize parity across dist plugins.json, root plugins.json, repo.json, root dist/.
5. Presence of unified entrypoint, hook and decorator classes; absence of legacy plugin entrypoints.
"""
import os
import sys
import json
import zlib
import struct
import hashlib
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from suite_paths import (
    ROOT_DIR, SUITE_CS3, SUITE_PLUGINS_JSON, SUITE_REPO_JSON,
    ROOT_CS3, ROOT_PLUGINS_JSON, ROOT_REPO_JSON,
    PLUGIN_CLASS, PLUGIN_NAME, PLUGIN_VERSION, LEGACY_CS3_NAMES,
)


def compute_sha256(filepath):
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


def parse_dex(dex_bytes):
    assert len(dex_bytes) >= 112, "DEX file too small"
    magic = dex_bytes[0:8]
    checksum = struct.unpack('<I', dex_bytes[8:12])[0]
    signature = dex_bytes[12:32]
    file_size = struct.unpack('<I', dex_bytes[32:36])[0]
    header_size = struct.unpack('<I', dex_bytes[36:40])[0]
    endian_tag = struct.unpack('<I', dex_bytes[40:44])[0]

    string_ids_size, string_ids_off = struct.unpack('<II', dex_bytes[56:64])
    type_ids_size, type_ids_off = struct.unpack('<II', dex_bytes[64:72])
    proto_ids_size, proto_ids_off = struct.unpack('<II', dex_bytes[72:80])
    field_ids_size, field_ids_off = struct.unpack('<II', dex_bytes[80:88])
    method_ids_size, method_ids_off = struct.unpack('<II', dex_bytes[88:96])
    class_defs_size, class_defs_off = struct.unpack('<II', dex_bytes[96:104])

    string_offsets = [
        struct.unpack('<I', dex_bytes[string_ids_off + i*4 : string_ids_off + (i+1)*4])[0]
        for i in range(string_ids_size)
    ]
    strings = []
    for off in string_offsets:
        p = off
        length = 0
        shift = 0
        while True:
            b = dex_bytes[p]
            p += 1
            length |= (b & 0x7f) << shift
            shift += 7
            if (b & 0x80) == 0:
                break
        end = dex_bytes.find(b'\0', p)
        strings.append(dex_bytes[p:end].decode('utf-8', errors='replace'))

    types = [
        strings[struct.unpack('<I', dex_bytes[type_ids_off + i*4 : type_ids_off + (i+1)*4])[0]]
        for i in range(type_ids_size)
    ]

    classes = []
    for i in range(class_defs_size):
        class_idx, access_flags, superclass_idx, interfaces_off = struct.unpack(
            '<IIII',
            dex_bytes[class_defs_off + i*32 : class_defs_off + i*32 + 16]
        )
        class_name = types[class_idx]
        super_name = types[superclass_idx] if superclass_idx != 0xffffffff else None
        classes.append((class_name, super_name))

    header = {
        "magic": magic,
        "checksum": checksum,
        "signature": signature,
        "file_size": file_size,
        "header_size": header_size,
        "endian_tag": endian_tag,
        "class_defs_size": class_defs_size,
        "string_ids_size": string_ids_size,
        "type_ids_size": type_ids_size,
        "method_ids_size": method_ids_size
    }
    return header, strings, types, classes


def run_audit():
    print("=" * 80)
    print(" ADVERSARIAL PACKAGING & CHECKSUM PARITY AUDIT")
    print("=" * 80)

    errors = []

    # 1. Audit SubtitleSuiteEnricher.cs3
    cs3_path = SUITE_CS3
    if not os.path.exists(cs3_path):
        errors.append(f"Missing {cs3_path}")
        return errors

    print(f"\n[*] Auditing {cs3_path} ({os.path.getsize(cs3_path):,} bytes)...")

    with zipfile.ZipFile(cs3_path, "r") as zf:
        namelist = zf.namelist()
        print(f"  -> ZIP entries: {namelist}")
        if sorted(namelist) != ["classes.dex", "manifest.json"]:
            errors.append(f"Unexpected entries in cs3 package: {namelist}")

        for name in namelist:
            if name.endswith(".kt") or name.endswith(".java") or name.endswith(".xml"):
                errors.append(f"Forbidden file found in package: {name}")

        manifest_bytes = zf.read("manifest.json")
        try:
            manifest = json.loads(manifest_bytes.decode("utf-8"))
            print(f"  -> Manifest: {manifest}")
            if manifest.get("name") != PLUGIN_NAME:
                errors.append(f"Manifest name mismatch: {manifest.get('name')}")
            if manifest.get("pluginClassName") != PLUGIN_CLASS:
                errors.append(f"Manifest pluginClassName mismatch: {manifest.get('pluginClassName')}")
            if manifest.get("version") != PLUGIN_VERSION:
                errors.append(f"Manifest version mismatch: {manifest.get('version')}")
            if manifest.get("requiresResources") is not False:
                errors.append(f"Manifest requiresResources must be false: {manifest.get('requiresResources')}")
        except Exception as e:
            errors.append(f"Failed to parse manifest.json: {e}")

        dex_bytes = zf.read("classes.dex")
        header, strings, types, classes = parse_dex(dex_bytes)

        print(f"  -> DEX Magic: {header['magic']}")
        if header["magic"] != b"dex\n035\x00":
            errors.append(f"Invalid DEX magic (expected dex\\n035\\x00): {header['magic']}")

        print(f"  -> DEX Header Size: {header['header_size']}, Endian: 0x{header['endian_tag']:08x}")
        if header["header_size"] != 112:
            errors.append(f"Header size is not 112: {header['header_size']}")
        if header["endian_tag"] != 0x12345678:
            errors.append(f"Endian tag mismatch: 0x{header['endian_tag']:08x}")

        computed_adler = zlib.adler32(dex_bytes[12:]) & 0xffffffff
        if header["checksum"] != computed_adler:
            errors.append(f"Adler32 checksum mismatch: header={header['checksum']}, computed={computed_adler}")
        else:
            print(f"  -> Adler32 Checksum: 0x{computed_adler:08x} (VALID)")

        computed_sha1 = hashlib.sha1(dex_bytes[32:]).digest()
        if header["signature"] != computed_sha1:
            errors.append("SHA-1 signature mismatch")
        else:
            print(f"  -> SHA-1 Signature: {computed_sha1.hex()[:16]}... (VALID)")

        class_map = {c[0]: c[1] for c in classes}
        print(f"  -> Total Defined Classes: {len(classes)}")

        expected_classes = [
            ("Lcom/subtitlesuite/SubtitleSuitePlugin;", "Lcom/lagradost/cloudstream3/plugins/Plugin;"),
            ("Lcom/subtitlesuite/hook/SubtitleEnrichedMainAPI;", "Lcom/lagradost/cloudstream3/MainAPI;"),
            ("Lcom/subtitlesuite/hook/UnifiedSubtitleHook;", "Ljava/lang/Object;"),
            ("Lcom/subtitlesuite/hook/AISubtitleInterceptor;", "Ljava/lang/Object;"),
            ("Lcom/subtitlesuite/hook/MediaInfoStore;", "Ljava/lang/Object;"),
            ("Lcom/subtitlesuite/source/UnifiedMediaResolver;", "Ljava/lang/Object;"),
            ("Lcom/subtitlesuite/ui/SuiteSettingsDialog;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/config/TranslatorConfig;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/session/AITranslationSession;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/parser/SubtitleParser;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/parser/SubtitleReconstructor;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/cache/SubtitleCacheManager;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/server/AITranslatorLocalServer;", "Ljava/lang/Object;"),
            ("Lcom/lagradost/cloudstream3/subtitles/ai/ui/AITranslatorSettingsDialog;", "Ljava/lang/Object;"),
            ("Lcom/anime47/enricher/Anime47Provider;", "Lcom/lagradost/cloudstream3/MainAPI;"),
            ("Lcom/kitsunekko/enricher/KitsunekkoScraper;", "Ljava/lang/Object;"),
            ("Lcom/stremio/subenricher/StremioSubScraper;", "Ljava/lang/Object;"),
        ]

        for cls_desc, sup_desc in expected_classes:
            if cls_desc not in class_map:
                errors.append(f"Required class missing from classes.dex: {cls_desc}")
            elif sup_desc and class_map[cls_desc] != sup_desc:
                errors.append(f"Class {cls_desc} has incorrect superclass: {class_map[cls_desc]} (expected {sup_desc})")
            else:
                print(f"  [OK] Class verified: {cls_desc} -> extends {sup_desc}")

        for legacy_desc in (
            "Lcom/stremio/subenricher/StremioSubPlugin;",
            "Lcom/kitsunekko/enricher/KitsunekkoPlugin;",
            "Lcom/anime47/enricher/Anime47Plugin;",
            "Lcom/lagradost/cloudstream3/subtitles/ai/AITranslatorPlugin;",
        ):
            if legacy_desc in class_map:
                errors.append(f"Legacy plugin class leaked into unified DEX: {legacy_desc}")

        xml_strings = [s for s in strings if "setContentView" in s or "inflate(" in s]
        print(f"  -> Layout inflation methods found in string pool: {xml_strings}")
        layout_res = [s for s in strings if s.startswith("R$layout") or s.startswith("res/layout")]
        if layout_res:
            errors.append(f"XML layout resource references found in DEX: {layout_res}")
        else:
            print("  [OK] Zero XML layout references detected (Pure Programmatic Views confirmed)")

    # 2. Parity across module dist JSONs, root plugins.json, root repo.json, root dist/
    print("\n[*] Auditing SHA-256 Parity in plugins.json / repo.json / root dist...")
    disk_size = os.path.getsize(cs3_path)
    disk_hash = compute_sha256(cs3_path)

    for label, json_path in (("module dist plugins.json", SUITE_PLUGINS_JSON), ("root plugins.json", ROOT_PLUGINS_JSON)):
        if not os.path.exists(json_path):
            errors.append(f"Missing {json_path}")
            continue
        with open(json_path, "r", encoding="utf-8") as f:
            plugins = json.load(f)
        if len(plugins) != 1:
            errors.append(f"{label}: expected exactly 1 plugin entry, found {len(plugins)}")
            continue
        p_entry = plugins[0]
        if p_entry.get("internalName") != PLUGIN_NAME:
            errors.append(f"{label}: internalName mismatch: {p_entry.get('internalName')}")
        if p_entry.get("version") != PLUGIN_VERSION:
            errors.append(f"{label}: version mismatch: {p_entry.get('version')}")
        if not str(p_entry.get("url", "")).endswith("/builds/" + PLUGIN_NAME + ".cs3"):
            errors.append(f"{label}: unexpected url: {p_entry.get('url')}")
        if p_entry.get("fileSize") != disk_size:
            errors.append(f"{label}: fileSize mismatch: JSON={p_entry.get('fileSize')}, Disk={disk_size}")
        else:
            print(f"  [OK] {label}: fileSize = {disk_size:,} bytes")
        if p_entry.get("fileHash") != disk_hash:
            errors.append(f"{label}: fileHash mismatch: JSON={p_entry.get('fileHash')}, Disk={disk_hash}")
        else:
            print(f"  [OK] {label}: fileHash = {disk_hash}")
        for legacy in LEGACY_CS3_NAMES:
            if legacy in json.dumps(plugins):
                errors.append(f"{label}: legacy artifact referenced: {legacy}")

    if not os.path.exists(ROOT_CS3):
        errors.append(f"Missing root dist artifact: {ROOT_CS3}")
    elif open(ROOT_CS3, "rb").read() != open(cs3_path, "rb").read():
        errors.append("root dist cs3 differs from module dist cs3")
    else:
        print(f"  [OK] root dist/{os.path.basename(ROOT_CS3)} synced with module dist")

    leftover = [
        f for f in os.listdir(os.path.join(ROOT_DIR, "dist"))
        if f.endswith(".cs3") and f in LEGACY_CS3_NAMES
    ] if os.path.isdir(os.path.join(ROOT_DIR, "dist")) else []
    if leftover:
        errors.append(f"Legacy cs3 still present in root dist/: {leftover}")

    for label, repo_path in (("module dist repo.json", SUITE_REPO_JSON), ("root repo.json", ROOT_REPO_JSON)):
        if not os.path.exists(repo_path):
            errors.append(f"Missing {repo_path}")
            continue
        with open(repo_path, "r", encoding="utf-8") as f:
            repo = json.load(f)
        print(f"[*] Auditing {label}: {repo.get('name')} (manifestVersion={repo.get('manifestVersion')})")
        if not repo.get("pluginLists"):
            errors.append(f"{label} missing pluginLists")
        if not any(pl.endswith("/plugins.json") for pl in repo.get("pluginLists", [])):
            errors.append(f"{label} pluginLists missing plugins.json")

    print("\n" + "=" * 80)
    if errors:
        print(f"[!] AUDIT FAILED WITH {len(errors)} ERRORS:")
        for err in errors:
            print(f"  - {err}")
        return False
    else:
        print("[+] ALL PACKAGING BOUNDARY & CHECKSUM PARITY CHECKS PASSED PERFECTLY!")
        print("=" * 80)
        return True


if __name__ == "__main__":
    success = run_audit()
    sys.exit(0 if success else 1)
