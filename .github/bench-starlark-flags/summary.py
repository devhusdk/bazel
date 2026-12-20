import gzip, json, os, statistics, sys

out = sys.argv[1]
wall = {}
for line in open(os.path.join(out, "wall.txt")):
    v, mode, i, ms = line.split()
    wall[(v, mode, i)] = int(ms)


def parse_ms(path):
    with gzip.open(path, "rt") as f:
        events = json.load(f)
    events = events["traceEvents"] if isinstance(events, dict) else events
    return sum(
        e.get("dur", 0) for e in events if e.get("name") == "parse starlark options"
    ) / 1000


rows = {}
for (v, mode, i), ms in sorted(wall.items()):
    p = parse_ms(os.path.join(out, f"{v}-{mode}-{i}.json.gz"))
    rows.setdefault((v, mode), []).append((ms, p))
for mode in ("cold", "warm"):
    for v in ("A", "B", "C"):
        r = rows.get((v, mode), [])
        if not r:
            continue
        print(
            f"{mode} {v}: wall ms {[x[0] for x in r]} median {statistics.median(x[0] for x in r):.0f};"
            f" parse starlark options ms {[round(x[1]) for x in r]} median {statistics.median(x[1] for x in r):.0f}"
        )
