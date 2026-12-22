#!/usr/bin/env python3
"""dirty_deps.py BIN_DIR SCENARIO WORK_DIR RESULTS: live heap with many dirty nodes, and rebuild times.

A file that no glob matches appears in a package that nearly all others need, and only a target
of that package is built. The nodes of all other targets stay dirty.
"""
import json, os, re, sys
from pathlib import Path
from common import *

bins, scenario, work, results = [Path(a).resolve() if i != 1 else a for i, a in enumerate(sys.argv[1:5])]
rounds, budget = int(os.environ.get("ROUNDS", 10)), float(os.environ.get("BUDGET_MIN", 270)) * 60
work.mkdir(parents=True, exist_ok=True)
results.mkdir(parents=True, exist_ok=True)
flags = [f"--disk_cache={work}/disk", "--color=no", "--curses=no", "--show_progress_rate_limit=60"]
if scenario == "synthetic":
    ws = work / "ws"
    synthetic(ws, int(os.environ.get("PACKAGES", 200)), 100, 100)
    everything, small, common, edited = "//...", "//common", ws / "common", ws / "p0/src.txt"
else:
    ws = Path(os.environ["BAZEL_SOURCE"])
    java = "src/main/java/com/google/devtools/build/lib"
    common, edited = ws / java / "util", ws / java / "bazel/Bazel.java"
    everything, small = f"//{java}/bazel:BazelServer", f"//{java}/util:os"
    build = common / "BUILD"
    text = build.read_text().replace('glob(["**"])', 'glob(["**/*.java"])')
    assert "**/*.java" in text
    build.write_text(text)
original = edited.read_text()


def live_heap(s, r, name):
    for _ in range(2):
        h = s.jcmd("GC.class_histogram")  # Runs a full GC first.
    total = re.search(r"^Total\s+(\d+)\s+(\d+)", h, re.M)
    r.setdefault(f"heap_mb_{name}", []).append(int(total[2]) / MB)
    state = re.search(r"(\d+)\s+(\d+)\s+\S+IncrementalInMemoryNodeEntry\$IncrementalBuildingState", h)
    r.setdefault(f"dirty_{name}", []).append(int(state[1]) if state else 0)
    (results / f"histogram-{r['arm']}-{name}.txt").write_text("\n".join(h.splitlines()[:60]))


def one(arm, name):
    remove(work / "output_base")
    s = Server(bins / f"bazel-{arm}", ws, work / "output_base")
    r = dict(arm=arm)
    build = lambda *targets: s.timed("build", *flags, *targets)
    r["first_s"] = [build(everything)]
    live_heap(s, r, "full")
    for i in range(3):
        extra = common / f"unrelated-{i}.other"
        extra.write_text("")
        r.setdefault("small_s", []).append(build(small))
        live_heap(s, r, "small")
        r.setdefault("full_again_s", []).append(build(everything))
        r.setdefault("noop_s", []).append(build(everything))
        edited.write_text(original + f"\n// {name} {i}\n")
        r.setdefault("one_file_s", []).append(build(everything))
    live_heap(s, r, "end")
    s.close()
    for f in common.glob("unrelated-*.other"):
        f.unlink()
    edited.write_text(original)
    (results / f"{name}.json").write_text(json.dumps(r))
    print(name, {k: [round(x, 2) for x in v] for k, v in r.items() if k != "arm"}, flush=True)


start = time.monotonic()
one("base", "warmup")
for n in range(rounds):
    round_start = time.monotonic()
    for arm in ("base", "new") if n % 2 else ("new", "base"):
        one(arm, f"{n}-{arm}")
    now = time.monotonic()
    if now - start + 1.2 * (now - round_start) > budget:
        print("no time for more rounds")
        break

runs = [json.loads(p.read_text()) for p in results.glob("[0-9]*.json")]
print(f"\n| {scenario} | base | new | change |\n|---|---|---|---|")
for key in ("first_s", "heap_mb_full", "dirty_small", "heap_mb_small", "heap_mb_end", "small_s", "full_again_s", "noop_s", "one_file_s"):
    b, n = (median([median(r[key]) for r in runs if r["arm"] == arm]) for arm in ("base", "new"))
    print(f"| {key} | {b:.2f} | {n:.2f} | {100 * (n / b - 1) if b else 0:+.1f}% |")
print("\nrounds:", len(runs) // 2)
