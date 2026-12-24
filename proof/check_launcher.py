"""Runs the tests of //src/tools/launcher:launcher_test against the launcher of plain master.

The launcher of master ends the test program at the first path that it doesn't find, so gtest writes no list of
failures. Each run is therefore checked by its log. The new test looks up two kinds of entries, and the first one
would hide the second, so a second run leaves out the lookup of the first.

Usage: check_launcher.py HEAD_SHA MASTER_SHA, in a checkout that has both commits.
"""

import os
import pathlib
import re
import subprocess
import sys

HEAD, MASTER = sys.argv[1:]
BAZEL = ["bazel", "--output_user_root=C:/b"]
TARGET = "//src/tools/launcher:launcher_test"
TEST_FILE = "src/tools/launcher/launcher_test.cc"
NEW = "LauncherManifestTest.ResolvesNonAsciiAndEscapedKeys"
NON_ASCII_LOOKUP = """\
  EXPECT_EQ(launcher.Rlocation(L"_main/caf\\u00e9.jar", true),
            L"C:/out dir/caf\\u00e9.jar");
"""


def git(*args):
    return subprocess.run(["git", *args], stdout=subprocess.PIPE, check=True, encoding="utf-8").stdout


def run(test_filter):
    """Returns the exit code, the tests that started, those that passed, and the log."""
    code = subprocess.run([*BAZEL, "test", "--nocache_test_results", f"--test_filter={test_filter}", TARGET]).returncode
    log = (testlogs / "src/tools/launcher/launcher_test/test.log").read_text(encoding="utf-8", errors="replace")
    started = re.findall(r"^\[ RUN      \] (\S+)", log, re.MULTILINE)
    passed = re.findall(r"^\[       OK \] (\S+)", log, re.MULTILINE)
    return code, started, passed, log


def report(text):
    print(text, flush=True)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(text + "\n")


def check(title, good, result):
    code, started, passed, log = result
    report(f"- {'As expected' if good else 'NOT as expected'}: {title}. Exit code {code}, started {started}, passed {passed}")
    for line in log.splitlines():
        if "LAUNCHER ERROR" in line:
            report(f"  - `{line}`")
    return good


def fails_on(path, result):
    """Whether only the new test started, didn't pass, and stopped because the launcher didn't find the path."""
    code, started, passed, log = result
    # 3 is failed tests.
    return code == 3 and started == [NEW] and not passed and f"LAUNCHER ERROR: Rlocation failed on {path}," in log


sys.stdout.reconfigure(encoding="utf-8")
git("checkout", "--quiet", "--detach", MASTER)
old_tests = {".".join(names) for names in re.findall(r"^TEST\((\w+), (\w+)\)", git("show", f"{MASTER}:{TEST_FILE}"), re.MULTILINE)}
git("checkout", HEAD, "--", TEST_FILE)
report(f"### Without the fix: master {git('rev-parse', 'HEAD').strip()}")
changed = git("diff", "--name-only", "HEAD", "--", "src").split()
report(f"Changed below src: {changed}")
testlogs = pathlib.Path(subprocess.run([*BAZEL, "info", "bazel-testlogs"], stdout=subprocess.PIPE, check=True, encoding="utf-8").stdout.strip())

results = [changed == [TEST_FILE] and bool(old_tests)]
result = run(f"*-{NEW}")
results.append(check("the older tests pass", result[0] == 0 and set(result[1]) == set(result[2]) == old_tests, result))
result = run(NEW)
results.append(check("the new test fails on the non-ASCII path", fails_on("_main/caf\u00e9.jar", result), result))

test_file = pathlib.Path(TEST_FILE)
source = test_file.read_bytes().decode("utf-8")
if source.count(NON_ASCII_LOOKUP) != 1:
    sys.exit("The lookup of the non-ASCII path isn't in the test")
test_file.write_bytes(source.replace(NON_ASCII_LOOKUP, "").encode("utf-8"))
result = run(NEW)
results.append(check("without that lookup, it fails on the path with a space", fails_on("_main/a b\\c.jar", result), result))
sys.exit(0 if all(results) else 1)
