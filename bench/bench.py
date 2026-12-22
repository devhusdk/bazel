"""Measures cold fetches of many small repos with two Bazel binaries.

Usage: bench.py BIN_DIR OUT_DIR [--rounds N] [--delay SECONDS]

A local server sends each archive after a fixed delay, which stands for the network. Every run has a
new server and output base. The order of the binaries alternates from round to round.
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
PORT = 18765
# Loading threads, repos, hosts. "auto" is Bazel's default, the number of CPUs.
CASES = [
    ("16", 400, 8),
    ("64", 400, 8),
    ("16", 2000, 8),
    ("64", 2000, 8),
    ("auto", 400, 8),
    ("16", 400, 1),
]
METRICS = [
    ("wall time (s)", "{:.1f}"),
    ("peak heap in use (MB)", "{:.0f}"),
    ("peak heap after a GC (MB)", "{:.0f}"),
    ("peak RSS (MB)", "{:.0f}"),
]
HEAP = re.compile(r"\) (\d+)M->(\d+)M\(\d+M\)")


def run(binary, out, threads, repos, hosts, tag):
    base = out / "ob"
    gc_log = out / "gc.log"
    gc_log.unlink(missing_ok=True)
    bazel = [
        str(binary), "--nohome_rc", "--nosystem_rc", f"--output_base={base}",
        f"--output_user_root={out / 'user'}", f"--host_jvm_args=-Xlog:gc:file={gc_log}:tags:filecount=0",
    ]
    env = dict(os.environ, BENCH_N=str(repos), BENCH_HOSTS=str(hosts), BENCH_PORT=str(PORT))

    def info(key):
        return subprocess.run(
            bazel + ["info", key], cwd=HERE / "ws", env=env, check=True, text=True,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout.strip()

    pid = info("server_pid")
    command = bazel + [
        "fetch", f"--loading_phase_threads={threads}", "--repository_cache=", "--repo_contents_cache=",
        "--lockfile_mode=off", "@hub//:all",
    ]
    start = time.monotonic()
    fetch = subprocess.run(command, cwd=HERE / "ws", env=env, text=True, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT)
    wall = time.monotonic() - start
    if fetch.returncode:
        sys.exit(f"{tag} failed:\n{fetch.stdout[-3000:]}")
    fetched = len(list((base / "external").glob("*/f0")))
    if fetched != repos:
        sys.exit(f"{tag} fetched {fetched} of {repos} repos")
    status = pathlib.Path(f"/proc/{pid}/status").read_text()
    rss = int(re.search(r"VmHWM:\s+(\d+)", status).group(1)) / 1024
    used = int(re.match(r"\d+", info("used-heap-size")).group())
    pauses = [(int(a), int(b)) for a, b in HEAP.findall(gc_log.read_text())]
    subprocess.run(bazel + ["shutdown"], cwd=HERE / "ws", env=env, check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["chmod", "-R", "u+w", str(base)], check=True)
    shutil.rmtree(base)
    return [wall, max([used] + [p[0] for p in pauses]), max([0] + [p[1] for p in pauses]), rss]


def summary(results, rounds):
    lines = [f"Medians of {rounds} rounds, with their range.", "",
             "| loading threads | repos | hosts | metric | old | new |", "|---|---|---|---|---|---|"]
    for case in CASES:
        for i, (metric, form) in enumerate(METRICS):
            cells = []
            for arm in ("old", "new"):
                values = [r[i] for r in results.get((case, arm), [])]
                if values:
                    cells.append(f"{form.format(statistics.median(values))} "
                                 f"({form.format(min(values))} to {form.format(max(values))})")
                else:
                    cells.append("-")
            lines.append("| " + " | ".join([*map(str, case), metric, *cells]) + " |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("bin", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("out", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("--rounds", type=int, default=7)
    parser.add_argument("--delay", default="0.2")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    work = args.out.parent / "bench-work"
    work.mkdir(exist_ok=True)
    server = subprocess.Popen([sys.executable, str(HERE / "server.py"), str(PORT), args.delay])
    results = {}
    try:
        time.sleep(1)
        # Not measured: the first start of each binary unpacks it.
        for arm in ("old", "new"):
            run(args.bin / f"bazel-{arm}", work, "16", 20, 8, "warm-up")
        with open(args.out / "results.tsv", "w") as tsv:
            for number in range(1, args.rounds + 1):
                for case in CASES:
                    for arm in ("old", "new") if number % 2 else ("new", "old"):
                        tag = f"round {number}, {arm}, threads/repos/hosts {case}"
                        result = run(args.bin / f"bazel-{arm}", work, *case, tag)
                        results.setdefault((case, arm), []).append(result)
                        print(tag, *(f"{v:.1f}" for v in result), flush=True)
                        print(number, arm, *case, *(f"{v:.2f}" for v in result), sep="\t", file=tsv,
                              flush=True)
                (args.out / "summary.md").write_text(summary(results, number))
    finally:
        server.kill()


main()
