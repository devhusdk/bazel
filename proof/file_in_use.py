"""Looks up an unchanged repo in the remote repo contents cache while a file that was downloaded for it is in use.

file_in_use.py WORK_DIR fails|works BAZEL

Two cases: this script has the file open, and a persistent Java worker runs from the JDK in the repo. On
Windows, neither file can be deleted. Exits 1 unless the second build does in both what the argument says.
On other systems this only tries the steps, and the second build always works.
"""

import http.server
import os
import pathlib
import subprocess
import sys
import threading

REPO_BZL = """def _repo_impl(rctx):
    rctx.file("BUILD", "exports_files(['data.txt'])")
    rctx.file("data.txt", "x" * 100000)
    print("JUST FETCHED")
    return rctx.repo_metadata(reproducible = True)

repo = repository_rule(_repo_impl)
"""
BUILD = """load("@rules_java//java:java_library.bzl", "java_library")

genrule(
    name = "held",
    srcs = ["held.in", "@my_repo//:data.txt"],
    outs = ["held.txt"],
    cmd = "cat $(SRCS) > $@",
    cmd_bat = "type $(location held.in) > $@ && type $(location @my_repo//:data.txt) >> $@",
)

java_library(name = "worker", srcs = ["A.java"])
"""


class Cache(http.server.BaseHTTPRequestHandler):
    """A remote cache in memory. A disk cache alone has no remote repo contents cache."""

    protocol_version = "HTTP/1.1"
    blobs = {}

    def answer(self, status, body=b""):
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        blob = self.blobs.get(self.path)
        self.answer(404) if blob is None else self.answer(200, blob)

    def do_PUT(self):
        self.blobs[self.path] = self.rfile.read(int(self.headers["Content-Length"]))
        self.answer(200)

    def log_message(self, *args):
        pass


class Case:
    def __init__(self, work, name, bazel, port):
        self.port = port
        self.ws = work / name
        self.ws.mkdir(parents=True)
        self.name = name
        (self.ws / "MODULE.bazel").write_text(
            'bazel_dep(name = "rules_java", version = "10.0.0")\n'
            'repo = use_repo_rule("//:repo.bzl", "repo")\nrepo(name = "my_repo")\n'
        )
        (self.ws / "repo.bzl").write_text(REPO_BZL)
        (self.ws / "BUILD").write_text(BUILD)
        self.command = [
            bazel, "--nohome_rc", "--nosystem_rc", "--noworkspace_rc", "--experimental_remote_repo_contents_cache",
            f"--output_user_root={work / 'our'}",
        ]
        self.output_base = work / ("seed-" + name)

    def bazel(self, *args):
        result = subprocess.run(
            [*self.command, f"--output_base={self.output_base}", *args], cwd=self.ws, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, errors="replace")
        return result.returncode, result.stdout

    def build(self, revision):
        (self.ws / "held.in").write_text(f"{revision}\n")
        (self.ws / "A.java").write_text(f"class A {{ int revision = {revision}; }}\n")
        return self.bazel(
            "build", "--color=no", "--curses=no", "--verbose_failures", "--nokeep_state_after_build",
            f"--remote_cache=http://127.0.0.1:{self.port}", "--repo_contents_cache=", "--remote_download_outputs=minimal",
            "--java_runtime_version=remotejdk_21", "--strategy=Javac=worker", f"//:{self.name}")

    def must_build(self, revision):
        code, log = self.build(revision)
        if code:
            sys.exit(f"RED: {self.name}: build {revision} failed before the file was in use:\n{log[-8000:]}")
        return log

    def the_file(self, pattern):
        """Returns the downloaded file that is in use from now on."""
        found = [f for f in (self.output_base / "external").glob(pattern) if f.is_file()]
        if len(found) != 1:
            sys.exit(f"RED: {self.name}: expected one downloaded {pattern}: {found}")
        return found[0]


def main():
    work, expected, bazel = pathlib.Path(sys.argv[1]).resolve(), sys.argv[2], sys.argv[3]
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Cache)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    good = True
    for name, pattern in (
        ("held", "*my_repo/data.txt"),
        ("worker", "*remotejdk25_win/bin/java.dll" if os.name == "nt" else "*remotejdk25_linux/bin/java"),
    ):
        case = Case(work, name, bazel, server.server_port)
        case.must_build(1)  # Fetches the repos and uploads them.
        case.bazel("shutdown")
        case.output_base = work / ("ob-" + name)
        log = case.must_build(2)  # Downloads the files. The worker of this build stays.
        if "JUST FETCHED" in log or (name == "worker" and "worker" not in log):
            sys.exit(f"RED: {name}: the repo wasn't cached or no worker ran:\n{log[-8000:]}")
        used = case.the_file(pattern)
        before = used.stat()
        handle = open(used, "rb") if name == "held" else None
        code, log = case.build(3)
        if handle:
            handle.close()
        denied = "Permission denied" in log
        kept = used.exists() and (used.stat().st_ino, used.stat().st_mtime_ns) == (before.st_ino, before.st_mtime_ns)
        print(f"### {name}: exit code {code}, permission denied: {denied}, file kept: {kept}\n{log[-6000:]}", flush=True)
        case.bazel("shutdown")
        as_expected = (code != 0 and denied) if expected == "fails" else (code == 0 and not denied and kept)
        if os.name != "nt":
            as_expected = code == 0 and kept == (expected == "works")
        print(f"{'GREEN' if as_expected else 'RED'}: {name}: expected that it {expected}", flush=True)
        good &= as_expected
    sys.exit(0 if good else 1)


main()
