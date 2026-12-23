#!/usr/bin/env python3
"""
Standalone Cross-Platform CloudStream Plugin Compiler & Packager for SubtitleSuiteEnricher.
Compiles all Kotlin sources with kotlinc 2.1.0 (JVM 11), runs Google D8 (--min-api 21),
generates manifest.json, packages into dist/SubtitleSuiteEnricher.cs3, and generates
dist/plugins.json and dist/repo.json.
"""
import os
import sys
import shutil
import zipfile
import hashlib
import json
import urllib.request
import subprocess

PROJECT_DIR = os.path.dirname(os.path.abspath(__file__))
ROOT_DIR = os.path.dirname(PROJECT_DIR)
CACHE_DIR = os.path.join(PROJECT_DIR, ".build_cache")
DIST_DIR = os.path.join(PROJECT_DIR, "dist")
SRC_DIR = os.path.join(PROJECT_DIR, "src", "main", "kotlin")

PLUGIN_CLASS = "com.subtitlesuite.SubtitleSuitePlugin"
PLUGIN_NAME = "SubtitleSuiteEnricher"
PLUGIN_VERSION = 10
PLUGIN_DISPLAY_NAME = "Subtitle Suite Enricher"
CS3_FILE_NAME = "SubtitleSuiteEnricher.cs3"
REPO_BASE_URL = "https://raw.githubusercontent.com/Tinnguyen8426/cloudstream-extensions/builds"

ANDROID_JAR_URL = "https://raw.githubusercontent.com/Sable/android-platforms/master/android-34/android.jar"
R8_JAR_URL = "https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.2.42/r8-8.2.42.jar"
KOTLINC_ZIP_URL = "https://github.com/JetBrains/kotlin/releases/download/v2.1.0/kotlin-compiler-2.1.0.zip"
CLOUDSTREAM_JAR_URL = "https://github.com/recloudstream/cloudstream/releases/download/pre-release/classes.jar"

DEPS = [
    ("nicehttp.jar", "https://jitpack.io/com/github/Blatzar/NiceHttp/0.4.11/NiceHttp-0.4.11.jar"),
    ("jackson-annotations.jar", "https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.13.1/jackson-annotations-2.13.1.jar"),
    ("jackson-core.jar", "https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-core/2.13.1/jackson-core-2.13.1.jar"),
    ("jackson-databind.jar", "https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-databind/2.13.1/jackson-databind-2.13.1.jar"),
    ("jackson-module-kotlin.jar", "https://repo1.maven.org/maven2/com/fasterxml/jackson/module/jackson-module-kotlin/2.13.1/jackson-module-kotlin-2.13.1.jar"),
    ("gson.jar", "https://repo1.maven.org/maven2/com/google/code/gson/gson/2.10.1/gson-2.10.1.jar"),
    ("okhttp.jar", "https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar"),
    ("okio.jar", "https://repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.6.0/okio-jvm-3.6.0.jar"),
    ("kotlinx-coroutines.jar", "https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar"),
    ("kotlinx-serialization-core.jar", "https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-serialization-core-jvm/1.6.3/kotlinx-serialization-core-jvm-1.6.3.jar"),
    ("kotlinx-serialization-json.jar", "https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-serialization-json-jvm/1.6.3/kotlinx-serialization-json-jvm-1.6.3.jar"),
]


def ensure_file(url, target_path, desc=""):
    if os.path.exists(target_path) and os.path.getsize(target_path) > 100:
        return target_path

    sibling_caches = [
        os.path.join(ROOT_DIR, "tests", ".build_cache"),
    ]
    fname = os.path.basename(target_path)
    for sc in sibling_caches:
        candidate = os.path.join(sc, fname)
        if os.path.exists(candidate) and os.path.getsize(candidate) > 100:
            shutil.copyfile(candidate, target_path)
            print(f"[*] Reused from sibling cache: {fname}")
            return target_path

    print(f"[*] Downloading {desc or fname}...")
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req) as resp, open(target_path, "wb") as f:
        shutil.copyfileobj(resp, f)
    print(f"[+] Download complete: {fname} ({os.path.getsize(target_path):,} bytes)")
    return target_path


def compute_sha256(filepath):
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return "sha256-" + h.hexdigest()


def main():
    print("=" * 60)
    print(" CloudStream Plugin Builder: Subtitle Suite Enricher")
    print("=" * 60)

    os.makedirs(CACHE_DIR, exist_ok=True)
    os.makedirs(DIST_DIR, exist_ok=True)

    # 1. Ensure core dependencies
    android_jar = os.path.join(CACHE_DIR, "android.jar")
    ensure_file(ANDROID_JAR_URL, android_jar, "Android 34 SDK Jar")

    r8_jar = os.path.join(CACHE_DIR, "r8.jar")
    ensure_file(R8_JAR_URL, r8_jar, "Google R8 / D8 Dexer")

    cs_jar = os.path.join(CACHE_DIR, "cloudstream.jar")
    ensure_file(CLOUDSTREAM_JAR_URL, cs_jar, "CloudStream Library Classes Jar")

    classpath_jars = [android_jar, cs_jar]

    for fname, url in DEPS:
        fpath = os.path.join(CACHE_DIR, fname)
        ensure_file(url, fpath, fname)
        classpath_jars.append(fpath)

    # 2. Setup kotlinc 2.1.0 with Windows portability
    kotlinc_dir = os.path.join(CACHE_DIR, "kotlinc-2.1.0")
    is_windows = (os.name == "nt")
    kotlinc_compiler_jar = os.path.join(kotlinc_dir, "lib", "kotlin-compiler.jar")

    needs_extract = not os.path.exists(kotlinc_compiler_jar)
    if not is_windows and os.path.exists(os.path.join(kotlinc_dir, "bin", "kotlinc")) and not os.access(os.path.join(kotlinc_dir, "bin", "kotlinc"), os.X_OK):
        needs_extract = True

    if needs_extract:
        kotlinc_zip = os.path.join(CACHE_DIR, "kotlinc-2.1.0.zip")
        ensure_file(KOTLINC_ZIP_URL, kotlinc_zip, "Kotlin Compiler 2.1.0")
        print("[*] Extracting kotlinc 2.1.0...")
        tmp_extract = os.path.join(CACHE_DIR, "tmp_kotlinc")
        if os.path.exists(tmp_extract):
            shutil.rmtree(tmp_extract)
        with zipfile.ZipFile(kotlinc_zip, 'r') as z:
            z.extractall(tmp_extract)
        if os.path.exists(kotlinc_dir):
            shutil.rmtree(kotlinc_dir)
        shutil.move(os.path.join(tmp_extract, "kotlinc"), kotlinc_dir)
        shutil.rmtree(tmp_extract, ignore_errors=True)

        if not is_windows:
            bin_dir = os.path.join(kotlinc_dir, "bin")
            for f in os.listdir(bin_dir):
                try:
                    os.chmod(os.path.join(bin_dir, f), 0o755)
                except OSError:
                    pass

    # 3. Collect Kotlin sources
    kt_files = []
    for root, _, files in os.walk(SRC_DIR):
        for f in files:
            if f.endswith(".kt"):
                kt_files.append(os.path.join(root, f))
    kt_files.sort()
    print(f"[*] Found {len(kt_files)} Kotlin source files to compile:")
    for kf in kt_files:
        print(f"    - {os.path.relpath(kf, PROJECT_DIR)}")

    if not kt_files:
        print("[!] No Kotlin source files found in: " + SRC_DIR, file=sys.stderr)
        sys.exit(1)

    # 4. Compile Kotlin to .class files
    classes_out_dir = os.path.join(CACHE_DIR, "classes")
    if os.path.exists(classes_out_dir):
        shutil.rmtree(classes_out_dir)
    os.makedirs(classes_out_dir, exist_ok=True)

    classpath_str = os.pathsep.join(classpath_jars)
    print(f"[*] Compiling Kotlin code with kotlinc 2.1.0 (pathsep='{os.pathsep}')...")
    compile_cmd = [
        "java",
        "-cp", kotlinc_compiler_jar,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-cp", classpath_str,
        "-d", classes_out_dir,
        "-jvm-target", "11",
        "-opt-in=kotlin.RequiresOptIn",
        "-Xskip-metadata-version-check",
        "-no-reflect"
    ] + kt_files
    ret = subprocess.run(compile_cmd)

    if ret.returncode != 0:
        print("[!] Compilation failed!", file=sys.stderr)
        sys.exit(1)
    print("[+] Kotlin compilation succeeded!")

    # 5. Dex with Google D8 (min-api 21)
    dex_out_dir = os.path.join(CACHE_DIR, "dex")
    if os.path.exists(dex_out_dir):
        shutil.rmtree(dex_out_dir)
    os.makedirs(dex_out_dir, exist_ok=True)

    print("[*] Dexing classes with Google D8 (minSdkVersion=21)...")
    compiled_classes = []
    for root, _, files in os.walk(classes_out_dir):
        for f in files:
            if f.endswith(".class"):
                compiled_classes.append(os.path.join(root, f))

    program_jar = os.path.join(CACHE_DIR, "classes.jar")
    with zipfile.ZipFile(program_jar, 'w') as z:
        for cc in compiled_classes:
            z.write(cc, os.path.relpath(cc, classes_out_dir).replace(os.sep, "/"))

    d8_cmd = [
        "java", "-cp", r8_jar,
        "com.android.tools.r8.D8",
        "--min-api", "21",
        "--output", dex_out_dir,
    ]
    for lib in classpath_jars:
        if os.path.exists(lib):
            d8_cmd.extend(["--lib", lib])
    stdlib_jar = os.path.join(kotlinc_dir, "lib", "kotlin-stdlib.jar")
    if os.path.exists(stdlib_jar):
        d8_cmd.extend(["--lib", stdlib_jar])
    d8_cmd.append(program_jar)

    ret = subprocess.run(d8_cmd)
    if ret.returncode != 0:
        print("[!] D8 dexing failed!", file=sys.stderr)
        sys.exit(1)
    print("[+] Dexing complete! Output classes.dex created.")

    # 6. Generate manifest.json
    manifest_data = {
        "pluginClassName": PLUGIN_CLASS,
        "name": PLUGIN_NAME,
        "version": PLUGIN_VERSION,
        "requiresResources": False
    }
    manifest_file = os.path.join(CACHE_DIR, "manifest.json")
    with open(manifest_file, "w") as f:
        json.dump(manifest_data, f, separators=(',', ':'))

    with open(os.path.join(PROJECT_DIR, "manifest.json"), "w") as f:
        json.dump(manifest_data, f, separators=(',', ':'))

    # 7. Package into SubtitleSuiteEnricher.cs3
    cs3_file = os.path.join(DIST_DIR, CS3_FILE_NAME)
    dex_file = os.path.join(dex_out_dir, "classes.dex")

    print(f"[*] Packaging into {CS3_FILE_NAME}...")
    def add_entry(z, path, arcname):
        # Normalize permissions so the artifact is identical on Termux, Linux CI
        # and Windows: regular file, rw-rw-rw-, no platform flags.
        info = zipfile.ZipInfo(arcname)
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = 0o100666 << 16
        info.create_system = 0
        with open(path, "rb") as src:
            z.writestr(info, src.read())

    with zipfile.ZipFile(cs3_file, 'w', zipfile.ZIP_DEFLATED) as z:
        add_entry(z, dex_file, "classes.dex")
        add_entry(z, manifest_file, "manifest.json")

    file_size = os.path.getsize(cs3_file)
    file_hash = compute_sha256(cs3_file)
    print(f"[+] Successfully built: {cs3_file}")
    print(f"    - File Size: {file_size:,} bytes")
    print(f"    - SHA256: {file_hash}")

    # 8. Generate plugins.json
    plugins_entry = [
        {
            "url": f"{REPO_BASE_URL}/{CS3_FILE_NAME}",
            "status": 1,
            "version": PLUGIN_VERSION,
            "name": PLUGIN_DISPLAY_NAME,
            "internalName": PLUGIN_NAME,
            "authors": [
                "Subtitle Suite"
            ],
            "description": "Bộ phụ đề tổng hợp cho CloudStream: tự động trích xuất và nhúng phụ đề tiếng Việt (Anime47), tiếng Nhật (Kitsunekko), đa ngôn ngữ (Stremio: Kitsu, OpenSubtitles v3, SubSense, Cinemeta, Custom Addons) và dịch phụ đề tự động bằng AI (Gemini, OpenAI, Claude).",
            "fileSize": file_size,
            "repositoryUrl": "https://github.com/Tinnguyen8426/cloudstream-extensions",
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

    plugins_json_file = os.path.join(DIST_DIR, "plugins.json")
    with open(plugins_json_file, "w", encoding="utf-8") as f:
        json.dump(plugins_entry, f, indent=4, ensure_ascii=False)
    print(f"[+] Generated: {plugins_json_file}")

    # 9. Generate repo.json
    repo_data = {
        "name": "Subtitle Suite Repo",
        "iconUrl": "https://translate.google.com/favicon.ico",
        "description": "Kho tiện ích mở rộng phụ đề tổng hợp cho CloudStream (Anime47, Kitsunekko, Stremio, AI Translator)",
        "manifestVersion": 1,
        "pluginLists": [
            f"{REPO_BASE_URL}/plugins.json"
        ]
    }

    repo_json_file = os.path.join(DIST_DIR, "repo.json")
    with open(repo_json_file, "w", encoding="utf-8") as f:
        json.dump(repo_data, f, indent=4, ensure_ascii=False)
    print(f"[+] Generated: {repo_json_file}")

    print("\n" + "=" * 60)
    print(" BUILD & RELEASE COMPLETED SUCCESSFULLY!")
    print("=" * 60)
    print(f"Plugin package: {cs3_file}")
    print(f"Repository file: {repo_json_file}")
    print(f"Plugins manifest: {plugins_json_file}")


if __name__ == "__main__":
    main()
