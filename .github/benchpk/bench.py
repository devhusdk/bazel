"""Paired A/B of `bazel build --nobuild` analysis time for two Bazel binaries.

Each run starts a fresh server, runs one warm-up analysis and then a measured
analysis with a new --define, which drops the analysis cache but keeps the
loaded packages. Pairs alternate order (AB, BA, ...) after one discarded pair.
"""
import json
import os
import statistics
import subprocess
import sys
import time

binaries = {"before": sys.argv[1], "after": sys.argv[2]}
pairs, workspace, out = int(sys.argv[3]), sys.argv[4], sys.argv[5]
os.makedirs(out, exist_ok=True)
tick = os.sysconf("SC_CLK_TCK")


def bazel(name, *args):
    cmd = [binaries[name], "--nosystem_rc", "--nohome_rc", "--host_jvm_args=-Xmx8g",
           f"--output_user_root={out}/root-{name}", *args]
    r = subprocess.run(cmd, cwd=workspace, capture_output=True, text=True)
    if r.returncode:
        sys.exit(f"{cmd} exited {r.returncode}\n{r.stderr}")
    return r.stdout


def cpu_seconds(pid):
    with open(f"/proc/{pid}/stat") as f:
        fields = f.read().rsplit(")", 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / tick


def analysis_seconds(profile):
    with open(profile) as f:
        data = json.load(f)
    events = data["traceEvents"] if isinstance(data, dict) else data
    markers = sorted((e["ts"], e["name"]) for e in events if e.get("cat") == "build phase marker")
    for (ts, name), (next_ts, _) in zip(markers, markers[1:]):
        if name == "Load and analyze dependencies":
            return (next_ts - ts) / 1e6
    raise ValueError("no analysis phase in " + profile)


def run(name, n):
    bazel(name, "shutdown")
    bazel(name, "build", "--nobuild", "--define=bench=warmup", "//...")
    pid = int(bazel(name, "info", "server_pid").strip())
    profile = f"{out}/{name}-{n}.json"
    cpu = cpu_seconds(pid)
    start = time.monotonic()
    bazel(name, "build", "--nobuild", f"--define=bench={n}", f"--profile={profile}", "//...")
    wall = time.monotonic() - start
    result = {"name": name, "run": n, "wall": wall, "server_cpu": cpu_seconds(pid) - cpu,
              "analysis": analysis_seconds(profile)}
    os.remove(profile)
    print(json.dumps(result), flush=True)
    return result


results = []
for n in range(pairs + 1):
    order = ["before", "after"] if n % 2 == 0 else ["after", "before"]
    pair = {r["name"]: r for r in (run(name, n) for name in order)}
    if n:
        results.append(pair)
for name in ("before", "after"):
    bazel(name, "shutdown")

lines = ["| metric | before (median) | after (median) | median paired diff | faster in |",
         "|---|---|---|---|---|"]
for metric in ("analysis", "wall", "server_cpu"):
    before = [p["before"][metric] for p in results]
    after = [p["after"][metric] for p in results]
    diffs = [a - b for a, b in zip(after, before)]
    mb, md = statistics.median(before), statistics.median(diffs)
    lines.append(f"| {metric} | {mb:.2f} s | {statistics.median(after):.2f} s | "
                 f"{md:+.2f} s ({100 * md / mb:+.1f}%) | {sum(d < 0 for d in diffs)} of {len(diffs)} |")
with open(f"{out}/summary.md", "w") as f:
    f.write("\n".join(lines) + "\n")
with open(f"{out}/pairs.json", "w") as f:
    json.dump(results, f, indent=1)
print("\n".join(lines))
