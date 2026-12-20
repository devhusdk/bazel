import os, statistics, sys

rows = {}
for line in open(os.path.join(sys.argv[1], "wall.txt")):
    v, delay, i, ms = line.split()
    rows.setdefault((int(delay), v), []).append(int(ms))
for (delay, v), ms in sorted(rows.items()):
    print(f"delay {delay} ms {v}: wall ms {ms} median {statistics.median(ms):.0f}")
