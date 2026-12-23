#!/usr/bin/env python3
"""Time of all tests, half of them without coverage: two commands before, one command after.

    coverage_tag.py BEFORE AFTER shared|separate cold|warm WORK RESULTS

Each of the PACKAGES packages has a C++ library, a cc_test of it and an sh_test tagged no-coverage.
shared: the sh_test runs a binary that links the library, so two commands compile the library twice.
separate: the sh_test needs nothing that is compiled, so only the second analysis can be saved.
cold: no cache of actions. warm: every action and test result is in a disk cache.

before: "bazel coverage" without the tagged tests, then "bazel test" of only those, in one server.
after: "bazel coverage" of all of them. Each run has a new server and a new output base; external
repositories stay cached. The time starts when the server runs.
"""
import json, os, re, sys, time
from pathlib import Path
from common import *

before, after, variant, cache = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), sys.argv[3], sys.argv[4]
work, results = Path(sys.argv[5]).resolve(), Path(sys.argv[6]).resolve()
rounds, budget = int(os.environ.get("ROUNDS", 7)), float(os.environ.get("BUDGET_MIN", 240)) * 60
packages = int(os.environ["PACKAGES"])
ws, root, base = work / "ws", work / "root", work / "base"

MODULE = '''
bazel_dep(name = "rules_cc", version = "0.2.31")
bazel_dep(name = "rules_shell", version = "0.8.0")
'''
BUILD = '''
load("@rules_cc//cc:cc_library.bzl", "cc_library")
load("@rules_cc//cc:cc_test.bzl", "cc_test")
load("@rules_shell//shell:sh_test.bzl", "sh_test")

package(default_visibility = ["//visibility:public"])

cc_library(name = "lib", srcs = ["lib.cc"], hdrs = ["lib.h"], deps = %s)

cc_test(name = "unit_test", srcs = ["unit_test.cc"], deps = [":lib"])
'''
SHARED = '''
load("@rules_cc//cc:cc_binary.bzl", "cc_binary")

cc_binary(name = "tool", srcs = ["tool.cc"], deps = [":lib"])

sh_test(
    name = "tagged_test",
    srcs = ["tagged_test.sh"],
    args = ["$(rootpath :tool)"],
    data = [":tool"],
    tags = ["no-coverage"],
)
'''
SEPARATE = '''
sh_test(name = "tagged_test", srcs = ["tagged_test.sh"], tags = ["no-coverage"])
'''


def generate():
    remove(ws)
    ws.mkdir(parents=True)
    (ws / "MODULE.bazel").write_text(MODULE)
    (ws / "BUILD").write_text("")
    for i in range(packages):
        # In groups of 20 packages, so that the depth doesn't grow with their number.
        deps = [i - d for d in (1, 7) if i % 20 >= d]
        d = ws / f"p{i}"
        d.mkdir()
        (d / "BUILD").write_text(BUILD % json.dumps([f"//p{x}:lib" for x in deps])
                                 + (SHARED if variant == "shared" else SEPARATE))
        (d / "lib.h").write_text(f"#pragma once\n#include <string>\nstd::string f{i}(int n);\n")
        (d / "lib.cc").write_text(
            f'#include "p{i}/lib.h"\n#include <algorithm>\n#include <map>\n#include <sstream>\n#include <vector>\n'
            + "".join(f'#include "p{x}/lib.h"\n' for x in deps)
            + f"std::string f{i}(int n) {{\n  std::map<int, std::string> m;\n  std::vector<int> v;\n"
            "  for (int k = 0; k < n; ++k) { v.push_back(n - k); m[k] = std::to_string(k); }\n"
            "  std::sort(v.begin(), v.end());\n  std::ostringstream out;\n"
            f"  for (int k : v) out << m[k - 1] << {i};\n"
            + "".join(f"  if (n < 0) out << f{x}(n);\n" for x in deps) + "  return out.str();\n}\n")
        for name in ("unit_test", "tool"):
            (d / f"{name}.cc").write_text(f'#include "p{i}/lib.h"\nint main() {{ return f{i}(3).empty(); }}\n')
        script = d / "tagged_test.sh"
        script.write_text('#!/bin/sh\n[ -z "$1" ] || "./$1"\n')
        script.chmod(0o755)


FLAGS = ["--build_tests_only", "--color=no", "--curses=no", "--keep_going", "--test_output=errors"]
COVERAGE = ["coverage", "--combined_report=lcov", "--instrumentation_filter=^//"]
ARMS = {
    "before": (before, [[*COVERAGE, "--test_tag_filters=-no-coverage"], ["test", "--test_tag_filters=no-coverage"]]),
    "after": (after, [COVERAGE]),
}


def one(arm):
    binary, commands = ARMS[arm]
    remove(base)
    s = Server(binary, ws, root, base)
    disk = f"--disk_cache={work / ('disk-' + arm)}" if cache == "warm" else "--disk_cache="
    r = dict(arm=arm, command_s=[], processes=[], tests=0, cpus=os.cpu_count())
    for command in commands:
        r["command_s"].append(s.timed(*command, *FLAGS, disk, "//..."))
        output = s.last.stdout + s.last.stderr
        r["processes"].append(re.search(r"\d+ process(?:es)?: .*", output)[0])
        summary = re.search(r"Executed \d+ out of (\d+) tests?: (\d+) tests? pass", output)
        if not summary or summary[1] != summary[2]:
            raise RuntimeError(f"{command}: not all tests passed:\n{output[-6000:]}")
        r["tests"] += int(summary[1])
    if r["tests"] != 2 * packages:
        raise RuntimeError(f"{arm}: {r['tests']} tests ran, not {2 * packages}")
    # Untagged tests must have coverage, tagged ones must not. "bazel-testlogs" is that of the last
    # command, so look below bazel-out.
    out = Path(s.run("info", "output_path").stdout.strip())
    counts = {name: len([p for p in out.glob(f"*/testlogs/p*/{name}/coverage.dat") if "SF:p" in p.read_text()])
              for name in ("unit_test", "tagged_test")}
    if counts != {"unit_test": packages, "tagged_test": 0}:
        raise RuntimeError(f"{arm}: coverage files: {counts}")
    if "SF:p0/lib.cc" not in (out / "_coverage/_coverage_report.dat").read_text():
        raise RuntimeError(f"{arm}: no combined report")
    s.close()
    return r


generate()
results.mkdir(parents=True, exist_ok=True)
for arm in ARMS:
    r = one(arm)
    print("fill", arm, [round(x, 1) for x in r["command_s"]], r["processes"], flush=True)
runs, start, names = [], time.monotonic(), list(ARMS)
for n in range(rounds):
    round_start = time.monotonic()
    result = {}
    for arm in names[n % 2:] + names[:n % 2]:
        r = result[arm] = one(arm)
        print(n, arm, [round(x, 1) for x in r["command_s"]], r["processes"], flush=True)
    runs.append(result)
    (results / "rounds.json").write_text(json.dumps(runs, indent=1))
    now = time.monotonic()
    if now - start + 1.2 * (now - round_start) > budget:
        print("no time for more rounds")
        break

total = lambda r: sum(r["command_s"])
lines = [f"\n**no-coverage tag, {variant}, {cache}, {os.uname().machine}**: {packages} packages, {2 * packages} tests, "
         f"{os.cpu_count()} CPUs, {len(runs)} rounds, medians with the range\n",
         "| | total s | `coverage` s | `test` s | processes |", "|---|---|---|---|---|"]
for arm in ARMS:
    a = [r[arm] for r in runs]
    second = spread([r["command_s"][1] for r in a], 1) if len(a[0]["command_s"]) > 1 else ""
    lines.append(f"| {arm} | {spread([total(r) for r in a], 1)} | {spread([r['command_s'][0] for r in a], 1)} | {second} | "
                 + "; ".join(a[-1]["processes"]) + " |")
lines.append("\nSaved in the same round: "
             + spread([total(r["before"]) - total(r["after"]) for r in runs], 1) + " s, "
             + spread([100 * (1 - total(r["after"]) / total(r["before"])) for r in runs], 1) + " %")
(results / "report.md").write_text("\n".join(lines) + "\n")
print("\n".join(lines))
