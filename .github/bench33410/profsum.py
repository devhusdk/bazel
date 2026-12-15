import gzip, json, sys
d = json.load(gzip.open(sys.argv[1]))
ev = d["traceEvents"] if isinstance(d, dict) else d
tot = n = 0; wall = 0
for e in ev:
    if e.get("name") == "MerkleTreeComputer.buildForSpawn" and "dur" in e:
        tot += e["dur"]; n += 1
for e in ev:
    if e.get("ph") == "X" and "dur" in e and e.get("cat") == "build phase marker":
        pass
print(f"{tot/1000:.1f} {n}")
