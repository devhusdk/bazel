"""Prints the failed test cases under bazel-testlogs. Exits 1 unless they are exactly the expected ones.

Usage: failures.py TESTLOGS_DIR [EXPECTED_METHOD | EXPECTED_METHOD=MESSAGE ...]

With messages, each failure of the method must contain one of them and each of them must occur.
"""

import collections
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

sys.stdout.reconfigure(encoding="utf-8")
failed = collections.defaultdict(list)
passed = 0
skipped = 0
for path in pathlib.Path(sys.argv[1]).rglob("test.xml"):
    for case in ET.parse(path).iter("testcase"):
        name = case.get("name")
        # A subtest has its parameters after the name of the method.
        method = re.split(r"[\[(]", name)[0].strip()
        problem = case.find("failure")
        if problem is None:
            problem = case.find("error")
        if problem is not None:
            message = problem.get("message") or ""
            print(f"FAILED {case.get('classname')} {name}: {message[:300]}")
            failed[method].append(message)
        elif case.find("skipped") is not None:
            skipped += 1
        else:
            passed += 1
expected = collections.defaultdict(list)
for arg in sys.argv[2:]:
    method, _, message = arg.partition("=")
    expected[method] += [message] if message else []
print(
    f"{passed} test cases passed, {skipped} skipped, failing methods: {sorted(failed)},"
    f" expected: {sorted(expected)}"
)
ok = passed > 0 and failed.keys() == expected.keys()
for method, messages in expected.items():
    if messages and not (
        all(any(m in actual for m in messages) for actual in failed[method])
        and all(any(m in actual for actual in failed[method]) for m in messages)
    ):
        print(f"{method} didn't fail with exactly these messages: {messages}")
        ok = False
sys.exit(0 if ok else 1)
