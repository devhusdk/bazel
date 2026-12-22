"""Measures cold fetches of many small repos with different Bazel binaries.

Usage: bench.py BIN_DIR OUT_DIR [--rounds N] [--delay SECONDS] [--hosts N]

A local server sends each archive after a fixed delay, which stands for the network. Every run has a
new server and output base. The order of the arms turns around from round to round.
"""

import argparse
import os
import pathlib
import re
import shutil
import statistics
import subprocess
import sys
import time

HERE = pathlib.Path(__file__).resolve().parent
PORT, GRPC_PORT = 18765, 18766
# Name, binary and how many fetches may wait without a thread.
ARMS = {"old": ("old", 0), "limit 64": ("new", 64), "limit 256": ("new", 256), "no limit": ("new", 10**6)}
# Protocol, hosts, loading threads, repos, maximum heap. HTTP has 8 connections per host. "auto" is
# Bazel's default, the number of CPUs.
CASES = [
    ("http", 8, "16", 400, "4096m"),
    ("http", 8, "64", 400, "4096m"),
    ("http", 8, "16", 2000, "4096m"),
    ("http", 8, "64", 2000, "4096m"),
    ("http", 8, "auto", 400, "4096m"),
    # Here the 8 connections are the limit as soon as 8 repos are fetched at once. On dx10, the
    # spare threads may be enough for that.
    ("http", 1, "16", 400, "4096m"),
    ("http", 1, "auto", 400, "4096m"),
    ("grpc", 8, "16", 2000, "4096m"),
    ("grpc", 8, "32", 2000, "4096m"),
    ("grpc", 8, "32", 2000, "256m"),
]
METRICS = [
    ("wall time (s)", "{:.1f}"),
    ("peak heap in use (MB)", "{:.0f}"),
    ("peak heap after a GC (MB)", "{:.0f}"),
    ("peak RSS (MB)", "{:.0f}"),
    ("most requests at once", "{:.0f}"),
    ("requests", "{:.0f}"),
]
HEAP = re.compile(r"\) (\d+)M->(\d+)M\(\d+M\)")


def run(bin_dir, work, delay, arm, proto, hosts, threads, repos, heap, tag):
    """Returns the metrics, or None if the fetch failed."""
    base, gc_log, stats = work / "ob", work / "gc.log", work / "stats"
    gc_log.unlink(missing_ok=True)
    stats.unlink(missing_ok=True)
    binary, limit = ARMS[arm]
    bazel = [
        str(bin_dir / f"bazel-{binary}"), "--nohome_rc", "--nosystem_rc", f"--output_base={base}",
        f"--output_user_root={work / 'user'}", f"--host_jvm_args=-Xmx{heap}",
        f"--host_jvm_args=-Dbench.yield={limit}",
        f"--host_jvm_args=-Xlog:gc:file={gc_log}:tags:filecount=0",
    ]
    env = dict(os.environ, BENCH_N=str(repos), BENCH_HOSTS=str(hosts), BENCH_PORT=str(PORT))
    options = []
    server = ["server.py", str(PORT)]
    if proto == "grpc":
        server = ["grpc_server.py", str(GRPC_PORT)]
        options = [f"--remote_cache=grpc://127.0.0.1:{GRPC_PORT}", "--remote_max_connections=256",
                   f"--remote_downloader=grpc://127.0.0.1:{GRPC_PORT}",
                   "--remote_downloader_local_fallback"]

    def info(key):
        return subprocess.run(
            bazel + ["info", key], cwd=HERE / "ws", env=env, check=True, text=True,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout.strip()

    server = subprocess.Popen([sys.executable, str(HERE / server[0]), server[1], delay, str(stats)])
    try:
        pid = info("server_pid")
        command = bazel + [
            "fetch", f"--loading_phase_threads={threads}", "--repository_cache=",
            "--repo_contents_cache=", "--lockfile_mode=off", *options, "@hub//:all",
        ]
        start = time.monotonic()
        try:
            fetch = subprocess.run(command, cwd=HERE / "ws", env=env, text=True, timeout=900,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        except subprocess.TimeoutExpired:
            sys.exit(f"{tag} timed out")
        wall = time.monotonic() - start
        if fetch.returncode:
            print(f"{tag} failed with {fetch.returncode}:\n{fetch.stdout[-3000:]}", flush=True)
            # Out of memory is a result of the small heap, anything else a mistake.
            if heap != "256m":
                sys.exit(1)
            return None
        fetched = len(list((base / "external").glob("*/f0")))
        if fetched != repos:
            sys.exit(f"{tag} fetched {fetched} of {repos} repos")
        status = pathlib.Path(f"/proc/{pid}/status").read_text()
        rss = int(re.search(r"VmHWM:\s+(\d+)", status).group(1)) / 1024
        used = int(re.match(r"\d+", info("used-heap-size")).group())
        pauses = [(int(a), int(b)) for a, b in HEAP.findall(gc_log.read_text())]
        most, total = map(int, stats.read_text().split())
        if total < repos:
            sys.exit(f"{tag}: the server got only {total} requests")
        return [wall, max([used] + [p[0] for p in pauses]), max([0] + [p[1] for p in pauses]), rss,
                most, total]
    finally:
        subprocess.run(bazel + ["shutdown"], cwd=HERE / "ws", env=env, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL)
        server.kill()
        server.wait()
        subprocess.run(["chmod", "-R", "u+w", str(base)], check=True)
        shutil.rmtree(base)


def summary(results, rounds):
    lines = [f"Medians of {rounds} rounds, with their range.", "",
             "| protocol | hosts | loading threads | repos | heap | metric | " + " | ".join(ARMS) + " |",
             "|---" * (6 + len(ARMS)) + "|"]
    for case in CASES:
        for i, (metric, form) in enumerate(METRICS):
            cells = []
            for arm in ARMS:
                runs = results.get((case, arm), [])
                values = [r[i] for r in runs if r]
                failed = f", {len(runs) - len(values)} failed" if len(values) < len(runs) else ""
                if values:
                    cells.append(f"{form.format(statistics.median(values))} "
                                 f"({form.format(min(values))} to {form.format(max(values))}){failed}")
                else:
                    cells.append(f"-{failed}")
            lines.append("| " + " | ".join([*map(str, case), metric, *cells]) + " |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("bin", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("out", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("--rounds", type=int, default=6)
    parser.add_argument("--delay", default="0.2")
    parser.add_argument("--smoke", action="store_true", help="only few repos in each case")
    parser.add_argument("--hosts", type=int, help="only the cases with this many hosts")
    args = parser.parse_args()
    if args.smoke:
        CASES[:] = [("http", 1, "16", 20, "4096m"), ("grpc", 8, "16", 20, "4096m"), ("grpc", 8, "16", 20, "256m")]
    CASES[:] = [c for c in CASES if args.hosts in (None, c[1])]
    args.out.mkdir(parents=True, exist_ok=True)
    work = args.out.parent / "bench-work"
    work.mkdir(exist_ok=True)
    results = {}
    # Not measured: the first start of each binary unpacks it. Shows mistakes early, too.
    for arm in ARMS:
        for proto in ("http", "grpc"):
            print("warm-up", arm, proto, *run(args.bin, work, args.delay, arm, proto, 8, "16", 20, "4096m",
                                              "warm-up"), flush=True)
    with open(args.out / "results.tsv", "w") as tsv:
        for number in range(1, args.rounds + 1):
            for case in CASES:
                for arm in ARMS if number % 2 else reversed(ARMS):
                    tag = f"round {number}, {arm}, {case}"
                    result = run(args.bin, work, args.delay, arm, *case, tag)
                    results.setdefault((case, arm), []).append(result)
                    print(tag, *(f"{v:.1f}" for v in result or []), flush=True)
                    print(number, arm, *case, *(f"{v:.2f}" for v in result or []), sep="\t", file=tsv,
                          flush=True)
            (args.out / "summary.md").write_text(summary(results, number))


main()
