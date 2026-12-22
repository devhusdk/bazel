#!/usr/bin/env python3
"""native_sources.py COLLAPSED_STACKS TITLE: native memory by the innermost Java class or JVM part."""
import collections, sys

by = collections.Counter()
total = 0
for line in open(sys.argv[1]):
    stack, _, value = line.rpartition(" ")
    frames = stack.split(";")
    value = int(value)
    total += value
    java = next((f for f in reversed(frames) if "/" in f and not f.startswith("[") and ".so" not in f), None)
    native = [f for f in frames if f not in ("malloc", "calloc", "realloc", "free", "posix_memalign", "aligned_alloc")]
    by[(java or "no Java frame: " + ";".join(native[:1] + native[-3:]))[:150]] += value
print(f"\n{sys.argv[2]}: {total / 1048576:.0f} MB\n")
for name, value in by.most_common(25):
    print(f"{value / 1048576:9.1f} MB {100 * value / total:5.1f}% {name}")
