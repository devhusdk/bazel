"""Starts a Bazel server while the server_info.rawproto of a killed one is open.

Usage: open_server_info.py BAZEL_EXE {fixed|before}
"""

import _winapi
import os
import pathlib
import signal
import subprocess
import sys
import tempfile

bazel = os.path.abspath(sys.argv[1])
fixed = {"fixed": True, "before": False}[sys.argv[2]]
workspace = pathlib.Path(tempfile.mkdtemp(dir="C:/"))
(workspace / "MODULE.bazel").touch()


def info(key):
    result = subprocess.run(
        [bazel, "--ignore_all_rc_files", f"--output_user_root={workspace}-out", "info", key],
        cwd=workspace,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    )
    return result.returncode, result.stdout.strip()


def must_info(key):
    code, output = info(key)
    if code:
        sys.exit(f"bazel info {key} exited with {code}:\n{output}")
    return output.splitlines()[-1]


READ_WRITE = 0x1 | 0x2
DELETE = 0x4
ok = True
# The Bazel client opens the file with FILE_SHARE_DELETE. No change to Bazel can help with a program
# that doesn't, so the server must exit as before, and not hang.
for name, share, expect_start in [
    ("with FILE_SHARE_DELETE", READ_WRITE | DELETE, fixed),
    ("without FILE_SHARE_DELETE", READ_WRITE, False),
]:
    server_info = os.path.join(must_info("output_base"), "server", "server_info.rawproto")
    old_pid = must_info("server_pid")
    os.kill(int(old_pid), signal.SIGTERM)  # TerminateProcess
    handle = _winapi.CreateFile(
        server_info, _winapi.GENERIC_READ, share, _winapi.NULL, _winapi.OPEN_EXISTING, 0, _winapi.NULL
    )
    try:
        code, output = info("server_pid")
    finally:
        _winapi.CloseHandle(handle)
    if expect_start:
        good = code == 0 and output.splitlines()[-1] != old_pid
    else:
        good = code == 37 and "Failed to write server info file" in output
    ok &= good
    print(f"{'ok' if good else 'WRONG'}: {sys.argv[2]}, file open {name}: exit code {code}")
    if not good or code:
        print("\n".join(line for line in output.splitlines() if good is False or "server info" in line))

must_info("server_pid")
subprocess.run(
    [bazel, "--ignore_all_rc_files", f"--output_user_root={workspace}-out", "shutdown"], cwd=workspace
)
sys.exit(0 if ok else 1)
