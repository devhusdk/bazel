"""Compares the test results of a step with expected.py.

Exits 1 unless each target of the step has results, each named test ran, and exactly the expected tests failed,
with the expected messages.

Usage: failures.py TESTLOGS_DIR STEP
"""

import pathlib
import sys
import xml.etree.ElementTree as ET


def read_results(path):
    """Returns the messages of the failures of each test case in a test.xml, and the skipped test cases."""
    # The message of a failed C++ expectation can have bytes that aren't UTF-8.
    root = ET.fromstring(path.read_bytes().decode("utf-8", "replace"))
    failures = {}
    skipped = set()
    for case in root.iter("testcase"):
        # Python's class name has the module in front.
        name = f"{(case.get('classname') or '').rpartition('.')[2]}.{case.get('name')}"
        messages = [child.get("message") or "" for child in case if child.tag in ("failure", "error")]
        failures.setdefault(name, []).extend(messages)
        if case.get("status") == "notrun" or case.find("skipped") is not None:
            skipped.add(name)
    return failures, skipped


def check_target(target, paths, step):
    """Prints the failures of a target and returns what isn't as expected."""
    if not paths:
        return [f"{target} has no test.xml"]
    failures = {}
    skipped = set()
    for path in paths:
        shard_failures, shard_skipped = read_results(path)
        failures.update(shard_failures)
        skipped |= shard_skipped
    print(f"{target}: {len(failures)} test cases")
    problems = [f"{name} was skipped" for name in sorted(skipped)]
    problems += [f"{name} didn't run" for name in [*step["run"], *step["failed"]] if name not in failures]
    for name, messages in failures.items():
        for message in messages:
            print(f"FAILED {name}: {message[:300]}")
        parts = step["failed"].get(name, [])
        if len(messages) != len(parts) or any(part not in message for part, message in zip(parts, messages)):
            problems.append(f"{name} has {len(messages)} failures, expected are {parts}")
    return problems


def main():
    import expected

    sys.stdout.reconfigure(encoding="utf-8")
    testlogs = pathlib.Path(sys.argv[1])
    step = expected.STEPS[sys.argv[2]]
    problems = []
    others = set(testlogs.rglob("test.xml"))
    for target, target_step in step.items():
        paths = sorted((testlogs / target.removeprefix("//").replace(":", "/")).rglob("test.xml"))
        problems += check_target(target, paths, target_step)
        others -= set(paths)
    problems += [f"{path} is from a target that expected.py doesn't have" for path in sorted(others)]
    for problem in problems:
        print(f"PROBLEM: {problem}")
    print("Not as expected." if problems else "As expected.")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
