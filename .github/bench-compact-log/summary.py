"""Summarizes wall time and logSpawn spans per variant."""
import collections
import gzip
import json
import os
import statistics
import sys

out = sys.argv[1]
walls = collections.defaultdict(list)
with open(os.path.join(out, "wall.txt")) as f:
    for line in f:
        v, _, ms = line.split()
        walls[v].append(int(ms) / 1000)

for v in sorted(walls):
    total, maxes, counts, p50s, p90s = [], [], [], [], []
    i = 1
    while os.path.exists(os.path.join(out, "%s-%d.json.gz" % (v, i))):
        with gzip.open(os.path.join(out, "%s-%d.json.gz" % (v, i)), "rt") as f:
            events = json.load(f)
        events = events["traceEvents"] if isinstance(events, dict) else events
        durs = sorted(e["dur"] / 1e6 for e in events if e.get("name") == "logSpawn" and "dur" in e)
        total.append(sum(durs))
        maxes.append(durs[-1] if durs else 0)
        p50s.append(durs[len(durs) // 2] if durs else 0)
        p90s.append(durs[int(len(durs) * 0.9)] if durs else 0)
        counts.append(len(durs))
        i += 1
    print(
        "%s: wall median %.1f s %s | logSpawn spans >= 10 ms: count median %d, total median %.1f s,"
        " p50 median %.2f s, p90 median %.2f s, max median %.2f s"
        % (
            v,
            statistics.median(walls[v]),
            [round(w, 1) for w in walls[v]],
            statistics.median(counts) if counts else 0,
            statistics.median(total) if total else 0,
            statistics.median(p50s) if p50s else 0,
            statistics.median(p90s) if p90s else 0,
            statistics.median(maxes) if maxes else 0,
        )
    )
