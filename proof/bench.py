"""Measures no-op builds with 1,000 runfiles trees of 20 copied files each.

bench.py WORK_DIR ROUNDS NAME=BAZEL...

0 rounds only try the script with any Bazel: one round, and the trees may have symlinks.
"""
import os
import pathlib
import random
import shutil
import statistics
import subprocess
import sys
import time

RULES = '''
Tools = provider(fields = ["tools"])

def _bin(ctx):
    f = ctx.actions.declare_file(ctx.label.name + ".exe")
    ctx.actions.write(f, "", is_executable = True)
    return [DefaultInfo(executable = f, runfiles = ctx.runfiles(ctx.files.data))]

bin = rule(_bin, executable = True, attrs = {"data": attr.label_list(allow_files = True)})

def _group(ctx):
    return [Tools(tools = [t[DefaultInfo].files_to_run for t in ctx.attr.bins])]

group = rule(_group, attrs = {"bins": attr.label_list()})

def _use(ctx):
    o = ctx.actions.declare_file(ctx.label.name + ".out")
    args = ctx.actions.args()
    args.add(ctx.file.trigger).add(o)
    ctx.actions.run_shell(
        outputs = [o],
        inputs = [ctx.file.trigger],
        tools = [x for t in ctx.attr.tools for x in t[Tools].tools],
        # Only builtins, because the action has no PATH.
        command = 'read -r line < "$1" && echo "$line" > "$2"',
        arguments = [args],
    )
    return [DefaultInfo(files = depset([o]))]

use = rule(_use, attrs = {
    "tools": attr.label_list(providers = [Tools]),
    "trigger": attr.label(allow_single_file = True),
})
'''

EAGER = ["--enable_runfiles", "--build_runfile_links", *(f"//p{i}:all" for i in range(10))]
ON_DEMAND = ["--enable_runfiles", "--nobuild_runfile_links", "//:use"]


def generate(ws):
    rng = random.Random(1)
    ws.mkdir(parents=True)
    (ws / "MODULE.bazel").write_text('module(name = "bench")\n')
    (ws / "r.bzl").write_text(RULES)
    (ws / "BUILD").write_text(
        'load(":r.bzl", "use")\n'
        'use(name = "use", tools = ["//p%d:group" % i for i in range(10)], trigger = "trigger.txt")\n'
    )
    (ws / "trigger.txt").write_text("0\n")
    for p in range(10):
        d = ws / f"p{p}"
        d.mkdir()
        for i in range(20):
            (d / f"f{i}.txt").write_text(rng.randbytes(2048).hex())
        (d / "BUILD").write_text(
            'load("//:r.bzl", "bin", "group")\n'
            'N = ["b%d" % i for i in range(100)]\n'
            '[bin(name = n, data = glob(["f*.txt"])) for n in N]\n'
            'group(name = "group", bins = N, visibility = ["//visibility:public"])\n'
        )


def main():
    work = pathlib.Path(sys.argv[1]).resolve()
    trial = sys.argv[2] == "0"
    rounds = int(sys.argv[2]) or 1
    arms = dict(a.split("=", 1) for a in sys.argv[3:])
    arms = {arm: shutil.which(path) or path for arm, path in arms.items()}
    ws = work / "ws"
    shutil.rmtree(work, ignore_errors=True)
    generate(ws)

    def bazel(arm, *args):
        command = [
            arms[arm], "--nohome_rc", "--nosystem_rc", "--noworkspace_rc",
            f"--output_user_root={work / 'our'}", f"--output_base={work / ('ob-' + arm)}", *args,
        ]
        start = time.monotonic()
        result = subprocess.run(command, cwd=ws, capture_output=True, text=True, errors="replace")
        seconds = time.monotonic() - start
        if result.returncode:
            sys.exit(f"{arm} {args}: exit {result.returncode}\n{result.stderr[-5000:]}")
        return seconds, result.stderr

    times = {}
    actions = {}

    def measure(scenario, arm, args):
        seconds, log = bazel(arm, "build", "--lockfile_mode=off", "--color=no", "--curses=no", *args)
        times.setdefault((scenario, arm), []).append(seconds)
        # The table comes last, so a job that is stopped early still has these.
        print(f"{scenario} | {arm} | {seconds:.2f}", file=sys.stderr, flush=True)
        summary = [line for line in log.splitlines() if "process" in line and "INFO" in line]
        actions[scenario, arm] = summary[-1] if summary else "?"

    for arm in arms:
        measure("first build", arm, EAGER)
        tree = work / f"ob-{arm}/execroot/_main/bazel-out"
        copies = [f for f in tree.glob("*/bin/p0/b0.exe.runfiles/_main/p0/f0.txt")]
        if len(copies) != 1 or (copies[0].is_symlink() and not trial):
            sys.exit(f"{arm}: the runfiles tree has no copies: {copies}")
        bazel(arm, "shutdown")
    for r in range(rounds):
        for arm in list(arms) if r % 2 == 0 else list(arms)[::-1]:
            measure("no-op, new server", arm, EAGER)
            measure("no-op, same server", arm, EAGER)
            (ws / "trigger.txt").write_text(f"{arm} {r}\n")
            measure("on demand, one action with all trees", arm, ON_DEMAND)
            measure("back to eager, nothing changed", arm, EAGER)
            bazel(arm, "shutdown")
    print(f"Seconds, {rounds} rounds, {os.cpu_count()} CPUs\n")
    print("| build | arm | runs | median | min | max | last summary |\n|---|---|---|---|---|---|---|")
    for (scenario, arm), t in sorted(times.items()):
        print(f"| {scenario} | {arm} | {len(t)} | {statistics.median(t):.2f} | {min(t):.2f} | {max(t):.2f} | {actions[scenario, arm]} |")


main()
