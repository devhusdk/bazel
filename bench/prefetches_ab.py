#!/usr/bin/env python3
"""Compares how long the actions of rules_dx wait for their inputs with two Bazel binaries.

prefetches_ab.py RULES_DX WORK_DIR RESULTS_DIR BASE_NAME BASE_BINARY NEW_NAME NEW_BINARY
prefetches_ab.py PROFILE   prints the numbers of one profile

As in rules_dx's CI, the repos come from a remote cache and stay in memory, so that Bazel has to
write their source directories to disk for the local actions. The cache is in this process and has
only repos: every measured build has a new output base and runs all actions.

Exits with 1 if the comparison says nothing, or if the new binary doesn't make actions wait less.
"""

import collections
import gzip
import http.server
import json
import os
import pathlib
import shutil
import socket
import statistics
import subprocess
import sys
import threading
import time

WINDOWS = os.name == "nt"
ROUNDS = 4
# Rounds that would start after this many seconds are left out, so that the job ends in time.
LAST_START = 4 * 3600
REFUSED = object()
# CppCompile of musl, compiler-rt and libcxx. In rules_dx's run 50992966862, 1,734 of the 1,971
# actions that waited for a source directory were CppCompile, most of them of these. The second
# and third target also use the directories of the Windows SDK.
TARGETS = [
    "//cc/tests/fixtures/wasi:print_area",
    "//cc/tests/fixtures/c_app/cli:stock",
    "//cc/tests/fixtures/googletest:greeter_test",
]


class Cache(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    root = None

    def log_message(self, *args):
        pass

    def file(self):
        kind, digest = self.path.strip("/").split("/")[-2:]
        return self.root / kind / digest[:2] / digest

    def reply(self, code, size=0):
        self.send_response(code)
        self.send_header("Content-Length", str(size))
        self.end_headers()

    def do_GET(self):
        try:
            blob = open(self.file(), "rb")
        except FileNotFoundError:
            self.reply(404)
            return
        with blob:
            self.reply(200, os.fstat(blob.fileno()).st_size)
            if self.command != "HEAD":
                shutil.copyfileobj(blob, self.wfile, 1 << 20)

    do_HEAD = do_GET

    def do_PUT(self):
        file = self.file()
        file.parent.mkdir(parents=True, exist_ok=True)
        partial = file.with_name(f"{file.name}.{threading.get_ident()}")
        left = int(self.headers["Content-Length"])
        with open(partial, "wb") as blob:
            while left:
                part = self.rfile.read(min(left, 1 << 20))
                if not part:
                    raise ConnectionError("the upload ended early")
                blob.write(part)
                left -= len(part)
        try:
            os.replace(partial, file)
        except PermissionError:
            # On Windows, a file that is being read can't be replaced. It has the same contents.
            partial.unlink()
        self.reply(200)


class Server(http.server.ThreadingHTTPServer):
    # Windows limits other numbers to 200 and refuses the connections beyond them.
    request_queue_size = socket.SOMAXCONN
    daemon_threads = True


def outer_spans(events):
    """Returns the outermost "compose prefetches" spans of each thread that runs actions, as
    (seconds, whether another one is nested in it)."""
    names = {(e["pid"], e["tid"]): e["args"]["name"] for e in events if e.get("name") == "thread_name"}
    threads = collections.defaultdict(list)
    for e in events:
        thread = (e.get("pid"), e.get("tid"))
        # With #175, the threads with this name write the directories, and the action threads wait.
        if (e.get("name") == "compose prefetches" and "dur" in e
                and not names.get(thread, "").startswith("remote-repo-materialization")):
            threads[thread].append((e["ts"], e["ts"] + e["dur"]))
    result = []
    for spans in threads.values():
        end = None
        for start, stop in sorted(spans, key=lambda s: (s[0], -s[1])):
            if end is not None and start < end:
                result[-1][1] = True
            else:
                result.append([(stop - start) / 1e6, False])
                end = stop
    return result


def numbers(profile):
    with gzip.open(profile) as f:
        events = json.load(f)["traceEvents"]
    spans = outer_spans(events)
    nested = [seconds for seconds, is_nested in spans if is_nested]
    waits = sorted(seconds for seconds, _ in spans)
    return {
        # Before #175, a nested span is a source directory that is written or checked file by file.
        "nested": len(nested),
        "nested_s": sum(nested),
        "spans": len(spans),
        "wait_s": sum(waits),
        "wait_p50_s": statistics.median(waits) if waits else 0,
        "wait_p90_s": waits[len(waits) * 9 // 10] if waits else 0,
        "wait_max_s": max(waits, default=0),
        "critical_path_s": sum(e["dur"] for e in events
                               if e.get("cat") == "critical path component" and "dur" in e) / 1e6,
        "actions": sum(e.get("cat") in ("Local execution process wall time",
                                        "Sandbox execution process wall time") for e in events),
    }


def say(text):
    print(text, flush=True)


def delete(output_base):
    # Files can stay in use for a moment after the server has stopped, and Bazel makes files
    # read-only. The next build has another output base, so what stays only takes up space.
    if WINDOWS:
        time.sleep(5)
        subprocess.run(["cmd", "/c", "rmdir", "/s", "/q", f"\\\\?\\{output_base}"], stderr=subprocess.DEVNULL)
    else:
        subprocess.run(["sh", "-c", 'chmod -R u+w "$0" && rm -rf "$0"', str(output_base)])
    if output_base.exists():
        say(f"{output_base} could not be deleted")


def main(rules_dx, work, results, base_name, base_binary, new_name, new_binary):
    work.mkdir(parents=True)
    results.mkdir(parents=True, exist_ok=True)
    Cache.root = work / "cache"
    server = Server(("127.0.0.1", 0), Cache)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    binaries = {base_name: base_binary, new_name: new_binary}
    builds = 0

    def build(name, title, seed=False):
        for attempt in range(1, 4):
            result = build_once(name, title if attempt == 1 else f"{title}-again{attempt}", seed)
            if result is not REFUSED:
                return result
            say(f"{title}: attempt {attempt} doesn't count, the cache in this process refused a connection")
        sys.exit(f"{title}: the cache refused connections in every attempt, so the comparison says nothing")

    def build_once(name, title, seed):
        nonlocal builds
        builds += 1
        output_base = work / f"o{builds}"
        log = results / f"{title}.log"
        # The home and system rc files stay out: they can set other caches.
        bazel = [str(binaries[name]), "--nohome_rc", "--nosystem_rc", f"--output_base={output_base}",
                 "--experimental_remote_repo_contents_cache"]
        flags = [f"--remote_cache=http://127.0.0.1:{server.server_port}",
                 "--noremote_cache_compression", "--remote_max_connections=50", "--disk_cache=", "--repo_contents_cache=",
                 f"--repository_cache={work / 'downloads'}", "--lockfile_mode=update",
                 "--curses=no", "--color=no", "--noshow_progress",
                 f"--remote_upload_local_results={'true' if seed else 'false'}"]
        profile = results / f"{title}.profile.gz"

        def bz(*command):
            with open(log, "a") as out:
                return subprocess.run([*bazel, *command], cwd=rules_dx, stdout=out, stderr=out).returncode

        try:
            # Not measured: starts the server, evaluates the module extensions and analyzes.
            for attempt in range(5):
                time.sleep(30 * attempt)
                code = bz("build", "--nobuild", *flags, *TARGETS)
                if code == 0:
                    break
            seconds = 0
            if code == 0 and not seed:
                start = time.monotonic()
                code = bz("build", *flags, f"--profile={profile}", "--noslim_profile", *TARGETS)
                seconds = time.monotonic() - start
        finally:
            bz("shutdown")
            delete(output_base)
        # Bazel then recreates files or retries the build, which has nothing to do with the binaries.
        if "Connection refused" in log.read_text(errors="replace"):
            return REFUSED
        if code:
            sys.exit(f"{title} failed with exit code {code}:\n{log.read_text(errors='replace')[-8000:]}")
        return None if seed else {"variant": name, "wall_s": seconds, **numbers(profile)}

    began = time.monotonic()
    # Uploads repos, but no action results, because no action runs.
    for name in binaries:
        build(name, f"seed-{name}", seed=True)
        say(f"seeded with {name} after {time.monotonic() - began:.0f} s, "
            f"{shutil.disk_usage(work).free >> 30} GB free")
    runs = []
    for i in range(ROUNDS):
        if time.monotonic() - began > LAST_START:
            break
        order = [base_name, new_name] if i % 2 == 0 else [new_name, base_name]
        for name in order:
            runs.append({"round": i, **build(name, f"round{i}-{name}")})
            say(json.dumps(runs[-1]))
            (results / "runs.json").write_text(json.dumps(runs))

    def values(name, key):
        return [run[key] for run in runs if run["variant"] == name]

    lines = [f"{sys.platform}, {os.cpu_count()} CPUs, medians of {len(runs) // 2} rounds (lowest to highest)", "",
             f"| | {base_name} | {new_name} |", "|---|---|---|"]
    for key, title in (
        ("nested", "actions with a nested `compose prefetches` span"),
        ("nested_s", "their sum, thread-s"),
        ("wait_s", "all actions waiting for inputs, thread-s"),
        ("wait_p50_s", "p50 of a wait, s"),
        ("wait_p90_s", "p90, s"),
        ("wait_max_s", "longest, s"),
        ("wall_s", "wall time, s"),
        ("critical_path_s", "critical path, s"),
        ("actions", "local processes"),
    ):
        cells = [f"{statistics.median(v):.1f} ({min(v):.1f} to {max(v):.1f})"
                 for v in (values(base_name, key), values(new_name, key))]
        lines.append(f"| {title} | {' | '.join(cells)} |")
    problems = []
    if min(values(base_name, "nested")) < 100:
        problems.append(f"{base_name} has under 100 nested spans, so this build doesn't show the problem")
    if statistics.median(values(new_name, "wait_s")) >= statistics.median(values(base_name, "wait_s")):
        problems.append(f"actions wait as long for their inputs with {new_name} as with {base_name}")
    # Only a slowdown in every round counts, because runners vary.
    if min(values(new_name, "wall_s")) > max(values(base_name, "wall_s")):
        problems.append(f"every build with {new_name} took longer than every build with {base_name}")
    lines += ["", *(f"RED: {problem}" for problem in problems or ()), *(() if problems else ("GREEN",))]
    text = "\n".join(lines) + "\n"
    say(text)
    (results / "summary.md").write_text(text)
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write(text)
    sys.exit(bool(problems))


if __name__ == "__main__":
    if len(sys.argv) == 2:
        say(json.dumps(numbers(sys.argv[1]), indent=1))
    else:
        a = sys.argv[1:]
        main(*(pathlib.Path(x).resolve() for x in a[:3]), a[3], pathlib.Path(a[4]).resolve(), a[5],
             pathlib.Path(a[6]).resolve())
