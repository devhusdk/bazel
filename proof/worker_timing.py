"""Times builds of 1,000 short worker actions with two Bazel binaries, in turns.

Usage: worker_timing.py <dir> <Bazel without the change> <Bazel with the change>
"""

import os
import re
import statistics
import subprocess
import sys
import time

ACTIONS = 1000
RUNS = 7
TARGETS = {
    "about 0.1 ms": ("none", ["0"]),
    "1 to 8 ms": ("short", ["1", "2", "3", "5", "8"]),
    "12 to 50 ms": ("long", ["12", "17", "25", "33", "50"]),
}

WORKER = """\
import json, sys, time
for line in sys.stdin:
    ms, out = json.loads(line)["arguments"]
    if ms != "0":
        time.sleep(float(ms) / 1000)
    with open(out, "w") as f:
        f.write("x")
    print('{"exitCode":0,"output":""}', flush=True)
"""

DEFS = """\
def _impl(ctx):
    outs = []
    for i in range(%d):
        out = ctx.actions.declare_file("%%s_%%d" %% (ctx.label.name, i))
        args = ctx.actions.args()
        args.add(ctx.attr.ms[i %% len(ctx.attr.ms)])
        args.add(out)
        args.use_param_file("@%%s", use_always = True)
        args.set_param_file_format("multiline")
        ctx.actions.run(
            executable = ctx.executable.worker,
            arguments = [args],
            inputs = [ctx.file.seed],
            outputs = [out],
            mnemonic = "Short",
            execution_requirements = {"supports-workers": "1", "requires-worker-protocol": "json"},
        )
        outs.append(out)
    return [DefaultInfo(files = depset(outs))]

many = rule(
    implementation = _impl,
    attrs = {
        "ms": attr.string_list(),
        "seed": attr.label(allow_single_file = True, default = ":seed.txt"),
        "worker": attr.label(executable = True, cfg = "exec", allow_files = True),
    },
)
""" % ACTIONS


def write(path, text):
    with open(path, "w", newline="\n") as f:
        f.write(text)


def main():
    root = os.path.abspath(sys.argv[1])
    binaries = {"before": sys.argv[2], "after": sys.argv[3]}
    package = os.path.join(root, "ws", "timing")
    os.makedirs(package)
    script = os.path.join(root, "worker_main.py")
    write(script, WORKER)
    if os.name == "nt":
        worker = "worker.bat"
        write(os.path.join(package, worker), '@"%s" "%s"\n' % (sys.executable, script))
    else:
        worker = "worker.sh"
        path = os.path.join(package, worker)
        write(path, '#!/bin/sh\nexec "%s" "%s"\n' % (sys.executable, script))
        os.chmod(path, 0o755)
    write(os.path.join(root, "ws", "MODULE.bazel"), "")
    write(os.path.join(package, "defs.bzl"), DEFS)
    write(
        os.path.join(package, "BUILD"),
        'load(":defs.bzl", "many")\n'
        + "".join(
            'many(name = "%s", ms = %s, worker = "%s")\n' % (name, str(ms).replace("'", '"'), worker)
            for name, ms in TARGETS.values()
        ),
    )

    def bazel(which, *args):
        startup = ["--ignore_all_rc_files", "--output_base=" + os.path.join(root, which)]
        return subprocess.run(
            [binaries[which], *startup, *args],
            cwd=os.path.join(root, "ws"),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
        )

    seed = 0

    def build(which, name):
        # A new seed makes all actions run again, in workers that already run.
        nonlocal seed
        seed += 1
        write(os.path.join(package, "seed.txt"), str(seed))
        start = time.perf_counter()
        result = bazel(
            which,
            "build",
            "--strategy=Short=worker",
            "--noworker_sandboxing",
            "--worker_max_instances=4",
            "--jobs=4",
            "--noshow_progress",
            "--symlink_prefix=/",
            "--lockfile_mode=off",
            "//timing:" + name,
        )
        elapsed = time.perf_counter() - start
        if result.returncode != 0 or not re.search(r"\b%d worker\b" % ACTIONS, result.stdout):
            sys.exit("%s %s: exit code %d\n%s" % (which, name, result.returncode, result.stdout))
        return elapsed

    rows = []
    try:
        for label, (name, _) in TARGETS.items():
            times = {which: [] for which in binaries}
            for which in binaries:
                build(which, name)  # Starts the server and the workers, not counted.
            for run in range(RUNS):
                order = list(binaries) if run % 2 == 0 else list(reversed(binaries))
                for which in order:
                    times[which].append(build(which, name))
            rows.append((label, times))
    finally:
        for which in binaries:
            bazel(which, "shutdown")

    print("| Time per action | Bazel | Median | All runs in seconds |")
    print("| --- | --- | --- | --- |")
    for label, times in rows:
        for which, values in times.items():
            runs = " ".join("%.2f" % v for v in values)
            print("| %s | %s | %.2f | %s |" % (label, which, statistics.median(values), runs))


if __name__ == "__main__":
    main()
