"""Runs Bazel, and a nested Bazel under `bazel run`, with BAZEL_SH unset. Checks if the server is restarted.

Usage: nested.py BAZEL OUTPUT_USER_ROOT restart|same

Exits 1 unless the server PIDs and the messages are as expected.
"""

import os
import pathlib
import subprocess
import sys
import tempfile

sys.stdout.reconfigure(encoding="utf-8")
bazel, root, expected = sys.argv[1:]
DEFS = r'''def _nested_impl(ctx):
    script = ctx.actions.declare_file(ctx.label.name + ".bat")
    ctx.actions.write(
        output = script,
        content = "\r\n".join([
            "@echo off",
            "echo BAZEL_SH=%BAZEL_SH%",
            "cd /d \"%BUILD_WORKSPACE_DIRECTORY%\"",
            "\"%OUTER_BAZEL%\" --output_user_root=%OUTER_ROOT% info server_pid",
            "",
        ]),
        is_executable = True,
    )
    return DefaultInfo(executable = script)

nested = rule(
    implementation = _nested_impl,
    executable = True,
)
'''
workspace = pathlib.Path(tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"]))
(workspace / "MODULE.bazel").write_text("")
(workspace / "defs.bzl").write_text(DEFS)
(workspace / "BUILD").write_text('load(":defs.bzl", "nested")\n\nnested(name = "nested")\n')
env = {key: value for key, value in os.environ.items() if key.upper() != "BAZEL_SH"}
env.update(OUTER_BAZEL=bazel, OUTER_ROOT=root)


def run(*args):
    """Runs Bazel and returns the lines of its stdout and its stderr."""
    # Files, because a server that inherited a pipe would keep it open.
    with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
        code = subprocess.run(
            [bazel, f"--output_user_root={root}", *args], cwd=workspace, env=env, stdout=out, stderr=err
        ).returncode
        out.seek(0)
        err.seek(0)
        stdout = out.read().decode("utf-8", "replace")
        stderr = err.read().decode("utf-8", "replace")
    print(f"> bazel {' '.join(args)}\n{stdout}{stderr}", flush=True)
    if code != 0:
        sys.exit(f"exit code {code}")
    return stdout.split("\n"), stderr


def pid(lines):
    return next(line.strip() for line in reversed(lines) if line.strip().isdigit())


print("```")
run("info", "release")
first = pid(run("info", "server_pid")[0])
again = pid(run("info", "server_pid")[0])
nested_out, nested_err = run("run", "//:nested")
nested = pid(nested_out)
last = pid(run("info", "server_pid")[0])
run("shutdown")
message = "startup options are different" in nested_err
print("```")
# Without nesting, the server always stays.
restarted = first == again and nested != again and last != nested and message
same = first == again == nested == last and not message
good = restarted if expected == "restart" else same
print(f"{'GREEN' if good else 'RED'}: server PIDs: first {first}, again {again}, nested {nested}, then {last}; "
      f"message about startup options: {message}; expected: {expected}")
sys.exit(0 if good else 1)
