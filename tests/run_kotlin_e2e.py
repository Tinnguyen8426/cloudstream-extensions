#!/usr/bin/env python3
"""
Kotlin E2E Test Runner for the unified SubtitleSuiteEnricher.
Compiles stubs, the unified extension sources, and UnifiedSuiteChainTest, then executes it.
"""
import os
import sys
import subprocess

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TEST_DIR = os.path.join(ROOT_DIR, "tests")
BUILD_CACHE = os.path.join(TEST_DIR, ".build_cache")
TEST_CLASSES_DIR = os.path.join(BUILD_CACHE, "test_classes")
SUITE_CLASSES_DIR = os.path.join(BUILD_CACHE, "suite_classes")
SUITE_DIR = os.path.join(ROOT_DIR, "SubtitleSuiteEnricher")
SUITE_CACHE = os.path.join(SUITE_DIR, ".build_cache")

is_windows = (os.name == "nt")
kotlinc_compiler_jar = os.path.join(SUITE_CACHE, "kotlinc-2.1.0", "lib", "kotlin-compiler.jar")
TEST_MAIN_CLASS = "com.cloudstream.test.suite.UnifiedSuiteChainTest"
TEST_SOURCE = os.path.join(TEST_DIR, "src", "UnifiedSuiteChainTest.kt")


def run_command(cmd, desc="", check=True):
    if desc:
        print(f"[*] {desc}")
    if isinstance(cmd, str):
        ret = subprocess.run(cmd, shell=True)
    else:
        ret = subprocess.run(cmd)
    if check and ret.returncode != 0:
        print(f"[!] Command failed with exit code {ret.returncode}", file=sys.stderr)
        sys.exit(ret.returncode)
    return ret


def ensure_download(url, target):
    if os.path.exists(target) and os.path.getsize(target) > 100:
        return
    import urllib.request
    print(f"[*] Downloading {os.path.basename(target)}...")
    urllib.request.urlretrieve(url, target)


def main():
    os.makedirs(TEST_CLASSES_DIR, exist_ok=True)
    os.makedirs(SUITE_CLASSES_DIR, exist_ok=True)

    log_stub = os.path.join(TEST_DIR, "stubs", "android", "util", "Log.java")
    if os.path.exists(log_stub):
        run_command(["javac", "-d", TEST_CLASSES_DIR, log_stub], "Compiling Android Log stub...")

    okio_jar = os.path.join(BUILD_CACHE, "okio.jar")
    ensure_download("https://repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.6.0/okio-jvm-3.6.0.jar", okio_jar)
    jackson_core_jar = os.path.join(BUILD_CACHE, "jackson-core.jar")
    ensure_download("https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-core/2.13.1/jackson-core-2.13.1.jar", jackson_core_jar)
    jackson_databind_jar = os.path.join(BUILD_CACHE, "jackson-databind.jar")
    ensure_download("https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-databind/2.13.1/jackson-databind-2.13.1.jar", jackson_databind_jar)
    jackson_kotlin_jar = os.path.join(BUILD_CACHE, "jackson-module-kotlin.jar")
    ensure_download("https://repo1.maven.org/maven2/com/fasterxml/jackson/module/jackson-module-kotlin/2.13.1/jackson-module-kotlin-2.13.1.jar", jackson_kotlin_jar)

    base_jars = [
        os.path.join(SUITE_CACHE, "cloudstream.jar"),
        okio_jar,
        jackson_core_jar,
        jackson_databind_jar,
        jackson_kotlin_jar,
        os.path.join(SUITE_CACHE, "nicehttp.jar"),
        os.path.join(SUITE_CACHE, "gson.jar"),
        os.path.join(SUITE_CACHE, "jackson-annotations.jar"),
        os.path.join(SUITE_CACHE, "okhttp.jar"),
        os.path.join(SUITE_CACHE, "kotlinx-coroutines.jar"),
        os.path.join(SUITE_CACHE, "kotlinx-serialization-core.jar"),
        os.path.join(SUITE_CACHE, "kotlinx-serialization-json.jar"),
        os.path.join(SUITE_CACHE, "kotlinc-2.1.0", "lib", "kotlin-stdlib.jar"),
        os.path.join(SUITE_CACHE, "kotlinc-2.1.0", "lib", "kotlin-reflect.jar"),
        os.path.join(SUITE_CACHE, "android.jar"),
    ]

    suite_src_dir = os.path.join(SUITE_DIR, "src", "main", "kotlin")
    suite_files = []
    for root, _, files in os.walk(suite_src_dir):
        for f in files:
            if f.endswith(".kt"):
                suite_files.append(os.path.join(root, f))
    suite_files.sort()

    cp_suite = os.pathsep.join([TEST_CLASSES_DIR] + base_jars)
    cmd = [
        "java", "-cp", kotlinc_compiler_jar,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-cp", cp_suite, "-d", SUITE_CLASSES_DIR,
        "-jvm-target", "11", "-Xskip-metadata-version-check", "-no-reflect",
    ] + suite_files
    run_command(cmd, "Compiling SubtitleSuiteEnricher sources with kotlinc...")

    full_cp = [TEST_CLASSES_DIR, SUITE_CLASSES_DIR] + base_jars
    cp_str = os.pathsep.join(full_cp)

    print("[*] Compiling UnifiedSuiteChainTest with kotlinc...")
    cmd = [
        "java", "-cp", kotlinc_compiler_jar,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-cp", cp_str, "-d", TEST_CLASSES_DIR,
        "-jvm-target", "11", "-Xskip-metadata-version-check", "-no-reflect",
        TEST_SOURCE,
    ]
    run_command(cmd)

    print("[*] Executing Kotlin UnifiedSuiteChainTest on host JVM...")
    java_cmd = ["java", "-Dfile.encoding=UTF-8", "-cp", cp_str, TEST_MAIN_CLASS]
    ret = subprocess.run(java_cmd)
    if ret.returncode != 0:
        print("[!] UnifiedSuiteChainTest reported failures!", file=sys.stderr)
        sys.exit(ret.returncode)

    print("\n[+] Kotlin UnifiedSuiteChainTest PASSED successfully!")


if __name__ == "__main__":
    main()
