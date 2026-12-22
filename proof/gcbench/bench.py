"""Runs GcBench of several Bazel versions in alternating order, and compares them.

    bench.py JARS_DIR JAVA WORK_DIR RESULTS.jsonl [--entries N --large-files N --rounds N]

JARS_DIR has one <version>.jar for each of VERSIONS. All versions except upstream master work on the
same cache, since a pass that deletes nothing leaves it as it is. Each measurement gets a JVM of its
own. Round 0 is a warm-up and is dropped.
"""

import argparse
import json
import os
import pathlib
import random
import statistics
import subprocess
import sys

BASE = "base"
# Whether they have --repo_contents_cache_gc_min_free_space.
VERSIONS = {
    "upstream-master": False,
    BASE: False,
    "min-free-space": True,
    "keep-used-entries": True,
    "query-only-before-fix": True,
    "query-only": True,
}
MISSING_BYTES = 100 << 20
JVM_FLAGS = [
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
    "--enable-native-access=ALL-UNNAMED",
    "-Xmx2g",
]

parser = argparse.ArgumentParser()
parser.add_argument("jars", type=pathlib.Path)
parser.add_argument("java")
parser.add_argument("work", type=pathlib.Path)
parser.add_argument("results", type=pathlib.Path)
parser.add_argument("--entries", type=int, default=20000)
parser.add_argument("--large-files", type=int, default=50000)
parser.add_argument("--rounds", type=int, default=10)
args = parser.parse_args()
prober = str(pathlib.Path(__file__).parent / "prober.py")
rows = []


def gcbench(version, *arguments):
    command = [args.java, *JVM_FLAGS, "-jar", str(args.jars / f"{version}.jar"), *map(str, arguments)]
    return subprocess.run(command, check=True, stdout=subprocess.PIPE, text=True).stdout


def record(version, number, output, **extra):
    for line in output.splitlines():
        row = {"version": version, "round": number, **json.loads(line), **extra}
        rows.append(row)
        with args.results.open("a") as file:
            file.write(json.dumps(row) + "\n")


def order(names, number):
    """Another version goes first in each round, and every other round goes backwards."""
    names = list(names)
    shift = number // 2 % len(names)
    names = names[shift:] + names[:shift]
    return names if number % 2 == 0 else names[::-1]


def drop_page_cache():
    if "KEEP_PAGE_CACHE" not in os.environ:
        subprocess.run(["sudo", "sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches"], check=True)


def restore(cache, pristine):
    """Copies back what a check for free space deleted. Returns the number of entries."""
    missing = sorted(set(os.listdir(pristine)) - set(os.listdir(cache)))
    for start in range(0, len(missing), 500):
        chunk = [str(pristine / name) for name in missing[start : start + 500]]
        subprocess.run(["cp", "-a", *chunk, str(cache)], check=True)
    return len(missing)


args.work.mkdir(parents=True, exist_ok=True)
cache = args.work / "cache"
upstream_cache = args.work / "upstream-cache"
gcbench(BASE, "create", cache, args.entries, args.large_files)
gcbench("upstream-master", "create", upstream_cache, args.entries, args.large_files)
for number in range(args.rounds + 1):
    for version in order(VERSIONS, number):
        path = upstream_cache if version == "upstream-master" else cache
        entries = len(os.listdir(path if version == "upstream-master" else path / "v3"))
        record(version, number, gcbench(version, "passes", path, prober))
        # Otherwise the versions didn't have the same work.
        if len(os.listdir(path if version == "upstream-master" else path / "v3")) < entries:
            sys.exit(f"{version} deleted entries")
        print(f"round {number}: passes of {version}", flush=True)

# Without the large entries, which are used last and so wouldn't be deleted.
space = args.work / "space"
gcbench(BASE, "create", space, args.entries, 0)
# Writes the size files, as earlier passes would have.
gcbench(BASE, "passes", space, prober)
subprocess.run(["cp", "-a", str(space / "v3"), str(args.work / "pristine")], check=True)
for number in range(args.rounds + 1):
    for version in order([name for name, has in VERSIONS.items() if has], number):
        drop_page_cache()
        output = gcbench(version, "free-space", space, prober, MISSING_BYTES)
        deleted = restore(space / "v3", args.work / "pristine")
        if deleted == 0:
            sys.exit(f"{version} deleted nothing")
        record(version, number, output, deleted_entries=deleted)
        print(f"round {number}: {version} deleted {deleted} entries", flush=True)


def cell(version, measure):
    return {
        row["round"]: row
        for row in rows
        if row["version"] == version and row["measure"] == measure and row["round"] > 0
    }


def ratio(ours, reference, key):
    """The median ratio of the pairs of a round, and its 95% bootstrap interval."""
    ratios = [ours[number][key] / reference[number][key] for number in ours]
    rng = random.Random(1)
    medians = sorted(
        statistics.median(rng.choices(ratios, k=len(ratios))) for _ in range(10000)
    )
    return statistics.median(ratios), medians[250], medians[9750]


def spread(values, form):
    return f"{statistics.median(values):{form}} ({min(values):{form}}-{max(values):{form}})"


out = [f"n = {args.rounds} for each cell: median (min-max). The ratio is that of the pairs of a round"
       " to the reference, with a 95% interval.", ""]
out += ["| Measure | Version | Time in s | Ratio of time | Allocated in MB | Longest lock hold in ms |"
        " Lock held in % of the time | Entries deleted |", "|---|---|---|---|---|---|---|---|"]
too_few = False
for measure in ("age, warm", "size, warm", "age, first pass of the server", "free space"):
    reference_name = "min-free-space" if measure == "free space" else BASE
    reference = cell(reference_name, measure)
    for version in VERSIONS:
        ours = cell(version, measure)
        if not ours:
            continue
        too_few |= len(ours) < min(6, args.rounds)
        values = list(ours.values())
        middle, low, high = ratio(ours, reference, "seconds")
        out.append("| " + " | ".join([
            measure, version, spread([row["seconds"] for row in values], ".2f"),
            f"reference" if version == reference_name else f"{middle:.2f} ({low:.2f}-{high:.2f})",
            spread([row["allocated_mb"] for row in values], ".0f"),
            spread([row["lock_max_ms"] for row in values], ".0f"),
            spread([row["lock_total_ms"] / 10 / row["seconds"] for row in values], ".0f"),
            spread([row["deleted_entries"] for row in values], "d" if len(values) % 2 else ".0f")
            if measure == "free space" else "-"]) + " |")
out += ["", "How long another process that takes the lock shared every 20 ms, as a starting build"
        " does, waited for it:", "",
        "| Measure | Version | Median | 95th percentile | Longest | Waits over 100 ms | Aborted passes |",
        "|---|---|---|---|---|---|---|"]
for measure in ("age, with a waiting process", "size, with a waiting process", "free space"):
    for version in VERSIONS:
        ours = cell(version, measure)
        waits = sorted(wait for row in ours.values() for wait in row["waits"])
        if not waits:
            continue
        out.append(
            f"| {measure} | {version} | {statistics.median(waits):.1f} ms"
            f" | {waits[int(len(waits) * 0.95)]:.0f} ms | {waits[-1]:.0f} ms"
            f" | {sum(wait > 100 for wait in waits)} of {len(waits)}"
            f" | {sum(row['aborted'] for row in ours.values())} of {len(ours)} |")
print("\n".join("RESULT " + line for line in out))
if "GITHUB_STEP_SUMMARY" in os.environ:
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as file:
        file.write("\n".join(out) + "\n")
if too_few:
    sys.exit("fewer than 6 measurements in a cell")
