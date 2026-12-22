#!/usr/bin/env python3
"""Compares how long two Bazel binaries take to fetch repos into an empty remote cache.

repo_upload_ab.py run SCENARIO BIN_DIR RESULTS_DIR   BIN_DIR contains bazel-base and bazel-new
repo_upload_ab.py summarize RESULTS_DIR              fails if a run is missing

Each run has a new output base and a new, empty bazel-remote in a container. netem delays the packets
to it, so that a request takes at least the round trip time of the scenario. The downloads of the
repo rules come from a repository cache that is filled before the first measured run.
"""

import json
import os
import pathlib
import re
import statistics
import subprocess
import sys
import time
import urllib.request

VARIANTS = ("base", "new")
# Runs a scenario once with few repos, to test this script before the long runs.
SMOKE = os.environ.get("AB_SMOKE") == "1"
ROUNDS = 1 if SMOKE else 5
REPOS = 20 if SMOKE else 1000
FILES = 20
IMAGE = "buchgr/bazel-remote-cache:v2.6.4"

# (round trip time in ms, whether the repos record inputs). None: the repos of //src:bazel.
SCENARIOS = {
    "inputs-100ms": (100, True),
    "inputs-20ms": (20, True),
    "no-inputs-100ms": (100, False),
    "bazel-100ms": (100, None),
    "bazel-20ms": (20, None),
}

REPO_BZL = """
def _repo_impl(rctx):
    if rctx.attr.inputs:
        rctx.getenv("REPO_UPLOAD_AB")
        rctx.watch(rctx.path(Label("//:input.txt")))
    rctx.file("BUILD", 'filegroup(name = "files", srcs = glob(["*.txt"]), visibility = ["//visibility:public"])')
    for i in range(%d):
        rctx.file("%%d.txt" %% i, ("%%s %%d\\n" %% (rctx.name, i)) * 50)
    return rctx.repo_metadata(reproducible = True)

repo = repository_rule(implementation = _repo_impl, attrs = {"inputs": attr.bool()})
""" % FILES


def sh(*command, **kwargs):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, **kwargs).stdout


def write_workspace(workspace, inputs):
    workspace.mkdir(parents=True)
    names = [f"r{i}" for i in range(REPOS)]
    (workspace / "repo.bzl").write_text(REPO_BZL)
    (workspace / "input.txt").write_text("input\n")
    lines = ['repo = use_repo_rule("//:repo.bzl", "repo")']
    lines += [f'repo(name = "{name}", inputs = {inputs})' for name in names]
    (workspace / "MODULE.bazel").write_text("\n".join(lines) + "\n")
    srcs = json.dumps([f"@{name}//:files" for name in names])
    (workspace / "BUILD").write_text(f'filegroup(name = "repos", srcs = {srcs})\n')


def set_round_trip_time(milliseconds):
    """Delays the packets from the host to the containers. Those back aren't delayed."""
    if subprocess.run(["sudo", "modprobe", "sch_netem"]).returncode:
        sh("sudo", "apt-get", "update", "-q")
        sh("sudo", "apt-get", "install", "-qy", f"linux-modules-extra-{os.uname().release}")
        sh("sudo", "modprobe", "sch_netem")
    sh("sudo", "tc", "qdisc", "replace", "dev", "docker0", "root", "netem",
       "delay", f"{milliseconds}ms", "limit", "1000000")


def start_cache(round_trip_time):
    """Starts an empty cache and returns its address."""
    subprocess.run(["docker", "rm", "-fv", "repo-upload-ab"], capture_output=True)
    # The server runs as a user that can't write to a volume, but to a tmpfs with this mode.
    sh("docker", "run", "-d", "--name", "repo-upload-ab", "--tmpfs", "/data:mode=1777,size=6g", IMAGE,
       "--max_size", "5", "--storage_mode", "uncompressed")
    address = sh("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                 "repo-upload-ab").strip()
    for _ in range(60):
        try:
            cache_status(address)
            break
        except OSError:
            time.sleep(1)
    else:
        sys.exit(sh("docker", "logs", "repo-upload-ab", stderr=subprocess.STDOUT))
    ping = sh("ping", "-c", "5", "-i", "0.2", address)
    fastest = float(re.search(r"= ([\d.]+)/", ping).group(1))
    if not round_trip_time <= fastest < round_trip_time + 10:
        sys.exit(f"the round trip takes {fastest} ms, not {round_trip_time}")
    return address


def cache_status(address):
    with urllib.request.urlopen(f"http://{address}:8080/status", timeout=5) as response:
        return json.load(response)


def run(scenario, bin_dir, results):
    round_trip_time, inputs = SCENARIOS[scenario]
    root = pathlib.Path(os.environ["RUNNER_TEMP"], f"ab-{scenario}{'-smoke' if SMOKE else ''}")
    if inputs is None:
        workspace, target = pathlib.Path(os.environ["GITHUB_WORKSPACE"]), "//src:bazel"
    else:
        workspace, target = root / "workspace", "//:repos"
        write_workspace(workspace, inputs)
    results.mkdir(parents=True, exist_ok=True)
    set_round_trip_time(round_trip_time)

    def fetch(variant, address):
        """Returns the wall time of a build that only fetches, loads and analyzes."""
        output_base = root / "output"
        bazel = [bin_dir / f"bazel-{variant}", f"--output_base={output_base}",
                 "--experimental_remote_repo_contents_cache"]
        environment = {**os.environ, "REPO_UPLOAD_AB": "1"}
        # Not measured: the start of the server.
        sh(*bazel, "info", "release", cwd=workspace, env=environment)
        command = [*bazel, "build", "--nobuild", "--curses=no", "--color=no",
                   f"--remote_cache=grpc://{address}:9092", "--repo_contents_cache=",
                   f"--repository_cache={root / 'downloads'}", "--loading_phase_threads=32", target]
        start = time.monotonic()
        process = subprocess.run(command, cwd=workspace, env=environment, text=True,
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        seconds = time.monotonic() - start
        sh(*bazel, "clean", "--expunge", cwd=workspace, env=environment)
        if process.returncode or "remote cache for repo" in process.stdout:
            print(process.stdout[-5000:], flush=True)
            return None
        return seconds

    # A download fails now and then. This also writes the lockfile, so that the measured runs don't
    # ask the registry.
    for attempt in range(5):
        if fetch("new", start_cache(round_trip_time)) is not None:
            break
        time.sleep(60 * attempt)
    else:
        sys.exit("can't fill the repository cache")

    for i in range(ROUNDS):
        # Alternates which variant is first.
        for variant in VARIANTS if i % 2 == 0 else VARIANTS[::-1]:
            address = start_cache(round_trip_time)
            seconds = fetch(variant, address)
            if seconds is None:
                sys.exit(f"{variant} failed in round {i}")
            result = {"scenario": scenario, "variant": variant, "round": i, "wall_s": seconds,
                      "cache_entries": cache_status(address)["NumFiles"]}
            if inputs is not None and result["cache_entries"] < REPOS * FILES:
                sys.exit(f"the repos weren't uploaded: {result}")
            print(json.dumps(result), flush=True)
            (results / f"{scenario}-{variant}-{i}.json").write_text(json.dumps(result))


def summarize(results):
    runs = [json.loads(path.read_text()) for path in sorted(results.glob("*.json"))]
    print("| scenario | base | new | difference of the medians | entries in the cache, base / new |")
    print("|---|---|---|---|---|")
    complete = True
    for scenario in SCENARIOS:
        cells, medians, entries = [], [], []
        for variant in VARIANTS:
            found = [r for r in runs if (r["scenario"], r["variant"]) == (scenario, variant)]
            complete &= len(found) == ROUNDS
            times = [r["wall_s"] for r in found]
            if not times:
                cells.append("missing")
                continue
            medians.append(statistics.median(times))
            cells.append(f"{medians[-1]:.1f} s ({min(times):.1f} to {max(times):.1f}, n={len(times)})")
            entries.append("-".join(str(n) for n in sorted({r["cache_entries"] for r in found})))
        difference = f"{medians[1] - medians[0]:+.1f} s" if len(medians) == 2 else ""
        print(f"| {scenario} | {' | '.join(cells)} | {difference} | {' / '.join(entries)} |")
    if not complete:
        sys.exit("some runs are missing")


if __name__ == "__main__":
    if sys.argv[1] == "run":
        run(sys.argv[2], pathlib.Path(sys.argv[3]).resolve(), pathlib.Path(sys.argv[4]).resolve())
    else:
        summarize(pathlib.Path(sys.argv[2]))
