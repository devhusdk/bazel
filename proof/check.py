"""Checks that the named tests ran, and that either none or exactly these tests failed.

Usage: check.py TESTLOGS_DIR TARGET passed|failed CLASS.TEST...
"""

import os
import pathlib
import sys
import xml.etree.ElementTree as ET

testlogs, target, expected, *names = sys.argv[1:]
paths = sorted((pathlib.Path(testlogs) / target.removeprefix("//").replace(":", "/")).rglob("test.xml"))
ran = set()
failed = {}
for path in paths:
    # The message of a failed C++ expectation can have bytes that aren't UTF-8.
    for case in ET.fromstring(path.read_bytes().decode("utf-8", "replace")).iter("testcase"):
        if case.get("status") == "notrun" or case.find("skipped") is not None:
            continue
        name = f"{(case.get('classname') or '').rpartition('.')[2]}.{case.get('name')}"
        ran.add(name)
        messages = [child.get("message") or "" for child in case if child.tag in ("failure", "error")]
        if messages:
            failed[name] = messages

lines = [f"### {'With' if expected == 'passed' else 'Without'} the fix: {target}", "", f"{len(ran)} tests ran."]
lines += [f"- FAILED {name}: `{message[:300]!r}`" for name, messages in failed.items() for message in messages]
good = set(names) <= ran and set(failed) == (set(names) if expected == "failed" else set())
lines.append("As expected." if good else f"NOT as expected: these should have {expected}: {', '.join(names)}")
text = "\n".join(lines) + "\n"
sys.stdout.reconfigure(encoding="utf-8")
print(text)
with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
    summary.write(text)
sys.exit(0 if good else 1)
