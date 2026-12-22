"""Exits 1 unless each named test case ran, and wasn't skipped, in the last run of a target.

    ran.py TESTLOGS_OF_TARGET CASE...
"""

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

ran, skipped = set(), set()
for path in pathlib.Path(sys.argv[1]).rglob("test.xml"):
    for case in ET.parse(path).iter("testcase"):
        name = re.split(r"[\[(]", case.get("name", ""), maxsplit=1)[0].strip()
        # JUnit adds an element to a skipped test, absl sets the status.
        is_skipped = case.find("skipped") is not None or case.get("status") == "notrun"
        (skipped if is_skipped else ran).add(name)
print(f"{len(ran)} cases ran, {len(skipped)} skipped: {' '.join(sorted(skipped))}")
missing = [name for name in sys.argv[2:] if name not in ran]
print(f"PROBLEM: did not run: {' '.join(missing)}" if missing else f"ok: all {len(sys.argv) - 2} ran")
sys.exit(1 if missing else 0)
