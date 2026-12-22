"""Prints the failed test cases under bazel-testlogs. Exits 1 unless they are exactly the expected ones.

Usage: failures.py TESTLOGS_DIR [EXPECTED_METHOD ...]
"""

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

failed = set()
total = 0
for path in pathlib.Path(sys.argv[1]).rglob("test.xml"):
    for case in ET.parse(path).iter("testcase"):
        total += 1
        problem = case.find("failure")
        if problem is None:
            problem = case.find("error")
        if problem is not None:
            name = case.get("name")
            print(f"FAILED {case.get('classname')} {name}: {(problem.get('message') or '')[:300]}")
            failed.add(re.split(r"[\[(]", name)[0])
expected = set(sys.argv[2:])
print(f"{total} test cases, failing methods: {sorted(failed)}, expected: {sorted(expected)}")
sys.exit(0 if total and failed == expected else 1)
