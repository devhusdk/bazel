r"""Checks that CreateActCtxW needs \\?\ for a path of 260 or more characters.

Calls it directly, then runs a test of the launcher that was built with and without the prefix. Both happen with
LongPathsEnabled 0 and 1, in new processes, because Windows reads the value once per process.

Without the prefix, a long path has to fail with LongPathsEnabled 0. With 1, the result is only printed.

Usage: long_paths.py TEST EXPECTATION PREFIX_TEST_EXE PLAIN_TEST_EXE
EXPECTATION is a part of the one failure that TEST must have without the prefix.
"""

import contextlib
import ctypes
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import winreg

from failures import read_results

ROOT = r"C:\proof"
PREFIX = "\\\\?\\"
KEY = r"SYSTEM\CurrentControlSet\Control\FileSystem"
VALUE = "LongPathsEnabled"


@contextlib.contextmanager
def restored_setting():
    """Yields a function that sets LongPathsEnabled, and restores the value at the end."""
    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, KEY, access=winreg.KEY_READ | winreg.KEY_WRITE) as key:
        before = winreg.QueryValueEx(key, VALUE)[0]
        print(f"{VALUE} of the runner: {before}")
        try:
            yield lambda value: winreg.SetValueEx(key, VALUE, 0, winreg.REG_DWORD, value)
        finally:
            winreg.SetValueEx(key, VALUE, 0, winreg.REG_DWORD, before)


def create_executables():
    """Copies java.exe to paths on both sides of the limit, which includes the null at the end."""
    java = pathlib.Path(os.environ["JAVA_HOME"], "bin", "java.exe")
    directory = tempfile.mkdtemp(dir=ROOT) + "\\directory" * 18
    os.makedirs(PREFIX + directory)
    paths = [tempfile.mkdtemp(dir=ROOT) + "\\java.exe"]
    for length in 259, 260, 300:
        paths.append(f"{directory}\\{'j' * (length - len(directory) - 5)}.exe")
        assert len(paths[-1]) == length
    for path in paths:
        shutil.copyfile(java, PREFIX + path)
    return paths


def check_calls(enabled, executables):
    """Calls CreateActCtxW directly and returns what isn't as expected."""
    script = pathlib.Path(__file__).with_name("create_act_ctx.py")
    paths = [prefix + path for path in executables for prefix in ("", PREFIX)]
    output = subprocess.run([sys.executable, script, *paths], stdout=subprocess.PIPE, check=True, timeout=300).stdout
    problems = []
    for path, (context_error, attributes_error) in zip(paths, json.loads(output)):
        has_prefix = path.startswith(PREFIX)
        length = len(path.removeprefix(PREFIX))
        case = f"{VALUE}={enabled}, {length} characters, {'prefix' if has_prefix else 'plain'}"
        print(f"{case}: CreateActCtxW {describe(context_error)}, GetFileAttributesW {describe(attributes_error)}")
        is_long = length >= 260 and not has_prefix
        # Shows that the setting applies to the process.
        if bool(attributes_error) != (is_long and enabled == 0):
            problems.append(f"{case}: GetFileAttributesW {describe(attributes_error)}")
        if bool(context_error) != is_long and not (is_long and enabled == 1):
            problems.append(f"{case}: CreateActCtxW {describe(context_error)}")
    return problems


def describe(error):
    return f"failed ({error}: {ctypes.FormatError(error).strip()})" if error else "worked"


def check_test(enabled, test, expectation, prefix_exe, plain_exe):
    """Runs both builds of the launcher's test and returns what isn't as expected."""
    problems = []
    for variant, exe in ("prefix", prefix_exe), ("plain", plain_exe):
        # Not cleaned up: after a failure, long paths can remain.
        directory = tempfile.mkdtemp(dir=ROOT)
        results = pathlib.Path(directory, "results.xml")
        run = subprocess.run(
            [pathlib.Path(exe).resolve(), f"--gtest_filter={test}", f"--gtest_output=xml:{results}"],
            env=dict(os.environ, TEST_TMPDIR=directory),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=300,
        )
        case = f"{VALUE}={enabled}, {test}, {variant}"
        if not results.exists():
            problems.append(f"{case}: no results:\n{run.stdout.decode('utf-8', 'replace')}")
            continue
        failures, skipped = read_results(results)
        if test not in failures or skipped:
            problems.append(f"{case}: didn't run")
            continue
        messages = failures[test]
        print(f"{case}: {'FAILED' if messages else 'passed'}", *messages, sep="\n    ")
        if variant == "prefix":
            as_expected = not messages
        elif messages:
            as_expected = len(messages) == 1 and expectation in messages[0]
        else:
            as_expected = enabled == 1
        if not as_expected:
            problems.append(f"{case}: {len(messages)} failures")
    return problems


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    problems = []
    executables = create_executables()
    with restored_setting() as set_enabled:
        for enabled in 0, 1:
            set_enabled(enabled)
            problems += check_calls(enabled, executables)
            problems += check_test(enabled, *sys.argv[1:])
    for problem in problems:
        print(f"PROBLEM: {problem}")
    print("Not as expected." if problems else "As expected.")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
