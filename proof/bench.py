"""Times commands on a cold Bazel server, interleaved, and prints the medians as a table.

Usage: bench.py WORKSPACE RUNS BINARY_BEFORE BINARY_AFTER

Every binary has its own output base with all repos fetched, so only the server is cold. "before, AOT
cache" is the first binary with a JDK AOT cache that was recorded with the same two commands.
"""

import os
import pathlib
import statistics
import subprocess
import sys
import tempfile
import time

COMMANDS = {
    "module resolution": ["mod", "dump_repo_mapping", "", "--repository_cache="],
    "analysis of dx": ["build", "--nobuild", "//cli/cli:dx", "--repository_cache="],
}


class Bazel:
    def __init__(self, workspace, *start):
        self.workspace = workspace
        self.start = start

    def with_jvm_flags(self, *flags):
        return Bazel(self.workspace, *self.start, *(f"--host_jvm_args={flag}" for flag in flags))

    def run(self, *args):
        result = subprocess.run(
            [*self.start, *args], cwd=self.workspace, capture_output=True, text=True
        )
        if result.returncode:
            sys.exit(f"{args} failed with {result.returncode}:\n{result.stderr[-6000:]}")
        return result.stdout

    def time_cold(self, command):
        self.run("shutdown")
        begin = time.monotonic()
        self.run(*command)
        return time.monotonic() - begin


def with_aot_cache(bazel, directory):
    config = directory / "server.aotconf"
    cache = directory / "server.aot"
    recorder = bazel.with_jvm_flags("-XX:AOTMode=record", f"-XX:AOTConfiguration={config}")
    for command in COMMANDS.values():
        recorder.run(*command)
    process = pathlib.Path("/proc") / recorder.run("info", "server_pid").strip()
    java = os.readlink(process / "exe")
    directory_of_server = os.readlink(process / "cwd")
    arguments = (process / "cmdline").read_bytes().decode().split("\0")
    jar = arguments.index("-jar")
    flags = [flag for flag in arguments[1:jar] if not flag.startswith("-XX:AOT")]
    recorder.run("shutdown")
    begin = time.monotonic()
    subprocess.run(
        [
            java,
            *flags,
            "-XX:AOTMode=create",
            f"-XX:AOTConfiguration={config}",
            f"-XX:AOTCache={cache}",
            *arguments[jar : jar + 2],
        ],
        cwd=directory_of_server,
        check=True,
        stdout=sys.stderr,
    )
    print(
        f"The AOT cache has {cache.stat().st_size / 1e6:.0f} MB and took"
        f" {time.monotonic() - begin:.0f} s to create.\n"
    )
    # With "on" the server doesn't start if it can't use the cache.
    return bazel.with_jvm_flags("-XX:AOTMode=on", f"-XX:AOTCache={cache}")


def main():
    workspace, runs, before, after = sys.argv[1:]
    directory = pathlib.Path(tempfile.mkdtemp())
    variants = {
        "before": Bazel(workspace, before, f"--output_base={directory}/before"),
        "after": Bazel(workspace, after, f"--output_base={directory}/after"),
    }
    for bazel in variants.values():
        for command in COMMANDS.values():
            bazel.run(*command)
    variants["before, AOT cache"] = with_aot_cache(variants["before"], directory)

    times = {(name, title): [] for title in COMMANDS for name in variants}
    for _ in range(int(runs)):
        for title, command in COMMANDS.items():
            for name, bazel in variants.items():
                times[name, title].append(bazel.time_cold(command))
    print("| Command | Bazel | median s | all runs |\n| --- | --- | --- | --- |")
    for (name, title), values in times.items():
        runs_text = " ".join(f"{value:.2f}" for value in values)
        print(f"| {title} | {name} | {statistics.median(values):.2f} | {runs_text} |")


main()
