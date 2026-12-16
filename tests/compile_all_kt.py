#!/usr/bin/env python3
import os
import subprocess
import sys

def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    os.environ["JAVA_TOOL_OPTIONS"] = "-Dfile.encoding=UTF-8"
    cache = os.path.join(root, 'SubtitleSuiteEnricher', '.build_cache')
    compiler_jar = os.path.join(cache, 'kotlinc-2.1.0', 'lib', 'kotlin-compiler.jar')

    cp_jars = [
        os.path.join(cache, 'android.jar'),
        os.path.join(cache, 'cloudstream.jar'),
        os.path.join(cache, 'okio.jar'),
        os.path.join(cache, 'jackson-core.jar'),
        os.path.join(cache, 'jackson-databind.jar'),
        os.path.join(cache, 'jackson-module-kotlin.jar'),
        os.path.join(cache, 'jackson-annotations.jar'),
        os.path.join(cache, 'okhttp.jar'),
        os.path.join(cache, 'nicehttp.jar'),
        os.path.join(cache, 'gson.jar'),
        os.path.join(cache, 'kotlinx-coroutines.jar'),
        os.path.join(cache, 'kotlinx-serialization-core.jar'),
        os.path.join(cache, 'kotlinx-serialization-json.jar'),
        os.path.join(cache, 'kotlinc-2.1.0', 'lib', 'kotlin-stdlib.jar'),
        os.path.join(cache, 'kotlinc-2.1.0', 'lib', 'kotlin-reflect.jar'),
    ]

    out_dir = os.path.join(root, 'tests', 'build', 'full_project_compile')
    os.makedirs(out_dir, exist_ok=True)

    suite_src_dir = os.path.join(root, 'SubtitleSuiteEnricher', 'src', 'main', 'kotlin')
    src_files = []
    for r, _, fs in os.walk(suite_src_dir):
        for f in fs:
            if f.endswith('.kt'):
                src_files.append(os.path.join(r, f))

    src_files.sort()
    print(f"[*] Found {len(src_files)} project Kotlin source files in SubtitleSuiteEnricher:")
    for f in src_files:
        print(f"    - {os.path.relpath(f, root)}")

    cmd = [
        'java', '-cp', compiler_jar,
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-cp', os.pathsep.join(cp_jars),
        '-d', out_dir,
        '-jvm-target', '11',
        '-Xskip-metadata-version-check',
        '-no-reflect',
    ] + src_files
    print("[*] Running kotlinc compilation of all project Kotlin files...")
    res = subprocess.run(cmd, capture_output=True, text=True)
    print(f"Exit code: {res.returncode}")
    if res.stdout:
        print("STDOUT:\n" + res.stdout)
    if res.stderr:
        print("STDERR:\n" + res.stderr)

    if res.returncode != 0:
        print(f"[!] Compilation failed with code {res.returncode}")
        sys.exit(res.returncode)

    print(f"[+] kotlinc full compilation SUCCEEDED with code 0! Classes emitted to {out_dir}")

if __name__ == "__main__":
    main()
