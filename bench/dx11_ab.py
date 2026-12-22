#!/usr/bin/env python3
"""Compares two Bazel releases: wall time, heap and disk use of ordinary builds.

dx11_ab.py run BIN_DIR SOURCES RESULTS_DIR   BIN_DIR has bazel-dx10 and bazel-dx11, and SOURCES is the
                                             Bazel checkout that both build
dx11_ab.py summarize RESULTS_DIR             fails if a measurement is missing

A round measures these builds with one release and then with the other, and the next round starts with
the other one:
  clean      new server, repos already fetched, no output and no cache
  no-op      the same build again, on the same server
  cache hit  like clean, but each action is in a remote cache on the same machine
  test with an output group
             like clean, but `bazel test --output_groups` for two tests and some libraries, which don't
             have the group. dx11 doesn't build the default outputs of the libraries.
"""

import json
import os
import pathlib
import re
import shutil
import statistics
import subprocess
import sys
import time
import urllib.request

VARIANTS = ("dx10", "dx11")
# One round with a small target, to test this script before the long builds.
SMOKE = os.environ.get("AB_SMOKE") == "1"
# Even, so that each release is first in half of the rounds.
ROUNDS = 1 if SMOKE else 6
NO_OPS = 5
# C++, Java with annotation processors, protos and persistent workers.
TARGETS = ["//src/main/java/net/starlark/java/syntax"] if SMOKE else [
    "//src/main/cpp:client",
    "//src/java_tools/buildjar:JavaBuilder",
    "//src/main/java/com/google/devtools/build/lib/actions",
    "//src/main/java/net/starlark/java/cmd:starlark",
]
# This build shows a difference in what is built, so it needs fewer rounds. Even like ROUNDS.
OUTPUT_GROUP_ROUNDS = 1 if SMOKE else 4
OUTPUT_GROUP_TARGETS = [
    # Shell scripts, so all that takes time is the libraries.
    "//src/test/shell:shell_utils_symlinks_test",
    "//src/test/shell:shell_utils_test",
    "//src/main/java/net/starlark/java/syntax",
] + ([] if SMOKE else [
    "//src/main/java/net/starlark/java/annot",
    "//src/main/java/net/starlark/java/cmd:starlark",
    "//src/main/java/net/starlark/java/eval",
    "//src/main/java/net/starlark/java/lib/json",
    "//src/main/java/net/starlark/java/spelling",
])
IMAGE = "buchgr/bazel-remote-cache:v2.6.4"

MB = 1 << 20
BUILD_METRICS = {
    "wall time (s)": 1,
    # What the heap holds at most before and after a collection. The first one depends more on when
    # the JVM collects than on Bazel.
    "peak heap before a GC (MB)": 1,
    "peak heap after a GC (MB)": 1,
    "heap after the build (MB)": 1,
    "peak memory of the server (MB)": 1,
    "disk (MB)": 1,
    "actions run": 1,
    "cache hits": 1,
}
# The rounds of each build, and its metrics with their number of values in a round.
METRICS = {
    "clean": (ROUNDS, BUILD_METRICS),
    "no-op": (ROUNDS, {"wall time (s)": NO_OPS}),
    "cache hit": (ROUNDS, BUILD_METRICS),
    "test with an output group": (OUTPUT_GROUP_ROUNDS, BUILD_METRICS),
}


def sh(*command, **kwargs):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, **kwargs).stdout


class Cache:
    """A bazel-remote of its own for each release, so that neither gets the other's results."""

    def __init__(self, variant, root):
        self.name = f"dx11-ab-{variant}"
        port = 9092 + 10 * VARIANTS.index(variant)
        self.flag = f"--remote_cache=grpc://127.0.0.1:{port}"
        data = root / f"cache-{variant}"
        data.mkdir(parents=True)
        subprocess.run(["docker", "rm", "-fv", self.name], capture_output=True)
        sh("docker", "run", "-d", "--name", self.name, "--user", f"{os.getuid()}:{os.getgid()}",
           "-v", f"{data}:/data", "-p", f"127.0.0.1:{port}:9092", "-p", f"127.0.0.1:{port + 1}:8080",
           IMAGE, "--max_size", "10")
        for _ in range(60):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port + 1}/status", timeout=5):
                    return
            except OSError:
                time.sleep(1)
        sys.exit(sh("docker", "logs", self.name, stderr=subprocess.STDOUT))

    def remove(self):
        subprocess.run(["docker", "rm", "-fv", self.name], capture_output=True)


class Release:
    def __init__(self, variant, binary, sources, root):
        self.variant = variant
        self.binary = binary
        self.gc_log = root / f"{variant}-gc.log"
        self.downloads = root / "downloads"
        self.output_base = root / f"out-{variant}"
        # Its own copy, since a release can write the lockfile in another way than the other one.
        self.workspace = root / f"src-{variant}"
        shutil.copytree(sources, self.workspace, symlinks=True, ignore=shutil.ignore_patterns(".git"))

    def bazel(self, *args, check=True):
        command = [self.binary, "--nosystem_rc", "--nohome_rc", f"--output_base={self.output_base}",
                   f"--host_jvm_args=-Xlog:gc:file={self.gc_log}:none", *args]
        process = subprocess.run(command, cwd=self.workspace, text=True, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT)
        if check and process.returncode:
            sys.exit(f"{self.variant}: {args} failed\n{process.stdout[-8000:]}")
        return process

    def info(self, key):
        # The last line: a start of the server prints lines before it.
        return self.bazel("info", key).stdout.splitlines()[-1]

    def build(self, *flags, command="build", targets=TARGETS, check=True):
        return self.bazel(command, "--curses=no", "--color=no", "--noshow_progress", "--disk_cache=",
                          "--repo_contents_cache=", f"--repository_cache={self.downloads}", *flags, *targets,
                          check=check)

    def restart(self):
        """Leaves a new server without outputs, but with the fetched repos."""
        self.bazel("clean")
        self.bazel("shutdown")
        self.gc_log.unlink(missing_ok=True)
        self.info("release")

    def measure(self, *flags, **kwargs):
        start = time.monotonic()
        output = self.build(*flags, **kwargs).stdout
        wall = time.monotonic() - start
        # Before the info commands below, which collect garbage.
        collections = re.findall(r"(\d+)M->(\d+)M\(\d+M\)", self.gc_log.read_text())
        if not collections:
            sys.exit(f"{self.variant}: no collection in the GC log")
        processes = re.search(r"INFO: [\d,]+ process(?:es)?: (.*)\.", output)
        if not processes:
            sys.exit(f"{self.variant}: no process summary\n{output[-8000:]}")
        counts = {kind: int(count.replace(",", ""))
                  for count, kind in re.findall(r"(\d[\d,]*) ([^,]+)", processes.group(1))}
        hits = counts.pop("remote cache hit", 0)
        counts.pop("internal", None)
        counts.pop("action cache hit", None)
        status = pathlib.Path("/proc", self.info("server_pid"), "status").read_text()
        return {
            "wall time (s)": wall,
            "peak heap before a GC (MB)": max(int(before) for before, _ in collections),
            "peak heap after a GC (MB)": max(int(after) for _, after in collections),
            "heap after the build (MB)": int(self.info("used-heap-size-after-gc").removesuffix("MB")) * 10**6 // MB,
            "peak memory of the server (MB)": int(re.search(r"VmHWM:\s+(\d+) kB", status).group(1)) // 1024,
            # Counts a file with several hard links once.
            "disk (MB)": int(sh("du", "-s", "-B1", self.output_base).split()[0]) // MB,
            "actions run": sum(counts.values()),
            "cache hits": hits,
        }


def run(bin_dir, sources, results):
    root = pathlib.Path(os.environ["RUNNER_TEMP"], "dx11-ab-smoke" if SMOKE else "dx11-ab").resolve()
    # Bazel's sandbox can mount an empty /tmp.
    if root.is_relative_to("/tmp"):
        sys.exit(f"{root} is in /tmp")
    root.mkdir()
    results.mkdir(parents=True, exist_ok=True)
    releases = [Release(variant, bin_dir / f"bazel-{variant}", sources, root) for variant in VARIANTS]
    caches = {variant: Cache(variant, root) for variant in VARIANTS}

    # Not measured: fetches the repos and fills the caches.
    for release in releases:
        for attempt in range(1, 6):
            # Downloads fail now and then.
            if release.build("--nobuild", targets=[*TARGETS, *OUTPUT_GROUP_TARGETS], check=False).returncode == 0:
                break
            time.sleep(60 * attempt)
        release.build(caches[release.variant].flag)
        release.bazel("shutdown")

    for i in range(ROUNDS):
        for release in releases if i % 2 == 0 else releases[::-1]:
            values = {}
            release.restart()
            values["clean"] = {k: [v] for k, v in release.measure("--remote_cache=").items()}
            # The info commands of measure() had other options than a build, so the first build after them
            # can do more than a no-op.
            release.build("--remote_cache=")
            no_ops = []
            for _ in range(NO_OPS):
                start = time.monotonic()
                release.build("--remote_cache=")
                no_ops.append(time.monotonic() - start)
            values["no-op"] = {"wall time (s)": no_ops}
            release.restart()
            cached = release.measure(caches[release.variant].flag, "--noremote_upload_local_results")
            values["cache hit"] = {k: [v] for k, v in cached.items()}
            if i < OUTPUT_GROUP_ROUNDS:
                release.restart()
                tested = release.measure("--remote_cache=", "--output_groups=not_in_these_targets",
                                         command="test", targets=OUTPUT_GROUP_TARGETS)
                values["test with an output group"] = {k: [v] for k, v in tested.items()}
            release.bazel("shutdown")

            print(json.dumps({"round": i, "variant": release.variant, **values}), flush=True)
            if values["clean"]["cache hits"] != [0]:
                sys.exit("the clean build used a cache")
            # Some actions can't be cached.
            if cached["cache hits"] < 9 * cached["actions run"]:
                sys.exit("the build with the filled cache ran more than a tenth of its actions")
            (results / f"{release.variant}-{i}.json").write_text(json.dumps(values))
    for cache in caches.values():
        cache.remove()


def summarize(results):
    found = {variant: [json.loads(p.read_text()) for p in sorted(results.glob(f"{variant}-*.json"))]
             for variant in VARIANTS}
    print(f"| build | metric | {' | '.join(VARIANTS)} | change of the median | ranges |")
    print("|---|---|---|---|---|---|")
    complete = True
    for build, (rounds, metrics) in METRICS.items():
        for metric, per_round in metrics.items():
            values = [[v for r in found[variant] for v in r.get(build, {}).get(metric, [])] for variant in VARIANTS]
            complete &= all(len(v) == rounds * per_round for v in values)
            if not all(values):
                print(f"| {build} | {metric} | missing | | | |")
                continue
            digits = 2 if "(s)" in metric else 0
            cells = [f"{statistics.median(v):,.{digits}f} ({min(v):,.{digits}f} to {max(v):,.{digits}f}, "
                     f"n={len(v)})" for v in values]
            base, new = map(statistics.median, values)
            change = f"{(new - base) / base * 100:+.1f}%" if base else f"{new - base:+,.{digits}f}"
            overlap = max(map(min, values)) <= min(map(max, values))
            print(f"| {build} | {metric} | {' | '.join(cells)} | {change} | "
                  f"{'overlap' if overlap else 'apart'} |")
    if not complete:
        sys.exit("some measurements are missing")


if __name__ == "__main__":
    paths = [pathlib.Path(arg).resolve() for arg in sys.argv[2:]]
    if sys.argv[1] == "run":
        run(*paths)
    else:
        summarize(*paths)
