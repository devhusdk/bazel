#!/usr/bin/env python3
"""Compares the memory of two Bazel releases in builds with a filled remote cache.

dx11_ab.py run BIN_DIR SOURCES RESULTS_DIR   BIN_DIR has bazel-dx10 and bazel-dx11, and SOURCES is the
                                             Bazel checkout that both build
dx11_ab.py summarize RESULTS_DIR             fails if a measurement is missing

A round measures these builds with one release and then with the other, and the next round starts with
the other one. Each has a new server and no outputs, but the repos are already fetched:
  cache hit             each action is in a remote cache on the same machine
  cache hit, 1 GB heap  the same with a heap that can't grow or shrink
  test with an output group
                        no cache, and `bazel test --output_groups` for two tests and some libraries, which
                        don't have the group. dx11 doesn't build the default outputs of the libraries.

How to read the memory: the peak memory of the server has two levels, about 1.2 and 2.4 GB, depending on
whether the JVM let the young generation grow before it collected. So look at p and at the values of each
round, not at the medians.
  - The release needs more if the heap after a GC or after the build is higher, or if it takes more
    collections or time in the fixed heap.
  - If those are equal and only the peak with the default heap differs (p below 0.05), the release makes the
    JVM grow the heap more often. That costs memory on the machine, but -Xmx avoids it.
  - If the peak doesn't differ either, the earlier difference was chance.
"""

import collections
import json
import os
import pathlib
import random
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
ROUNDS = 1 if SMOKE else 30
# C++, Java with annotation processors, protos and persistent workers.
TARGETS = ["//src/main/java/net/starlark/java/syntax"] if SMOKE else [
    "//src/main/cpp:client",
    "//src/java_tools/buildjar:JavaBuilder",
    "//src/main/java/com/google/devtools/build/lib/actions",
    "//src/main/java/net/starlark/java/cmd:starlark",
]
# This build shows a difference in what is built, so it needs fewer rounds. Even like ROUNDS.
OUTPUT_GROUP_ROUNDS = 1 if SMOKE else 6
OUTPUT_GROUP_TARGETS = [
    # Shell scripts, so all that takes time is the libraries. No java_binary: its one-version validation needs
    # all the libraries, so both releases would build them.
    "//src/test/shell:shell_utils_symlinks_test",
    "//src/test/shell:shell_utils_test",
    "//src/main/java/net/starlark/java/syntax",
] + ([] if SMOKE else [
    "//src/main/java/net/starlark/java/annot",
    "//src/main/java/net/starlark/java/eval",
    "//src/main/java/net/starlark/java/lib/json",
    "//src/main/java/net/starlark/java/spelling",
])
IMAGE = "buchgr/bazel-remote-cache:v2.6.4"

MB = 1 << 20
FIXED_HEAP = ("--host_jvm_args=-Xms1g", "--host_jvm_args=-Xmx1g")
METRICS = (
    "wall time (s)",
    # What the heap holds at most before and after a collection. The first one depends more on when
    # the JVM collects than on Bazel.
    "peak heap before a GC (MB)",
    "peak heap after a GC (MB)",
    # What was allocated since the last collection is only in this one.
    "heap at the end of the build (MB)",
    "heap after the build and a GC (MB)",
    # What the JVM reserved, used or not.
    "largest heap size (MB)",
    "peak memory of the server (MB)",
    "collections",
    "pauses (ms)",
    "disk (MB)",
    "actions run",
    "cache hits",
)
# Followed by the kind and cause of a collection. A round only has those that happened.
GC_KIND = "GC: "
# The rounds of each build.
BUILDS = {
    "cache hit": ROUNDS,
    "cache hit, 1 GB heap": ROUNDS,
    "test with an output group": OUTPUT_GROUP_ROUNDS,
}
# Printed round by round too, since a median hides the two levels.
LISTED = ("peak heap before a GC (MB)", "peak memory of the server (MB)")


def sh(*command, **kwargs):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, **kwargs).stdout


def parse_gc_log(log):
    """The metrics from the output of -Xlog:gc."""
    # [1.234s] GC(5) Pause Young (Normal) (G1 Evacuation Pause) 588M->219M(1000M) 12.345ms
    # [1.234s] GC(6) Concurrent Mark Cycle 45.678ms
    events = re.findall(r"GC\(\d+\) (.+?)(?: (\d+)M->(\d+)M\((\d+)M\))? ([\d.]+)ms$", log, re.MULTILINE)
    heaps = [tuple(map(int, heap)) for _, *heap, _ in events if heap[0]]
    kinds = collections.Counter(kind for kind, *_ in events)
    return {
        "peak heap before a GC (MB)": max((before for before, _, _ in heaps), default=0),
        "peak heap after a GC (MB)": max((after for _, after, _ in heaps), default=0),
        "largest heap size (MB)": max((size for _, _, size in heaps), default=0),
        "collections": sum(n for kind, n in kinds.items() if kind.startswith(("Pause Young", "Pause Full"))),
        "pauses (ms)": sum(float(ms) for kind, *_, ms in events if kind.startswith("Pause")),
        **{GC_KIND + kind: n for kind, n in kinds.items()},
    }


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
        # The server restarts if a command has other ones than the command before it.
        self.heap_flags = ()
        self.gc_log = root / f"{variant}-gc.log"
        self.downloads = root / "downloads"
        self.output_base = root / f"out-{variant}"
        # Its own copy, since a release can write the lockfile in another way than the other one.
        self.workspace = root / f"src-{variant}"
        shutil.copytree(sources, self.workspace, symlinks=True, ignore=shutil.ignore_patterns(".git"))

    def bazel(self, *args, check=True):
        command = [self.binary, "--nosystem_rc", "--nohome_rc", f"--output_base={self.output_base}",
                   f"--host_jvm_args=-Xlog:gc:file={self.gc_log}:uptime",
                   *self.heap_flags, *args]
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

    def heap_size(self, key):
        return int(self.info(key).removesuffix("MB")) * 10**6 // MB

    def restart(self, heap_flags=()):
        """Leaves a new server without outputs, but with the fetched repos."""
        self.bazel("clean")
        self.bazel("shutdown")
        self.heap_flags = heap_flags
        self.gc_log.unlink(missing_ok=True)
        self.info("release")

    def measure(self, *flags, **kwargs):
        start = time.monotonic()
        output = self.build(*flags, **kwargs).stdout
        wall = time.monotonic() - start
        # Before the info commands below, which collect garbage.
        gc_log = self.gc_log.read_text()
        gc_metrics = parse_gc_log(gc_log)
        if not gc_metrics["collections"]:
            sys.exit(f"{self.variant}: no collection in the GC log\n{gc_log[-8000:]}")
        heap_at_end = self.heap_size("used-heap-size")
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
            **gc_metrics,
            "heap at the end of the build (MB)": heap_at_end,
            "heap after the build and a GC (MB)": self.heap_size("used-heap-size-after-gc"),
            "peak memory of the server (MB)": int(re.search(r"VmHWM:\s+(\d+) kB", status).group(1)) // 1024,
            # Counts a file with several hard links once.
            "disk (MB)": int(sh("du", "-s", "-B1", self.output_base).split()[0]) // MB,
            "actions run": sum(counts.values()),
            "cache hits": hits,
        }, gc_log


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

            def measure(build, *flags, heap_flags=(), **kwargs):
                release.restart(heap_flags)
                values[build], gc_log = release.measure(*flags, **kwargs)
                (results / f"{release.variant}-{i}-{build.replace(' ', '-')}.gc.log").write_text(gc_log)

            cached = (caches[release.variant].flag, "--noremote_upload_local_results")
            measure("cache hit", *cached)
            measure("cache hit, 1 GB heap", *cached, heap_flags=FIXED_HEAP)
            if i < OUTPUT_GROUP_ROUNDS:
                measure("test with an output group", "--remote_cache=", "--output_groups=not_in_these_targets",
                        command="test", targets=OUTPUT_GROUP_TARGETS)
            release.bazel("shutdown")

            print(json.dumps({"round": i, "variant": release.variant, **values}), flush=True)
            for build in ("cache hit", "cache hit, 1 GB heap"):
                # Some actions can't be cached.
                if values[build]["cache hits"] < 9 * values[build]["actions run"]:
                    sys.exit("the build with the filled cache ran more than a tenth of its actions")
            (results / f"{release.variant}-{i:02}.json").write_text(json.dumps(values))
    for cache in caches.values():
        cache.remove()


def p_value(base, new):
    """How often a random split of the values has means at least as far apart (permutation test)."""
    values = base + new
    total = sum(values)

    def distance(part):
        return abs(sum(part) / len(base) - (total - sum(part)) / len(new))

    # Rounding must not make an equal split look closer.
    observed = distance(base) - 1e-9
    rng = random.Random(0)
    samples = 10_000
    extreme = sum(distance(rng.sample(values, len(base))) >= observed for _ in range(samples))
    return (extreme + 1) / (samples + 1)


def summarize(results):
    found = {variant: [json.loads(p.read_text()) for p in sorted(results.glob(f"{variant}-*.json"))]
             for variant in VARIANTS}
    print(f"| build | metric | {' | '.join(VARIANTS)} | change of the median | p |")
    print("|---|---|---|---|---|---|")
    complete = True
    lists = []
    for build, rounds in BUILDS.items():
        measured = {variant: [r[build] for r in found[variant] if build in r] for variant in VARIANTS}
        if any(len(m) != rounds for m in measured.values()):
            complete = False
        if not all(measured.values()):
            print(f"| {build} | missing | | | | |")
            continue
        kinds = sorted({k for m in measured.values() for r in m for k in r if k.startswith(GC_KIND)})
        for metric in (*METRICS, *kinds):
            # A kind of collection that didn't happen in a round isn't there.
            values = [[r.get(metric, 0) if metric in kinds else r[metric] for r in measured[variant]]
                      for variant in VARIANTS]
            digits = 2 if "(s)" in metric else 0
            cells = [f"{statistics.median(v):,.{digits}f} ({min(v):,.{digits}f} to {max(v):,.{digits}f}, "
                     f"n={len(v)})" for v in values]
            base, new = map(statistics.median, values)
            change = f"{(new - base) / base * 100:+.1f}%" if base else f"{new - base:+,.{digits}f}"
            print(f"| {build} | {metric} | {' | '.join(cells)} | {change} | {p_value(*values):.3f} |")
            if metric in LISTED:
                lists += [f"- {build}, {metric}, {variant}: {', '.join(map(str, sorted(v)))}"
                          for variant, v in zip(VARIANTS, values)]
    print("\nThe values of all rounds, sorted:\n")
    print("\n".join(lists))
    if not complete:
        sys.exit("some measurements are missing")


if __name__ == "__main__":
    paths = [pathlib.Path(arg).resolve() for arg in sys.argv[2:]]
    if sys.argv[1] == "run":
        run(*paths)
    else:
        summarize(*paths)
