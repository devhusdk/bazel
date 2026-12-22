#!/usr/bin/env python3
"""Compares how long two Bazel binaries take to log many actions that have one large source directory
as an input to the compact execution log. The directory belongs to an external repository that Bazel
serves from memory, because the remote repo contents cache has it.

execlog_source_dir_ab.py run SCENARIO BIN_DIR RESULTS_DIR   BIN_DIR contains bazel-base and bazel-new
execlog_source_dir_ab.py summarize RESULTS_DIR   fails if a run is missing or the logs differ

Each run has a new output base and thus a new server, which hasn't digested any file yet. Loading and
analysis aren't measured. The actions are remote cache hits: a local action would download the
directory first, which has nothing to do with the log.
"""

import gzip
import hashlib
import http.server
import json
import os
import pathlib
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time

WINDOWS = os.name == "nt"
VARIANTS = ("base", "new")
# Runs a scenario once with a small directory, to test this script before the long runs.
SMOKE = os.environ.get("AB_SMOKE") == "1"
ROUNDS = 1 if SMOKE else 5
ACTIONS = 200
# Number of files in the source directory. The server caches the digests of up to 50,000 files.
SCENARIOS = {"in-memory-20000": 20_000, "in-memory-100000": 100_000}

RULE = """
def _impl(ctx):
    outs = []
    for i in range(%d):
        out = ctx.actions.declare_file("%%d.out" %% i)
        ctx.actions.run(
            executable = ctx.file.tool,
            arguments = [out.path],
            inputs = [ctx.file.dir],
            outputs = [out],
        )
        outs.append(out)
    return DefaultInfo(files = depset(outs))

actions = rule(_impl, attrs = {
    "dir": attr.label(allow_single_file = True),
    "tool": attr.label(allow_single_file = True),
})
""" % ACTIONS

REPO_RULE = """
def _impl(rctx):
    for i in range(rctx.attr.files):
        rctx.file("data/d%d/%d.txt" % (i // 1000, i), ("%d\\n" % i) * 800)
    rctx.file("data/nested/file.txt")

    # What the log lists must not change for an empty directory.
    rctx.file("data/empty/file.txt")
    rctx.delete("data/empty/file.txt")
    rctx.file("BUILD", 'exports_files(["data"])')
    print("REPOSITORY FETCHED")
    return rctx.repo_metadata(reproducible = True)

big_repo = repository_rule(_impl, attrs = {"files": attr.int()})
"""


class Cache(http.server.BaseHTTPRequestHandler):
    """An HTTP remote cache that keeps everything in memory."""

    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True
    blobs = {}

    def reply(self, status, body=b""):
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        body = self.blobs.get(self.path)
        self.reply(404) if body is None else self.reply(200, body)

    def do_PUT(self):
        self.blobs[self.path] = self.rfile.read(int(self.headers["Content-Length"]))
        self.reply(200)

    def log_message(self, *args):
        pass


class CacheServer(http.server.ThreadingHTTPServer):
    request_queue_size = 256


def file_count(scenario):
    return 500 if SMOKE else SCENARIOS[scenario]


def write_workspace(workspace, files):
    workspace.mkdir(parents=True)
    (workspace / "MODULE.bazel").write_text(
        'big_repo = use_repo_rule("//:repo.bzl", "big_repo")\n'
        f'big_repo(name = "big", files = {files})\n')
    (workspace / "repo.bzl").write_text(REPO_RULE)
    (workspace / "defs.bzl").write_text(RULE)
    tool = workspace / ("tool.bat" if WINDOWS else "tool.sh")
    tool.write_text('@echo off\nset "out=%~1"\necho x> "%out:/=\\%"\n' if WINDOWS
                    else '#!/bin/sh\necho x > "$1"\n')
    tool.chmod(0o755)
    (workspace / "BUILD").write_text(
        f'load("defs.bzl", "actions")\nactions(name = "actions", dir = "@big//:data", tool = "{tool.name}")\n')


def fields(message):
    """Yields the number and value of each field of a serialized protocol buffer message."""
    position = 0

    def varint():
        nonlocal position
        value = shift = 0
        while True:
            byte = message[position]
            position += 1
            value |= (byte & 0x7F) << shift
            shift += 7
            if byte < 0x80:
                return value

    while position < len(message):
        tag = varint()
        kind = tag & 7
        if kind == 0:
            value = varint()
        else:
            size = {1: 8, 5: 4}.get(kind) or varint()
            value = message[position:position + size]
            position += size
        yield tag >> 3, value


def read_log(path):
    """Returns the number of spawns, and the number of files and the hash of the directory's entry."""
    log = subprocess.run(["zstd", "-dc", path], check=True, stdout=subprocess.PIPE).stdout
    spawns, directories = 0, []
    # The entries are length-delimited, like the fields of a message without their tags.
    position = 0
    while position < len(log):
        size = shift = 0
        while True:
            byte = log[position]
            position += 1
            size |= (byte & 0x7F) << shift
            shift += 7
            if byte < 0x80:
                break
        for number, value in fields(log[position:position + size]):
            if number == 7:  # ExecLogEntry.spawn
                spawns += 1
            elif number == 4:  # ExecLogEntry.directory
                directories.append(value)
        position += size
    if len(directories) != 1:
        sys.exit(f"the log has {len(directories)} directories")
    files = sum(number == 2 for number, _ in fields(directories[0]))
    return spawns, files, hashlib.sha256(directories[0]).hexdigest()


def run(scenario, bin_dir, results):
    root = pathlib.Path(os.environ["RUNNER_TEMP"], f"ab-{scenario}{'-smoke' if SMOKE else ''}")
    workspace, output_base = root / "workspace", root / "output"
    write_workspace(workspace, file_count(scenario))
    results.mkdir(parents=True, exist_ok=True)
    cache = CacheServer(("127.0.0.1", 0), Cache)
    threading.Thread(target=cache.serve_forever, daemon=True).start()

    def measure(variant, seed=False):
        """The seed run fetches the repository, runs the actions and fills the remote cache."""
        bazel = [str(bin_dir / f"bazel-{variant}{'.exe' if WINDOWS else ''}"),
                 "--nohome_rc", "--nosystem_rc", f"--output_base={output_base}",
                 "--experimental_remote_repo_contents_cache",
                 f"--server_jvm_out={root / 'jvm.log'}", "--host_jvm_args=-Xlog:gc"]
        flags = ["--curses=no", "--color=no", f"--repository_cache={root / 'downloads'}",
                 # The local cache of repositories would put the directory on the disk.
                 "--repo_contents_cache=", f"--remote_cache=http://127.0.0.1:{cache.server_port}",
                 "--spawn_strategy=local", "--jobs=64", "//:actions"]

        def sh(*command):
            return subprocess.run([*bazel, *command], cwd=workspace, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True, errors="replace")

        fetched = False
        # Downloads fail now and then.
        for attempt in range(5):
            process = sh("build", "--nobuild", *flags)
            fetched |= "REPOSITORY FETCHED" in process.stdout
            if process.returncode == 0:
                break
            time.sleep(30 * attempt)
        log, profile = root / "log", root / "profile.gz"
        if process.returncode == 0:
            start = time.monotonic()
            process = sh("build", f"--execution_log_compact_file={log}", f"--profile={profile}", *flags)
            seconds = time.monotonic() - start
        if process.returncode:
            sys.exit(f"{variant} failed:\n{process.stdout[-5000:]}")
        # The seed run shows that these checks can tell the difference.
        on_disk = any(output_base.glob("external/*/data/d0/0.txt"))
        hits = re.search(r"\b(\d+) remote cache hit", process.stdout)
        state = (fetched, on_disk, int(hits[1]) if hits else 0)
        if state != ((True, True, 0) if seed else (False, False, ACTIONS)):
            sys.exit(f"{variant}, seed={seed}: (fetched, on disk, remote cache hits) is {state}:\n"
                     f"{process.stdout[-5000:]}")
        # In MB, after a full garbage collection: what the server keeps for the next build.
        kept = int(re.search(r"^(\d+)MB$", sh("info", "used-heap-size-after-gc").stdout, re.M)[1])
        sh("shutdown")
        # Every garbage collection logs the heap before and after it: "512M->100M(1024M)".
        gc_log = (root / "jvm.log").read_text(errors="replace")
        peak = max(int(m[1]) for m in re.finditer(r"\b(\d+)M->\d+M\(", gc_log))
        with gzip.open(profile) as f:
            events = json.load(f)["traceEvents"]

        def spans(name):
            # Bazel leaves out spans shorter than 10 ms.
            return [e["dur"] / 1e6 for e in events if e.get("cat") == "logging spawn" and e["name"] == name] or [0]

        logging, waiting = spans("logSpawn"), spans("logEntry/waitForPendingEntry")
        spawns, files, digest = read_log(log)
        if WINDOWS:
            # Files of the output base can stay in use for a moment after the server has stopped.
            time.sleep(5)
        # Bazel removes the write permission of outputs.
        subprocess.run(["cmd", "/c", "rmdir", "/s", "/q", str(output_base)] if WINDOWS
                       else ["sh", "-c", 'chmod -R u+w "$0" && rm -rf "$0"', str(output_base)])
        if output_base.exists():
            shutil.rmtree(output_base)
        return {"scenario": scenario, "os": sys.platform, "variant": variant, "wall_s": seconds,
                "longest_s": max(logging), "total_s": sum(logging), "longest_wait_s": max(waiting),
                "wait_s": sum(waiting), "peak_mb": peak, "kept_mb": kept, "spawns": spawns,
                "files": files, "digest": digest}

    # Not recorded: fill the remote cache, the repository cache and the file system cache.
    measure("base", seed=True)
    if not SMOKE:
        for variant in VARIANTS:
            measure(variant)
    for i in range(ROUNDS):
        # Alternates which variant is first.
        for variant in VARIANTS if i % 2 == 0 else VARIANTS[::-1]:
            result = {**measure(variant), "round": i}
            print(json.dumps(result), flush=True)
            expected = file_count(scenario) + 1
            if (result["spawns"], result["files"]) != (ACTIONS, expected):
                sys.exit(f"the log is incomplete: expected {ACTIONS} spawns and {expected} files")
            (results / f"{sys.platform}-{scenario}-{variant}-{i}.json").write_text(json.dumps(result))


def summarize(results):
    runs = [json.loads(path.read_text()) for path in sorted(results.glob("*.json"))]
    problems = []
    print("| OS | files | | base | new |\n|---|---|---|---|---|")
    for system in ("linux", "win32"):
        for scenario, files in SCENARIOS.items():
            found = [r for r in runs if (r["os"], r["scenario"]) == (system, scenario)]
            by_variant = {v: [r for r in found if r["variant"] == v] for v in VARIANTS}
            if any(len(rs) != ROUNDS for rs in by_variant.values()):
                problems.append(f"{system} {scenario}: runs are missing")
            if len({r["digest"] for r in found}) != 1:
                problems.append(f"{system} {scenario}: the logs differ")
            for key, name, unit in (
                    ("wall_s", "build", "s"), ("longest_s", "longest `logSpawn`", "s"),
                    ("total_s", "all `logSpawn`", "s"), ("longest_wait_s", "longest wait for an entry", "s"),
                    ("wait_s", "all waits for an entry", "s"), ("peak_mb", "peak heap", "MB"),
                    ("kept_mb", "heap kept after the build", "MB")):
                digits = 2 if unit == "s" else 0
                cells = []
                for rs in by_variant.values():
                    values = [r[key] for r in rs]
                    cells.append(f"{statistics.median(values):.{digits}f} {unit} ({min(values):.{digits}f} to "
                                 f"{max(values):.{digits}f}, n={len(values)})" if values else "missing")
                print(f"| {system} | {files} | {name} | {' | '.join(cells)} |")
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    if sys.argv[1] == "run":
        run(sys.argv[2], pathlib.Path(sys.argv[3]).resolve(), pathlib.Path(sys.argv[4]).resolve())
    else:
        summarize(pathlib.Path(sys.argv[2]))
