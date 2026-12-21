#!/usr/bin/env python3
"""
Suite switches & low-RAM policy test runner.
Compiles the suite sources plus tests/src/SuiteSwitchesAndLowRamTest.kt with kotlinc 2.1.0, then runs it on the JVM.
"""
import os
import subprocess
import sys

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SUITE_DIR = os.path.join(ROOT_DIR, "SubtitleSuiteEnricher")
CACHE = os.path.join(SUITE_DIR, ".build_cache")
OUT_DIR = os.path.join(ROOT_DIR, "tests", "build", "suite_switches")
TEST_SOURCE = os.path.join(ROOT_DIR, "tests", "src", "SuiteSwitchesAndLowRamTest.kt")
MAIN_CLASS = "tests.suite.SuiteSwitchesAndLowRamTestKt"


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    os.environ["JAVA_TOOL_OPTIONS"] = "-Dfile.encoding=UTF-8"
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
    for r, _, fs in os.walk(os.path.join(SUITE_DIR, "src", "main", "kotlin")):
        for f in fs:
            if f.endswith(".kt"):
                src_files.append(os.path.join(r, f))
    src_files.sort()
    src_files.append(TEST_SOURCE)

    cmd = [
        "java", "-cp", compiler_jar,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-cp", os.pathsep.join(cp_jars),
        "-d", OUT_DIR,
        "-jvm-target", "11",
        "-Xskip-metadata-version-check",
        "-no-reflect",
    ] + src_files
    print("[*] Compiling suite + SuiteSwitchesAndLowRamTest with kotlinc...")
    res = subprocess.run(cmd, capture_output=True, text=True)
    print(f"Exit code: {res.returncode}")
    if res.stdout:
        print(res.stdout)
    if res.stderr:
        print(res.stderr)
    if res.returncode != 0:
        print(f"[!] Compilation failed with code {res.returncode}")
        sys.exit(res.returncode)

    run_cp = os.pathsep.join([OUT_DIR] + cp_jars)
    print(f"[*] Running {MAIN_CLASS}...")
    run = subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", run_cp, MAIN_CLASS])
    sys.exit(run.returncode)


if __name__ == "__main__":
    main()
