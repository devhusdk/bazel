"""Compares the failed test cases under bazel-testlogs with the expected failures.

Usage: EXPECTED=... failures.py TESTLOGS_DIR

EXPECTED has one line per test method that has to fail: `Class#method ~ regex`. The regex has to
match the message or stack trace of every failing case of that method, so that a test that fails for
another reason does not count. Exits 1 if another test fails, if an expected one does not, or if no
test ran.
"""

import collections
import os
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

expected = dict(
    re.split(r"\s+~\s+", line.strip(), maxsplit=1)
    for line in os.environ.get("EXPECTED", "").splitlines()
    if line.strip()
)
total = 0
failed = collections.Counter()
wrong = []
for path in sorted(pathlib.Path(sys.argv[1]).rglob("test.xml")):
    for case in ET.parse(path).iter("testcase"):
        total += 1
        problems = case.findall("failure") + case.findall("error")
        if not problems:
            continue
        text = "\n".join(f"{p.get('message') or ''}\n{p.text or ''}" for p in problems)
        class_name = (case.get("classname") or "").split(".")[-1]
        method = class_name + "#" + re.split(r"[\[(]", case.get("name"))[0]
        failed[method] += 1
        print(f"FAILED {class_name}#{case.get('name')}: {' '.join(text.split())[:400]}")
        if method not in expected:
            wrong.append(f"{method} was not expected to fail")
        elif not re.search(expected[method], text):
            wrong.append(f"{method} fails for another reason than /{expected[method]}/")
wrong += [f"{method} did not fail" for method in expected if method not in failed]
if not total:
    wrong.append("no test ran")
print(f"{total} test cases, {sum(failed.values())} failed: {dict(failed)}")
for line in wrong:
    print("WRONG", line)
sys.exit(1 if wrong else 0)
