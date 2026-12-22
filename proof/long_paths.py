r"""Runs ReadsManifestOfLongExePath with and without \\?\, each with LongPathsEnabled 0 and 1.

It has to pass with \\?\. The result without it only shows whether the prefix is needed.

Usage: long_paths.py PREFIX_TEST_EXE PLAIN_TEST_EXE
"""

import os
import pathlib
import subprocess
import sys
import tempfile
import winreg

sys.stdout.reconfigure(encoding="utf-8")
KEY = r"SYSTEM\CurrentControlSet\Control\FileSystem"
VALUE = "LongPathsEnabled"
TEST = "LauncherCodePageTest.ReadsManifestOfLongExePath"

passed = {}
with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, KEY, access=winreg.KEY_READ | winreg.KEY_WRITE) as key:
    before = winreg.QueryValueEx(key, VALUE)[0]
    print(f"{VALUE} of the runner: {before}")
    try:
        for enabled in 0, 1:
            # Windows reads the value once per process, so it applies to each new test process.
            winreg.SetValueEx(key, VALUE, 0, winreg.REG_DWORD, enabled)
            for variant, exe in ("prefix", sys.argv[1]), ("plain", sys.argv[2]):
                # Not cleaned up: after a failure, long paths can remain.
                env = dict(os.environ, TEST_TMPDIR=tempfile.mkdtemp())
                run = subprocess.run(
                    [str(pathlib.Path(exe).resolve()), f"--gtest_filter={TEST}"],
                    env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=300)
                output = run.stdout.decode("utf-8", "replace")
                if f"[ RUN      ] {TEST}" not in output:
                    sys.exit(f"The test didn't run:\n{output}")
                passed[variant, enabled] = run.returncode == 0
                print(f"{VALUE}={enabled}, {variant}: {'passed' if run.returncode == 0 else 'FAILED'}")
                if run.returncode != 0:
                    print("\n".join("    " + line for line in output.splitlines() if not line.startswith("[")))
    finally:
        winreg.SetValueEx(key, VALUE, 0, winreg.REG_DWORD, before)
sys.exit(0 if passed["prefix", 0] and passed["prefix", 1] else 1)
