#!/usr/bin/env python3
"""arenas.py BAZEL SCENARIO WORK_DIR RESULTS: server memory and build time by malloc arena limit.

Each run starts a server, builds three times from a warm remote cache with 200 jobs, with a clean
in between, and reads the memory of the server. The arms rotate, so none always runs first.
"""
import json, os, re, subprocess, sys, time
from pathlib import Path
from common import *

bazel, scenario, work, results = sys.argv[1], sys.argv[2], Path(sys.argv[3]).resolve(), Path(sys.argv[4]).resolve()
rounds, budget = int(os.environ.get("ROUNDS", 7)), float(os.environ.get("BUDGET_MIN", 270)) * 60
work.mkdir(parents=True, exist_ok=True)
results.mkdir(parents=True, exist_ok=True)

# 128 is what a machine with 16 CPUs gets by default; this one has fewer.
ARMS = {
    "default": ((), ()),
    "128": ({"MALLOC_ARENA_MAX": "128"}, ()),
    "128+trim": ({"MALLOC_ARENA_MAX": "128"}, ("-XX:TrimNativeHeapInterval=10000",)),
    "8": ({"MALLOC_ARENA_MAX": "8"}, ()),
    "4": ({"MALLOC_ARENA_MAX": "4"}, ()),
    "2": ({"MALLOC_ARENA_MAX": "2"}, ()),
}
if scenario == "synthetic":
    ws, targets = work / "ws", ["//..."]
    synthetic(ws, int(os.environ.get("PACKAGES", 80)), 100, 75000)
else:
    ws, targets = Path(os.environ["BAZEL_SOURCE"]), ["//src/main/java/com/google/devtools/build/lib/bazel:BazelServer"]

flags = ["--remote_cache=grpc://localhost:9092", "--remote_cache_compression", "--remote_download_outputs=all",
         "--jobs=200", "--disk_cache=", "--color=no", "--curses=no", "--show_progress_rate_limit=60"]
base = work / "output_base"


def one(arm, name, extra_jvm=(), hook=None):
    env, jvm = ARMS[arm]
    remove(base)
    s = Server(bazel, ws, base, env, (*jvm, *extra_jvm))
    r = dict(arm=arm, build_s=[], cpus=os.cpu_count())
    for i in range(3):
        if i:
            s.run("clean")
        r["build_s"].append(s.timed("build", *flags, "--noremote_upload_local_results", *targets))
        summary = re.search(r"\d+ processes: .*", s.last.stderr)
        r["processes"] = summary and summary[0]
    r["after_build"] = arena_memory(s.pid)
    r["native_heap"] = s.jcmd("System.native_heap_info")
    time.sleep(30)
    r["idle"] = arena_memory(s.pid)
    r["peak_mb"] = s.peak
    r["heap_info"] = s.jcmd("GC.heap_info")
    if hook:
        hook(s, r)
    s.close()
    (results / f"{name}.json").write_text(json.dumps(r))
    print(name, r["processes"], [round(x, 1) for x in r["build_s"]],
          {k: round(v, 1) for k, v in r["idle"].items()}, "peak", round(r["peak_mb"]), flush=True)


remote = subprocess.Popen([os.environ["BAZEL_REMOTE"], "--dir", str(work / "remote"), "--max_size", "20",
                           "--grpc_address", "localhost:9092", "--http_address", "localhost:9091",
                           "--access_log_level", "none"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
try:
    time.sleep(3)
    start = time.monotonic()
    s = Server(bazel, ws, base)
    local = ["--spawn_strategy=local"] if scenario == "synthetic" else []
    t = s.timed("build", *flags, "--jobs=8", *local, *targets)
    print("filled the cache in", round(t), "s", flush=True)
    s.close()
    if os.environ.get("SOURCE"):
        # Which code allocates the native memory. The profiler slows the build down.
        agent = os.environ["ASYNC_PROFILER"]
        def nmt(s, r):
            r["nmt"] = s.jcmd("VM.native_memory", "summary")
            (results / "nmt.txt").write_text(r["nmt"] + "\n" + r["native_heap"])
        one("128", "source-nmt", ("-XX:NativeMemoryTracking=summary",), nmt)
        one("128", "source-profile",
            (f"-agentpath:{agent}/lib/libasyncProfiler.so=start,nativemem=64k,file={results}/native.jfr",))
        sys.exit()
    order = list(ARMS)
    for n in range(rounds):
        round_start = time.monotonic()
        for arm in order[n % len(order):] + order[:n % len(order)]:
            one(arm, f"{n}-{arm}")
        now = time.monotonic()
        if now - start + 1.2 * (now - round_start) > budget:
            print("no time for more rounds")
            break
finally:
    remote.terminate()

runs = [json.loads(p.read_text()) for p in results.glob("[0-9]*.json")]
print(f"\n| {scenario} | n | first build s | later builds s | malloc MB after build | malloc MB idle | malloc heaps | total MB idle | peak MB |")
print("|---|---|---|---|---|---|---|---|---|")
for arm in ARMS:
    a = [r for r in runs if r["arm"] == arm]
    m = lambda f: f"{median([f(r) for r in a]):.1f}"
    print(f"| {arm} | {len(a)} |", " | ".join([
        m(lambda r: r["build_s"][0]), m(lambda r: median(r["build_s"][1:])),
        m(lambda r: r["after_build"]["malloc_mb"]), m(lambda r: r["idle"]["malloc_mb"]),
        m(lambda r: r["idle"]["malloc_heaps"]), m(lambda r: r["idle"]["total_mb"]), m(lambda r: r["peak_mb"])]), "|")
