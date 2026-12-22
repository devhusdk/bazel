"""Prints the medians of the results that bench/run.sh wrote, with the range of the runs."""

import collections
import pathlib
import statistics
import sys

data = collections.defaultdict(list)
for path in pathlib.Path(sys.argv[1]).glob("*/results.tsv"):
    for row in path.read_text().splitlines():
        workload, variant, ms, cpu, nodes, heap = row.split("\t")
        for metric, value in (("load wall time (ms)", int(ms)), ("load CPU time (ms)", int(cpu)),
                              ("Skyframe nodes", int(nodes)), ("live heap (MB)", int(heap) / 1e6)):
            data[workload, metric, variant].append(value)

print("| workload | metric | variant | runs | median | min to max | change |")
print("|---|---|---|---|---|---|---|")
for workload, metric in sorted({key[:2] for key in data}):
    base = statistics.median(data[workload, metric, "base"])
    for variant in ("base", "lookups", "digest"):
        v = data[workload, metric, variant]
        m = statistics.median(v)
        fmt = ".2f" if "MB" in metric else ".0f"
        print(f"| {workload} | {metric} | {variant} | {len(v)} | {m:{fmt}} | "
              f"{min(v):{fmt}} to {max(v):{fmt}} | {(m - base) / base * 100:+.2f}% |")
