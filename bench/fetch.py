"""Measures a cold fetch of a few large and many small archives with several Bazel binaries.

Usage: fetch.py BIN_DIR OUT_DIR ROUNDS

BIN_DIR has bazel-VARIANT binaries. Every round starts each of them once with 32 loading threads and
once with the default, in a new output root and without caches, against a file server on this
machine. Appends lines with workload, variant, metric and value to OUT_DIR/results.tsv.
"""

import hashlib
import io
import json
import multiprocessing
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import time

LARGE = 8
SMALL = 200
PORT = 8123
VARIANTS = ("base", "extract", "compensate", "extract-compensate")
# Shorter pauses between two small repositories are normal.
GAP_MS = 100


def write_archive(arguments):
    path, files, size = arguments
    with tarfile.open(path, "w:gz", compresslevel=6) as archive:

        def add(name, content):
            info = tarfile.TarInfo(name)
            info.size = len(content)
            archive.addfile(info, io.BytesIO(content))

        add("BUILD.bazel", b'exports_files(["file0"])\n')
        for i in range(files):
            # Hexadecimal digits of random bytes: text that gzip shrinks to about half.
            add(f"file{i}", os.urandom(size // 2).hex().encode())
    return path.name.split(".")[0], hashlib.sha256(path.read_bytes()).hexdigest()


def write_workspace(archives, workspace):
    archives.mkdir()
    workspace.mkdir()
    # 300 MB each.
    jobs = [(archives / f"large{i}.tar.gz", 3000, 100_000) for i in range(LARGE)]
    jobs += [(archives / f"small{i}.tar.gz", 1, 4_000) for i in range(SMALL)]
    with multiprocessing.Pool() as pool:
        checksums = pool.map(write_archive, jobs, chunksize=1)
    module = ['http_archive = use_repo_rule("@bazel_tools//tools/build_defs/repo:http.bzl", "http_archive")']
    for name, sha256 in checksums:
        url = f"http://127.0.0.1:{PORT}/{name}.tar.gz"
        module.append(f'http_archive(name = "{name}", sha256 = "{sha256}", urls = ["{url}"])')
    (workspace / "MODULE.bazel").write_text("\n".join(module) + "\n")
    labels = [f"@{name}//:file0" for name, _ in checksums]
    (workspace / "BUILD.bazel").write_text(f'filegroup(name = "files", srcs = {json.dumps(labels)})\n')


def analyze(events):
    """Returns the metrics of a JSON profile, times in ms."""
    fetches = {}
    extractions = []
    for event in events:
        if event.get("ph") != "X":
            continue
        start, end = event["ts"], event["ts"] + event["dur"]
        repo = re.search(r"\b(large|small)\d+\b", event["name"].replace("+", " "))
        if not repo:
            continue
        if event.get("cat") == "Fetching repository":
            # A repository can have more than one of these, when its fetch restarts.
            first, last = fetches.get(repo[0], (start, end))
            fetches[repo[0]] = (min(first, start), max(last, end))
        elif event["name"].startswith("extracting: ") and repo[1] == "large":
            extractions.append((start, end))
    small = [span for name, span in fetches.items() if name.startswith("small")]
    if len(small) != SMALL or len(extractions) != LARGE:
        raise RuntimeError(f"the profile has {len(small)} small repositories, {len(extractions)} extractions")

    begin = min(start for start, _ in fetches.values())
    small_done = max(end for _, end in small)
    # The times at which something happens, with the change in the number of running extractions.
    changes = [(start, 1) for start, _ in extractions] + [(end, -1) for _, end in extractions]
    changes += [(time_, 0) for span in small for time_ in span]
    gaps = []
    running, since = 0, None
    for time_, change in sorted(changes):
        if time_ > small_done:
            break
        if since is not None and (change == 0 or running + change < 4):
            gaps.append((time_ - since) / 1000)
            since = None
        running += change
        if running >= 4 and since is None:
            since = time_
    gaps = [gap for gap in gaps if gap >= GAP_MS]
    return {
        "2 first to last fetch (ms)": (max(end for _, end in fetches.values()) - begin) / 1000,
        "3 last small repository done after (ms)": (small_done - begin) / 1000,
        "4 no small repository moves while 4 archives are extracted, total (ms)": sum(gaps),
        "5 no small repository moves while 4 archives are extracted, longest (ms)": max(gaps, default=0),
    }


def measure(bazel, flags, workspace, scratch):
    root = scratch / "root"
    profile = scratch / "profile.json"
    startup = [bazel, "--ignore_all_rc_files", f"--output_user_root={root}"]

    def run(*args):
        return subprocess.run([*startup, *args], cwd=workspace, check=True, stdout=subprocess.PIPE, text=True).stdout

    # Starts the server, which isn't what this measures.
    run("info", "server_pid")
    start = time.monotonic()
    run(
        "build",
        "--nobuild",
        "--noshow_progress",
        f"--profile={profile}",
        "--noslim_profile",
        "--repository_cache=",
        "--repo_contents_cache=",
        "--lockfile_mode=off",
        *flags,
        "//:files",
    )
    metrics = {"1 wall time (ms)": (time.monotonic() - start) * 1000}
    metrics["6 peak heap (MB)"] = int(re.match(r"\d+", run("info", "peak-heap-size"))[0])
    run("shutdown")
    metrics.update(analyze(json.loads(profile.read_text())["traceEvents"]))
    # The install base is read-only.
    subprocess.run(["chmod", "-R", "u+w", root], check=True)
    shutil.rmtree(root)
    return metrics


def main():
    binaries, out, rounds = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), int(sys.argv[3])
    scratch = pathlib.Path(os.environ["RUNNER_TEMP"]) / "fetch"
    scratch.mkdir()
    out.mkdir(parents=True)
    workspace = scratch / "workspace"
    write_workspace(scratch / "archives", workspace)
    server = subprocess.Popen(
        [sys.executable, "-m", "http.server", str(PORT), "--bind", "127.0.0.1", "--directory", scratch / "archives"],
        stderr=subprocess.DEVNULL,
    )
    try:
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", PORT)).close()
                break
            except ConnectionRefusedError:
                time.sleep(0.2)
        for round_ in range(rounds):
            # Every variant takes every place in the order.
            first = round_ % len(VARIANTS)
            for workload, flags in (
                ("fetch, 32 loading threads", ["--loading_phase_threads=32"]),
                ("fetch, default loading threads", []),
            ):
                for variant in VARIANTS[first:] + VARIANTS[:first]:
                    metrics = measure(binaries.resolve() / f"bazel-{variant}", flags, workspace, scratch)
                    print(round_, workload, variant, metrics, flush=True)
                    with open(out / "results.tsv", "a", encoding="utf-8") as results:
                        for metric, value in metrics.items():
                            results.write(f"{workload}\t{variant}\t{metric}\t{round(value)}\n")
    finally:
        server.kill()


if __name__ == "__main__":
    main()
