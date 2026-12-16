#!/usr/bin/env python3
"""
Adversarial Packaging & DEX Bytecode Boundary Test Suite for SubtitleSuiteEnricher.

Adversarially stress tests:
1. The single .cs3 zip archive for boundary defects:
   - Extra unauthorized files detection (only classes.dex + manifest.json)
   - Corrupt header / truncated zip / zero-byte zip tests
   - File permission and attribute verification
2. classes.dex disassembly and inspection:
   - Valid DEX 035 magic header, Adler32 checksum, SHA1 signature, file size parity
   - Endianness (0x12345678) and header size (0x70)
   - Entry point class exists and extends Plugin; enricher wrapper extends MainAPI
   - Zero unresolved external dependencies (only standard Android/CloudStream/bundled libs)
   - Legacy per-extension plugin classes are absent
3. Checksum tampering detection:
   - Byte-level modifications invalidate repo.json / plugins.json SHA256 hashes
4. Single-artifact parity across module dist, root plugins.json, repo.json and root dist/
"""
import os
import sys
import json
import struct
import zlib
import hashlib
import zipfile
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from suite_paths import (
    ROOT_DIR,
    SUITE_CS3,
    SUITE_PLUGINS_JSON,
    SUITE_DIR,
    ROOT_CS3,
    ROOT_PLUGINS_JSON,
    ROOT_REPO_JSON,
    PLUGIN_CLASS,
    PLUGIN_NAME,
    PLUGIN_VERSION,
    PLUGIN_DISPLAY_NAME,
    LEGACY_CS3_NAMES,
)


def compute_sha256(filepath_or_bytes):
    h = hashlib.sha256()
    if isinstance(filepath_or_bytes, bytes):
        h.update(filepath_or_bytes)
    else:
        with open(filepath_or_bytes, "rb") as f:
            while chunk := f.read(65536):
                h.update(chunk)
    return "sha256-" + h.hexdigest()


def parse_dex(dex_bytes):
    """Parses a DEX binary and returns header dict, strings, types, and classes."""
    assert len(dex_bytes) >= 112, "DEX file too small for header"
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


class TestUnifiedPackageBoundary(unittest.TestCase):
    """Adversarially tests the unified .cs3 archive for boundary defects and integrity."""

    def test_suite_cs3_unauthorized_files(self):
        """Asserts .cs3 contains ONLY authorized runtime entries: classes.dex and manifest.json."""
        with zipfile.ZipFile(SUITE_CS3, "r") as zf:
            namelist = zf.namelist()
            self.assertEqual(
                sorted(namelist),
                ["classes.dex", "manifest.json"],
                f"Unauthorized files found in SubtitleSuiteEnricher package: {namelist}"
            )
            for name in namelist:
                self.assertFalse(name.startswith("."), f"Dot-file found: {name}")
                self.assertFalse(name.endswith(".kt"), f"Source file leaked: {name}")
                self.assertFalse(name.endswith(".java"), f"Source file leaked: {name}")
                self.assertFalse("cache" in name.lower(), f"Cache artifact found: {name}")

    def test_zip_file_attributes_and_permissions(self):
        """Verifies zip entries have safe read/write attributes and no dangerous flags."""
        with zipfile.ZipFile(SUITE_CS3, "r") as zf:
            for zinfo in zf.infolist():
                mode = zinfo.external_attr >> 16
                self.assertEqual(mode, 0o100666, f"Unexpected permissions on {zinfo.filename}")
                self.assertEqual(zinfo.extract_version, 20, "Extract version should be standard 20 (deflate)")
                self.assertEqual(zinfo.flag_bits, 0, "No unexpected zip encryption or streaming flags")

    def test_corrupt_header_handling(self):
        """Adversarially tests loading behaviors against malformed zip headers."""
        with tempfile.NamedTemporaryFile(suffix=".cs3", delete=False) as tf:
            tf_path = tf.name
        try:
            with self.assertRaises(zipfile.BadZipFile):
                with zipfile.ZipFile(tf_path, "r") as zf:
                    zf.testzip()
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

        with open(SUITE_CS3, "rb") as f:
            valid_bytes = f.read()

        corrupt_eocd = bytearray(valid_bytes)
        eocd_pos = corrupt_eocd.rfind(b"PK\x05\x06")
        self.assertGreater(eocd_pos, 0, "EOCD signature not found")
        corrupt_eocd[eocd_pos : eocd_pos + 4] = b"\x00\x00\x00\x00"

        with tempfile.NamedTemporaryFile(suffix=".cs3", delete=False) as tf:
            tf.write(corrupt_eocd)
            tf_path = tf.name
        try:
            with self.assertRaises(zipfile.BadZipFile):
                with zipfile.ZipFile(tf_path, "r") as zf:
                    zf.infolist()
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

        corrupt_local = bytearray(valid_bytes)
        corrupt_local[0:4] = b"\x00\x00\x00\x00"

        with tempfile.NamedTemporaryFile(suffix=".cs3", delete=False) as tf:
            tf.write(corrupt_local)
            tf_path = tf.name
        try:
            with zipfile.ZipFile(tf_path, "r") as zf:
                with self.assertRaises(zipfile.BadZipFile):
                    zf.read("classes.dex")
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

        truncated_bytes = valid_bytes[: len(valid_bytes) // 2]
        with tempfile.NamedTemporaryFile(suffix=".cs3", delete=False) as tf:
            tf.write(truncated_bytes)
            tf_path = tf.name
        try:
            with self.assertRaises((zipfile.BadZipFile, EOFError)):
                with zipfile.ZipFile(tf_path, "r") as zf:
                    zf.testzip()
        finally:
            if os.path.exists(tf_path):
                os.remove(tf_path)

    def test_tamper_detection_checksums(self):
        """Verifies that tampering with even a single byte in .cs3 breaks SHA256 checksum match."""
        with open(SUITE_PLUGINS_JSON, "r", encoding="utf-8") as f:
            plugins_data = json.load(f)
        expected_hash = plugins_data[0]["fileHash"]

        genuine_hash = compute_sha256(SUITE_CS3)
        self.assertEqual(genuine_hash, expected_hash, "Genuine file hash mismatch")

        with open(SUITE_CS3, "rb") as f:
            content = bytearray(f.read())
        content[100] ^= 0xFF
        tampered_hash = compute_sha256(bytes(content))
        self.assertNotEqual(tampered_hash, expected_hash, "Tampering failed to invalidate hash")

    def test_single_artifact_metadata_parity(self):
        """Module dist JSONs, root plugins.json/repo.json and root dist/ must agree exactly."""
        self.assertTrue(os.path.exists(SUITE_CS3), f"Missing {SUITE_CS3}")
        self.assertTrue(os.path.exists(ROOT_CS3), f"Missing {ROOT_CS3}")
        with open(SUITE_CS3, "rb") as f1, open(ROOT_CS3, "rb") as f2:
            self.assertEqual(f1.read(), f2.read(), "root dist cs3 out of sync with module dist")
        disk_size = os.path.getsize(SUITE_CS3)
        disk_hash = compute_sha256(SUITE_CS3)

        for json_path in (SUITE_PLUGINS_JSON, ROOT_PLUGINS_JSON):
            with open(json_path, "r", encoding="utf-8") as f:
                plugins = json.load(f)
            self.assertEqual(len(plugins), 1, f"Expected exactly 1 plugin in {json_path}, got {len(plugins)}")
            entry = plugins[0]
            self.assertEqual(entry["internalName"], PLUGIN_NAME)
            self.assertEqual(entry["name"], PLUGIN_DISPLAY_NAME)
            self.assertEqual(entry["version"], PLUGIN_VERSION)
            self.assertEqual(entry["status"], 1)
            self.assertEqual(entry["url"], f"https://raw.githubusercontent.com/Tinnguyen8426/cloudstream-extensions/builds/{PLUGIN_NAME}.cs3")
            self.assertEqual(entry["fileSize"], disk_size)
            self.assertEqual(entry["fileHash"], disk_hash)

        with open(ROOT_PLUGINS_JSON, "r", encoding="utf-8") as f:
            root_plugins = json.load(f)
        internals = [p["internalName"] for p in root_plugins]
        self.assertEqual(internals, [PLUGIN_NAME])

        with open(ROOT_REPO_JSON, "r", encoding="utf-8") as f:
            root_repo = json.load(f)
        self.assertEqual(len(root_repo["pluginLists"]), 1)
        self.assertTrue(root_repo["pluginLists"][0].endswith("/plugins.json"))

        for legacy in LEGACY_CS3_NAMES:
            self.assertNotIn(legacy, json.dumps(root_plugins))
            self.assertFalse(os.path.exists(os.path.join(ROOT_DIR, "dist", legacy)),
                             f"Legacy artifact still in root dist/: {legacy}")


class TestDex035BytecodeInspection(unittest.TestCase):
    """Adversarially disassembles and inspects classes.dex in the unified package."""

    def test_suite_dex_bytecode_and_symbols(self):
        with zipfile.ZipFile(SUITE_CS3, "r") as zf:
            dex_bytes = zf.read("classes.dex")
            manifest_bytes = zf.read("manifest.json")

        manifest = json.loads(manifest_bytes.decode("utf-8"))
        self.assertEqual(manifest["pluginClassName"], PLUGIN_CLASS)
        self.assertEqual(manifest["name"], PLUGIN_NAME)
        self.assertEqual(manifest["version"], PLUGIN_VERSION)
        self.assertFalse(manifest.get("requiresResources", True), "requiresResources must be false")

        header, strings, types, classes = parse_dex(dex_bytes)

        self.assertEqual(header["magic"], b"dex\n035\x00", "DEX version must be 035 (API 21+ Dalvik/ART)")
        self.assertEqual(header["header_size"], 112, "DEX header size must be 112 (0x70)")
        self.assertEqual(header["endian_tag"], 0x12345678, "Endian tag must be LITTLE_ENDIAN (0x12345678)")
        self.assertEqual(header["file_size"], len(dex_bytes), "Header file_size must match actual file size")

        computed_checksum = zlib.adler32(dex_bytes[12:]) & 0xffffffff
        self.assertEqual(header["checksum"], computed_checksum, "DEX Adler32 checksum mismatch")

        computed_sig = hashlib.sha1(dex_bytes[32:]).digest()
        self.assertEqual(header["signature"], computed_sig, "DEX SHA-1 signature mismatch")

        dex_entrypoint_descriptor = "L" + PLUGIN_CLASS.replace(".", "/") + ";"
        class_map = {c[0]: c[1] for c in classes}
        self.assertIn(
            dex_entrypoint_descriptor,
            class_map,
            f"Plugin entrypoint {dex_entrypoint_descriptor} not defined in classes.dex"
        )
        self.assertEqual(
            class_map[dex_entrypoint_descriptor],
            "Lcom/lagradost/cloudstream3/plugins/Plugin;",
            f"Plugin {PLUGIN_CLASS} must inherit from com.lagradost.cloudstream3.plugins.Plugin"
        )

        # Unified hook + decorator present
        self.assertIn("Lcom/subtitlesuite/hook/UnifiedSubtitleHook;", class_map)
        self.assertEqual(
            class_map.get("Lcom/subtitlesuite/hook/SubtitleEnrichedMainAPI;"),
            "Lcom/lagradost/cloudstream3/MainAPI;",
            "SubtitleEnrichedMainAPI must extend MainAPI"
        )

        # Legacy per-extension plugins must not be packaged
        for legacy_desc in (
            "Lcom/stremio/subenricher/StremioSubPlugin;",
            "Lcom/kitsunekko/enricher/KitsunekkoPlugin;",
            "Lcom/anime47/enricher/Anime47Plugin;",
            "Lcom/lagradost/cloudstream3/subtitles/ai/AITranslatorPlugin;",
        ):
            self.assertNotIn(legacy_desc, class_map, f"Legacy plugin class leaked into unified DEX: {legacy_desc}")

        # No XML layout resource references (pure programmatic views)
        layout_res = [s for s in strings if s.startswith("R$layout") or s.startswith("res/layout")]
        self.assertEqual(layout_res, [], f"XML layout resource references found in DEX: {layout_res}")

        defined_classes = set(class_map.keys())
        allowed_roots = (
            "Ljava/", "Lkotlin/", "Lkotlinx/", "Landroid/", "Landroidx/",
            "Lcom/lagradost/cloudstream3/", "Lokhttp3/", "Lokio/", "Lcom/google/gson/",
            "Lcom/fasterxml/jackson/", "Lcom/lagradost/nicehttp/", "Ldalvik/annotation/"
        )
        external_types = [t for t in types if t.startswith("L") and t not in defined_classes]
        unresolved = [t for t in external_types if not any(t.startswith(r) for r in allowed_roots)]
        self.assertEqual(unresolved, [], f"Unresolved / dangling external symbols found: {unresolved}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
