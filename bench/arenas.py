#!/usr/bin/env python3
"""Server memory and build time with and without the default limit of malloc arenas.

    arenas.py BEFORE AFTER generated|bazel WORK RESULTS

BEFORE and AFTER are two Bazel binaries. Each run starts a server, builds three times from a warm
remote cache with 200 jobs and a clean in between, waits 30 s and reads the memory of the server.
The arms rotate, so use a multiple of 4 rounds. "before, 128" and "before, 8" set the limit by hand:
128 is glibc's default with 16 CPUs, which the runners don't have.
"""
import json, os, re, subprocess, sys, time
from pathlib import Path
from common import *

before, after, scenario = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), sys.argv[3]
work, results = Path(sys.argv[4]).resolve(), Path(sys.argv[5]).resolve()
rounds, budget = int(os.environ.get("ROUNDS", 8)), float(os.environ.get("BUDGET_MIN", 240)) * 60
packages, idle = int(os.environ.get("PACKAGES", 80)), int(os.environ.get("IDLE_S", 30))
# name: binary, limit set by hand, limit the server has to have
ARMS = {
    "before": (before, None, None),
    "after": (after, None, "4"),
    "before, 128": (before, "128", "128"),
    "before, 8": (before, "8", "8"),
}
RULE = '''
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(
        outputs = [out],
        inputs = depset(ctx.files.srcs + ctx.files.deps),
        command = "(cat $2 | cksum; head -c 75000 /dev/urandom | base64) > $1",
        arguments = [out.path, ctx.files.srcs[0].path],
    )
    return DefaultInfo(files = depset([out]))

node = rule(implementation = _impl, attrs = {
    "srcs": attr.label_list(allow_files = True),
    "deps": attr.label_list(),
})
'''


def generate(ws):
    remove(ws)
    ws.mkdir()
    for name, text in {"MODULE.bazel": "", "BUILD": "", "rule.bzl": RULE}.items():
        (ws / name).write_text(text)
    for p in range(packages):
        (ws / f"p{p}").mkdir()
        (ws / f"p{p}/src.txt").write_text(str(p))
        build = ['load("//:rule.bzl", "node")', 'package(default_visibility = ["//visibility:public"])']
        for t in range(100):
            deps = [f"//p{p-1}:t{(t * 7 + k) % 100}" for k in range(4)] if p % 20 else []
            build.append(f'node(name = "t{t}", srcs = ["src.txt"], deps = {json.dumps(deps)})')
        (ws / f"p{p}/BUILD").write_text("\n".join(build) + "\n")


work.mkdir(parents=True, exist_ok=True)
results.mkdir(parents=True, exist_ok=True)
if scenario == "generated":
    ws, targets, fill = work / "ws", ["//..."], ["--spawn_strategy=local"]
    generate(ws)
else:
    ws, fill = Path(os.environ["BAZEL_SOURCE"]), []
    targets = ["//src/main/java/com/google/devtools/build/lib/bazel:BazelServer"]
flags = ["--remote_cache=grpc://localhost:9092", "--remote_cache_compression", "--remote_download_outputs=all",
         "--jobs=200", "--disk_cache=", "--color=no", "--curses=no"]
root, base = work / "root", work / "base"


def one(arm):
    binary, by_hand, expected = ARMS[arm]
    remove(base)
    s = Server(binary, ws, root, base, {"MALLOC_ARENA_MAX": by_hand} if by_hand else {})
    if s.arena_limit() != expected:
        raise RuntimeError(f"{arm}: the server has the limit {s.arena_limit()}, not {expected}")
    r = dict(arm=arm, build_s=[], processes=[], cpus=os.cpu_count())
    for i in range(3):
        if i:
            s.run("clean")
        r["build_s"].append(s.timed("build", *flags, "--noremote_upload_local_results", *targets))
        r["processes"].append(re.search(r"\d+ process(?:es)?: .*", s.last.stderr)[0])
        if "remote cache hit" not in r["processes"][-1]:
            raise RuntimeError(f"nothing came from the cache: {r['processes'][-1]}")
    time.sleep(idle)
    r.update(server_memory(s.pid), peak_mb=s.peak)
    s.close()
    return r


remote = subprocess.Popen([os.environ["BAZEL_REMOTE"], "--dir", str(work / "remote"), "--max_size", "20",
                           "--grpc_address", "localhost:9092", "--http_address", "localhost:9091",
                           "--access_log_level", "none"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
runs = []
try:
    time.sleep(3)
    if remote.poll() is not None:
        sys.exit(f"bazel-remote exited with {remote.returncode}")
    s = Server(before, ws, root, base)
    print(f"filled the cache in {s.timed('build', *flags, '--jobs=8', *fill, *targets):.0f} s", flush=True)
    s.close()
    start, names = time.monotonic(), list(ARMS)
    for n in range(rounds):
        round_start = time.monotonic()
        result = {}
        for arm in names[n % len(names):] + names[:n % len(names)]:
            r = result[arm] = one(arm)
            print(n, arm, [round(x, 1) for x in r["build_s"]], f"{r['total_mb']:.0f} MB, malloc {r['malloc_mb']:.0f} MB"
                  f" in {r['malloc_heaps']} heaps, peak {r['peak_mb']:.0f} MB, {r['processes'][-1]}", flush=True)
        runs.append(result)
        (results / "rounds.json").write_text(json.dumps(runs, indent=1))
        now = time.monotonic()
        if now - start + 1.2 * (now - round_start) > budget:
            print("no time for more rounds")
            break
finally:
    remote.terminate()
    remote.wait()

METRICS = {
    "memory MB": (lambda r: r["total_mb"], 0),
    "of it malloc MB": (lambda r: r["malloc_mb"], 0),
    "peak MB": (lambda r: r["peak_mb"], 0),
    "first build s": (lambda r: r["build_s"][0], 1),
    "three builds s": (lambda r: sum(r["build_s"]), 1),
}
lines = [f"\n**arenas, {scenario}, {os.uname().machine}**: {os.cpu_count()} CPUs, {len(runs)} rounds, medians with the range\n",
         "| | " + " | ".join(METRICS) + " |", "|---" * (len(METRICS) + 1) + "|"]
for arm in ARMS:
    lines.append(f"| {arm} | " + " | ".join(spread([f(r[arm]) for r in runs], d) for f, d in METRICS.values()) + " |")
lines += ["\nDifference in % from \"before\" in the same round:\n",
          "| | " + " | ".join(METRICS) + " |", "|---" * (len(METRICS) + 1) + "|"]
for arm in list(ARMS)[1:]:
    lines.append(f"| {arm} | " + " | ".join(
        spread([100 * (f(r[arm]) / f(r["before"]) - 1) for r in runs], 1) for f, _ in METRICS.values()) + " |")
(results / "report.md").write_text("\n".join(lines) + "\n")
print("\n".join(lines))
