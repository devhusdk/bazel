#!/usr/bin/env python3
"""Turn the result of one `bazel test` into a verdict: GREEN (exit 0) or RED (exit 1).

    bazel-verdict.py EVENTS EXIT_CODE TARGET... [--must-fail TARGET CASE...]... [--because REGEX]

For proof workflows, in place of accepting Bazel's exit code 3 and reading the test.xml files: a
target that timed out, crashed or wasn't built has no failed case there, so nobody notices it.
Copy this file next to the workflow. A step without `| tee`, which would hide the exit code:

    targets=(//a:one_test //a:two_test)
    code=0
    bazel test --keep_going --build_event_json_file="$RUNNER_TEMP/events.json" \\
      "${targets[@]}" || code=$?
    python3 proof/bazel-verdict.py "$RUNNER_TEMP/events.json" "$code" "${targets[@]}" \\
      --must-fail //a:two_test TwoTest#namedCase

GREEN needs all of this:
  - Every target is reported as PASSED. FLAKY is RED. Name each test on its own: Bazel reports
    nothing for a pattern or a test_suite, so those are RED.
  - Every --must-fail target is FAILED, and in each run exactly the named cases failed. A shard
    that timed out or has no readable test.xml is RED.
  - With --because, the message of each named case matches REGEX.
  - No other test that Bazel reports is anything but PASSED.
  - Bazel's exit code is 0, or 3 with --must-fail, and the events are complete and have the same
    code, so they aren't from an earlier command.

A CASE is Class#method without package and parameters, or only the name if test.xml has no class,
as for shell tests. The report has the message of each failure: read whether it is the right one.
It also goes to the step summary.
"""
import argparse
import json
import os
import pathlib
import re
import sys
import urllib.parse
import urllib.request
import xml.etree.ElementTree


def label(text):
    text = re.sub(r"^@@?//", "//", text)
    return text if ":" in text else f"{text}:{text.rsplit('/', 1)[-1]}"


class Events:
    """What a build event file says about the tests."""

    def __init__(self, path):
        self.complete = False
        self.exit_code = None
        self.statuses = {}  # label -> the status of the target, one per configuration
        self.results = {}  # label -> (run, result) of each shard and attempt
        with open(path, encoding="utf-8") as lines:
            for line in lines:
                self.add(json.loads(line))

    def add(self, event):
        # An event that Bazel announced but could not deliver has "aborted" in place of its content.
        # Fields with the default value are left out, such as the exit code 0.
        event_id = event.get("id", {})
        if event.get("lastMessage"):
            self.complete = True
        if "buildFinished" in event_id and "finished" in event:
            self.exit_code = event["finished"]["exitCode"].get("code", 0)
        elif "testSummary" in event_id:
            status = event.get("testSummary", {}).get("overallStatus", "NO_STATUS")
            self.statuses.setdefault(label(event_id["testSummary"]["label"]), []).append(status)
        elif "testResult" in event_id:
            key = event_id["testResult"]
            result = (key.get("run", 1), event.get("testResult", {}))
            self.results.setdefault(label(key["label"]), []).append(result)


def failed_cases(result):
    """Returns the failed cases in the test.xml of a result, with their messages."""
    uri = next(file["uri"] for file in result["testActionOutput"] if file["name"] == "test.xml")
    path = urllib.request.url2pathname(urllib.parse.urlparse(uri).path)
    cases = {}
    # Not only the testcase elements: a suite can fail outside of its cases.
    for element in xml.etree.ElementTree.parse(path).iter():
        failures = [child for child in element if child.tag in ("failure", "error")]
        if failures:
            class_name = element.get("classname", "").rsplit(".", 1)[-1]
            method = re.split(r"[\[(]", element.get("name", ""), maxsplit=1)[0].strip()
            texts = [text for failure in failures for text in (failure.get("message"), failure.text)]
            message = " ".join(" ".join(filter(None, texts)).split())
            cases[f"{class_name}#{method}" if class_name else method] = message
    return cases


def failures_by_run(results):
    """Returns the failed cases of each run, and which results don't tell them."""
    runs, unclear = {}, []
    for run, result in results:
        cases = runs.setdefault(run, {})
        status = result.get("status", "NO_STATUS")
        if status == "PASSED":
            continue
        try:
            found = failed_cases(result)
        except (KeyError, StopIteration, OSError, xml.etree.ElementTree.ParseError) as error:
            found = {}
            unclear.append(f"run {run}: {status} without a readable test.xml: {error!r}")
        else:
            if status != "FAILED":
                unclear.append(f"run {run}: a shard is {status}")
            elif not found:
                unclear.append(f"run {run}: FAILED, but no case in its test.xml did")
        cases.update(found)
    return runs, unclear


def judge(events, exit_code, targets, must_fail, because):
    """Returns what is as expected and what is not, as lines of text."""
    good, bad = [], []
    if not events.complete:
        bad.append("the events are incomplete")
    expected_code = 3 if must_fail else 0
    if not exit_code == events.exit_code == expected_code:
        bad.append(f"exit code {exit_code}, in the events {events.exit_code}, expected {expected_code}")

    for target in sorted({*targets, *must_fail, *events.statuses, *events.results}):
        statuses = events.statuses.get(target, ["NOT REPORTED: not built, skipped or not a test"])
        named = must_fail.get(target, set())
        expected_status = "FAILED" if named else "PASSED"
        lines = good if all(status == expected_status for status in statuses) else bad
        lines.append(f"{target}: {', '.join(statuses)}" + (", which it must" if named and lines is good else ""))

        runs, unclear = failures_by_run(events.results.get(target, []))
        if named or lines is bad:
            bad += [f"{target}: {line}" for line in unclear]
        for run, cases in sorted(runs.items()):
            where = f"{target}: run {run}: "
            bad += [f"{where}{case} did not fail" for case in sorted(named - cases.keys())]
            for case, message in sorted(cases.items()):
                if case in named:
                    # A message can have the whole output of Bazel, so show the part that matters.
                    reason = re.search(because, message)
                    if reason:
                        start = max(0, reason.start() - 200)
                        good.append(f"{where}{case} failed, which it must: {message[start:reason.end() + 100]}")
                    else:
                        bad.append(f"{where}{case} failed for another reason: {message[-600:]}")
                elif named or lines is bad:
                    bad.append(f"{where}{case} failed: {message[:300]}")
    return good, bad


def main(args):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("events", type=pathlib.Path)
    parser.add_argument("exit_code", type=int)
    parser.add_argument("targets", nargs="+", metavar="target", type=label)
    parser.add_argument("--must-fail", nargs="+", action="append", default=[], metavar=("TARGET", "CASE"))
    parser.add_argument("--because", default="", metavar="REGEX")
    options = parser.parse_args(args)
    must_fail = {}
    for target, *cases in options.must_fail:
        if not cases:
            parser.error(f"--must-fail {target} names no case")
        must_fail.setdefault(label(target), set()).update(cases)

    try:
        events = Events(options.events)
    except (OSError, ValueError, KeyError) as error:
        good, bad = [], [f"can't read the events: {error!r}"]
    else:
        good, bad = judge(events, options.exit_code, options.targets, must_fail, options.because)
    lines = [f"ok: {line}" for line in good] + [f"PROBLEM: {line}" for line in bad]
    lines.append(f"{'RED' if bad else 'GREEN'}: {len(options.targets)} targets, {len(bad)} problems")
    report = "\n".join(lines) + "\n"

    # The console of a Windows runner can't show every character of a message.
    sys.stdout.reconfigure(errors="backslashreplace")
    print(report, end="")
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as file:
            # Indented, so that Markdown leaves the messages alone.
            file.write("\n" + "".join(f"    {line}\n" for line in lines) + "\n")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
