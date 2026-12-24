"""Checks what Bazel does with worker processes that die, stall or write garbage.

Usage: worker_failures.py <dir> <Bazel>
"""

import os
import subprocess
import sys

from worker_timing import write

NO_RESPONSE = "Worker process did not return a WorkResponse"
UNPARSABLE = "Worker process returned an unparseable WorkResponse"
# Far below the 600 seconds for which a stalled worker sleeps.
TIMEOUT = 300
CASES = {
    "dead": NO_RESPONSE,
    "garbage": UNPARSABLE,
    "partial": UNPARSABLE,
    # Its child still has the output open when the worker exits.
    "orphan": NO_RESPONSE,
    # Two actions: a worker stalls in the middle of a response, and the other action fails, so
    # Bazel interrupts the wait for the first one.
    "stalled": "failing on purpose",
}

WORKER = r"""
import os, subprocess, sys, time
mode = sys.stdin.readline().split("mode_")[1].split('"')[0]
if mode == "garbage":
    print("Exception: boom", flush=True)
    time.sleep(600)
elif mode in ("partial", "stalled"):
    print('{"exitCode":0,"output":"hal', end="", flush=True)
    if mode == "stalled":
        open(os.environ["STALLED_FILE"], "w").close()
        time.sleep(600)
elif mode == "orphan":
    subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"], stdin=subprocess.DEVNULL)
"""

# Fails as soon as the worker has written the first part of its response.
FAILING = r"""
import os, sys, time
while not os.path.exists(os.environ["STALLED_FILE"]):
    time.sleep(0.1)
time.sleep(1)
sys.exit("failing on purpose")
"""

DEFS = """\
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    args = ctx.actions.args()
    args.add("mode_" + ctx.label.name)
    args.use_param_file("@%s", use_always = True)
    args.set_param_file_format("multiline")
    ctx.actions.run(
        executable = ctx.executable.worker,
        arguments = [args],
        outputs = [out],
        env = {"STALLED_FILE": ctx.attr.stalled_file},
        mnemonic = "Bad",
        execution_requirements = {"supports-workers": "1", "requires-worker-protocol": "json"},
    )
    outs = [out]
    if ctx.label.name == "stalled":
        failed = ctx.actions.declare_file("failed.out")
        ctx.actions.run(
            executable = ctx.executable.failing,
            outputs = [failed],
            env = {"STALLED_FILE": ctx.attr.stalled_file},
            mnemonic = "Failing",
        )
        outs.append(failed)
    return [DefaultInfo(files = depset(outs))]

bad = rule(
    implementation = _impl,
    attrs = {
        "stalled_file": attr.string(),
        "worker": attr.label(executable = True, cfg = "exec", allow_files = True),
        "failing": attr.label(executable = True, cfg = "exec", allow_files = True),
    },
)
"""


def main():
    root, bazel = os.path.abspath(sys.argv[1]), sys.argv[2]
    package = os.path.join(root, "ws", "bad")
    os.makedirs(package)
    suffix = ".bat" if os.name == "nt" else ".sh"
    for name, text in (("worker", WORKER), ("failing", FAILING)):
        script = os.path.join(root, name + "_main.py")
        write(script, text)
        launcher = os.path.join(package, name + suffix)
        if os.name == "nt":
            write(launcher, '@"%s" "%s"\n' % (sys.executable, script))
        else:
            write(launcher, '#!/bin/sh\nexec "%s" "%s"\n' % (sys.executable, script))
            os.chmod(launcher, 0o755)
    write(os.path.join(root, "ws", "MODULE.bazel"), "")
    write(os.path.join(package, "defs.bzl"), DEFS)
    stalled_file = os.path.join(root, "stalled").replace("\\", "/")
    write(
        os.path.join(package, "BUILD"),
        'load(":defs.bzl", "bad")\n'
        + "".join(
            'bad(name = "%s", stalled_file = "%s", worker = "worker%s", failing = "failing%s")\n'
            % (name, stalled_file, suffix, suffix)
            for name in CASES
        ),
    )

    def run(*args, timeout=None):
        return subprocess.run(
            [bazel, "--ignore_all_rc_files", "--output_base=" + os.path.join(root, "ob"), *args],
            cwd=os.path.join(root, "ws"),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
            timeout=timeout,
        )

    def build(target):
        return run(
            "build",
            "--strategy=Bad=worker",
            "--noworker_sandboxing",
            "--spawn_strategy=local",
            "--noshow_progress",
            "--symlink_prefix=/",
            "--lockfile_mode=off",
            target,
            timeout=TIMEOUT,
        )

    failed = False
    for name, expected in CASES.items():
        try:
            result = build("//bad:" + name)
        except subprocess.TimeoutExpired:
            failed = True
            print("%s: WRONG, the build didn't end within %d seconds" % (name, TIMEOUT), flush=True)
            continue
        ok = result.returncode == 1 and expected in result.stdout
        failed = failed or not ok
        print("%s: %s" % (name, "as expected" if ok else "WRONG\n" + result.stdout), flush=True)
    run("shutdown")
    sys.exit(failed)


if __name__ == "__main__":
    main()
