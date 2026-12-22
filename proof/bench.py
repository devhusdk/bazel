"""Times module resolution with several Bazel binaries, interleaved, and prints the medians.

Usage: bench.py WORKSPACE RUNS NAME=BINARY...

Every binary has its own output base with all repos of the module resolution fetched.
"""

import collections
import gzip
import json
import pathlib
import statistics
import subprocess
import sys
import tempfile
import time

RESOLVE = ["mod", "dump_repo_mapping", ""]
NO_CACHE = "--repository_cache="


class Bazel:
    def __init__(self, workspace, binary, output_base):
        self.workspace = workspace
        self.start = [binary, f"--output_base={output_base}"]

    def run(self, *args):
        result = subprocess.run(
            [*self.start, *args], cwd=self.workspace, capture_output=True, text=True
        )
        if result.returncode:
            sys.exit(f"{args} failed with {result.returncode}:\n{result.stderr[-6000:]}")

    def time(self, *args):
        begin = time.monotonic()
        self.run(*args)
        return time.monotonic() - begin


def cold_server(bazel, *flags):
    bazel.run("shutdown")
    return bazel.time(*RESOLVE, *flags)


def after_lockfile_update(bazel, lockfile, number):
    """A warm server whose lockfile gets the hash of one more module file, as after a git pull."""
    # The previous command may have rewritten the lockfile.
    bazel.run(*RESOLVE)
    content = lockfile.read_text()
    start = '"registryFileHashes": {\n'
    if start not in content:
        sys.exit("the lockfile has another format than this script expects")
    entry = f'    "https://bcr.bazel.build/modules/bench/{number}/MODULE.bazel": "{number:064x}",\n'
    lockfile.write_text(content.replace(start, start + entry, 1))
    seconds = bazel.time(*RESOLVE)
    lockfile.write_text(content)
    return seconds


def downloads(bazel, profile):
    bazel.run("shutdown")
    bazel.run(*RESOLVE, NO_CACHE, f"--profile={profile}")
    with gzip.open(profile) as file:
        events = json.load(file)["traceEvents"]
    names = [e["name"] for e in events if e.get("name", "").startswith("download file: ")]
    repeated = sum(count - 1 for count in collections.Counter(names).values())
    return len(names), repeated


def main():
    workspace = pathlib.Path(sys.argv[1])
    runs = int(sys.argv[2])
    directory = pathlib.Path(tempfile.mkdtemp())
    variants = {}
    for argument in sys.argv[3:]:
        name, binary = argument.split("=", 1)
        variants[name] = Bazel(workspace, binary, directory / f"output-base-{len(variants)}")
    for bazel in variants.values():
        bazel.run(*RESOLVE)

    lockfile = workspace / "MODULE.bazel.lock"
    scenarios = {
        "cold server, no repository cache": lambda bazel, _: cold_server(bazel, NO_CACHE),
        "cold server": lambda bazel, _: cold_server(bazel),
        "warm server after a lockfile update": lambda bazel, number: after_lockfile_update(
            bazel, lockfile, number
        ),
    }
    print("| Scenario | Bazel | median s | all runs |\n| --- | --- | --- | --- |")
    number = 0
    for scenario, measure in scenarios.items():
        times = {name: [] for name in variants}
        for _ in range(runs):
            for name, bazel in variants.items():
                number += 1
                times[name].append(measure(bazel, number))
        for name, values in times.items():
            all_runs = " ".join(f"{value:.2f}" for value in values)
            print(f"| {scenario} | {name} | {statistics.median(values):.2f} | {all_runs} |")

    print("\n| Bazel | downloads on a cold server, no repository cache | repeated |")
    print("| --- | --- | --- |")
    for name, bazel in variants.items():
        count, repeated = downloads(bazel, directory / "profile.gz")
        print(f"| {name} | {count} | {repeated} |")
    for bazel in variants.values():
        bazel.run("shutdown")


main()
