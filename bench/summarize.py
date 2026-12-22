"""Prints the medians of the results of bench/run.sh and bench/fetch.py, with the range of the runs."""

import collections
import pathlib
import statistics
import sys

data = collections.defaultdict(list)
for path in pathlib.Path(sys.argv[1]).glob("*/results.tsv"):
    for row in path.read_text().splitlines():
        workload, variant, metric, value = row.split("\t")
        data[workload, metric, variant].append(int(value))

print("| workload | metric | variant | values | median | min to max | change |")
print("|---|---|---|---|---|---|---|")
for workload, metric in sorted({key[:2] for key in data}):
    base = data[workload, metric, "base"]
    for variant in ("base", "digest", "lookups", "both", "extract", "compensate", "extract-compensate"):
        # Every workload is measured with some of the variants.
        if v := data[workload, metric, variant]:
            m = statistics.median(v)
            b = statistics.median(base) if base else 0
            change = f"{(m - b) / b * 100:+.2f}%" if b else "n/a"
            print(f"| {workload} | {metric} | {variant} | {len(v)} | {m:,.0f} | "
                  f"{min(v):,} to {max(v):,} | {change} |")
