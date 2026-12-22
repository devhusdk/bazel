"""Prints the failed test cases of all configurations. Exits 1 unless they are exactly the expected ones.

Usage: failures.py OUTPUT_PATH [EXPECTED_METHOD ...]
"""

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

sys.stdout.reconfigure(encoding="utf-8")
failed = set()
total = 0
for path in pathlib.Path(sys.argv[1]).glob("*/testlogs/**/test.xml"):
    for case in ET.parse(path).iter("testcase"):
        total += 1
        problem = case.find("failure")
        if problem is None:
            problem = case.find("error")
        if problem is not None:
            name = case.get("name")
            print(f"FAILED {case.get('classname')} {name}: {(problem.get('message') or '')[:300]}")
            # A subtest has its parameters after the name of the method.
            failed.add(re.split(r"[\[(]", name)[0].strip())
expected = set(sys.argv[2:])
print(f"{total} test cases, {len(failed)} failing methods: {sorted(failed)}")
if failed != expected:
    print(f"RED: unexpected failures {sorted(failed - expected)}, missing failures {sorted(expected - failed)}")
elif not total:
    print("RED: no test ran")
else:
    print("GREEN: exactly the expected methods failed" if expected else "GREEN: no failures")
sys.exit(0 if total and failed == expected else 1)
