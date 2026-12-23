#!/usr/bin/env python3
"""Compares a Bazel with and without an AOT cache: compare.py PLAIN AOT OUTPUT_USER_ROOT"""
import os
import pathlib
import re
import shutil
import statistics
import subprocess
import sys
import time
import zipfile

ROUNDS = 7
# Not part of the training.
TARGET = "//src/test/java/com/google/devtools/build/lib/exec:ExecTests"


def check_archives(plain, aot):
    old, new = zipfile.ZipFile(plain), zipfile.ZipFile(aot)
    # The JVM compares only the size and mtime of the jar.
    if old.read("A-server.jar") != new.read("A-server.jar"):
        sys.exit("A-server.jar changed after the training")
    if old.read("install_base_key") == new.read("install_base_key"):
        sys.exit("both binaries have the same install base")
    if set(new.namelist()) - set(old.namelist()) != {"server.aot"}:
        sys.exit("the archives differ in more than the cache")
    info = new.getinfo("server.aot")
    return f"server.aot: {info.file_size} bytes, {info.compress_size} compressed"


def run(command):
    start = time.monotonic()
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    seconds = time.monotonic() - start
    if result.returncode:
        sys.exit(f"{command} failed:\n{result.stderr}")
    return seconds, result.stdout.strip()


def measure(binary, root, fresh_root, uses_cache):
    if fresh_root.exists():
        subprocess.run(["chmod", "-R", "u+w", fresh_root], check=True)
        shutil.rmtree(fresh_root)
    install, _ = run([binary, f"--install_base={fresh_root}/install", f"--output_user_root={fresh_root}",
                      "--ignore_all_rc_files", "info", "server_pid"])
    run([binary, f"--install_base={fresh_root}/install", f"--output_user_root={fresh_root}",
         "--ignore_all_rc_files", "shutdown"])
    bazel = [binary, f"--output_user_root={root}"]
    build, _ = run([*bazel, "build", "--nobuild", TARGET])
    pid = run([*bazel, "info", "server_pid"])[1]
    process = pathlib.Path("/proc", pid)
    if ("/server.aot\n" in (process / "maps").read_text()) != uses_cache:
        sys.exit(f"{binary}: the cache is {'not ' if uses_cache else ''}used")
    ticks = sum(int(field) for field in (process / "stat").read_text().rsplit(")", 1)[1].split()[11:13])
    rss = int(re.search(r"VmHWM:\s+(\d+)", (process / "status").read_text())[1])
    run([*bazel, "shutdown"])
    return {"first command after install, s": install, "analysis with a new server, s": build,
            "CPU time of that server, s": ticks / os.sysconf("SC_CLK_TCK"), "its peak RSS, MB": rss / 1000}


def main():
    plain, aot, root = sys.argv[1:]
    lines = [check_archives(plain, aot),
             f"binary: {os.path.getsize(plain)} bytes, with the cache {os.path.getsize(aot)}", "",
             "| median (range) | plain | with the cache |", "| --- | --- | --- |"]
    results = {plain: [], aot: []}
    fresh_root = pathlib.Path(root).with_name("bazel-fresh")
    # The first round only fills the caches.
    for i in range(ROUNDS + 1):
        for binary in (plain, aot) if i % 2 else (aot, plain):
            result = measure(binary, root, fresh_root, binary == aot)
            print(i, os.path.basename(binary), result, flush=True)
            if i:
                results[binary].append(result)
    for name in results[plain][0]:
        cells = []
        for binary in (plain, aot):
            values = [result[name] for result in results[binary]]
            cells.append(f"{statistics.median(values):.2f} ({min(values):.2f}-{max(values):.2f})")
        lines.append(f"| {name} | {cells[0]} | {cells[1]} |")
    report = "\n".join(lines) + "\n"
    print(report)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(report)


main()
