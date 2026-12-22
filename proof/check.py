"""Tests the Bazel checkout in the current directory. Fails unless exactly the given test methods fail.

Usage: check.py [--expect CLASS#METHOD ... --because TEXT] [--only CLASS.METHOD ...] [--runs N] TITLE TARGET ...

A TARGET is a key of TARGETS. Prints GREEN or RED with the reasons, also to the step summary. A target that
is flaky, times out or isn't built is RED, and so is a test in MUST_RUN that was skipped or doesn't exist.
With --because, each failure in each run has to have that text in its message.
"""

import argparse
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import urllib.parse
import urllib.request
import xml.etree.ElementTree

# Short names, because the shell on Windows rewrites arguments that start with a slash.
TARGETS = {
    "process": "//src/test/native/windows:process_test",
    "java": "//src/test/java/com/google/devtools/build/lib/windows:windows-tests",
}


def _methods(class_name, methods):
    return [f"{class_name}#{method}" for method in methods.split()]


# Tests that have to run whenever their target does. With --only it is just the selected ones.
MUST_RUN = {
    "process": _methods(
        "ProcessTest", "WindowsEscapeArgTest BatchFileWithLongPathExecutes TerminateDuringWaitFor"
    ),
    "java": [
        *_methods(
            "WindowsProcessesTest",
            """
            testDoesNotQuoteSimpleArg
            testQuotesEmptyArg
            testQuotesArgWithSpace
            testDoesNotQuoteArgWithBackslash
            testDoesNotQuoteArgWithSingleQuote
            testQuotesArgWithDoubleQuote
            testOneShot
            testChunks
            testExitCode
            testPartialRead
            testAvailable_givesBytesFromLiveProcess
            testAvailable_doesNotFailOnDeadProcess
            testArrayOutOfBounds
            testOffsetedOps
            testParallelStdoutAndStderr
            testExecutableNotFound
            testExecutableWithExtendedLengthPath
            testReadingAndWritingAfterTermination
            testNewEnvironmentVariables
            testNoZeroInEnvBuffer
            testMissingFinalDoubleZeroInEnvBuffer
            testOneByteEnvBuffer
            testOneZeroEnvBuffer
            testTwoZerosInEnvBuffer
            testRedirect
            testRedirectToSameFile
            testReadingFromRedirectedStreams
            testRedirectedErrorStream
            testAppendToExistingFile
            testCwd
            testTimeout
            testErrorOfWriteIsKeptWhileOtherThreadWaits
            testErrorOfReadIsKeptWhileOtherThreadAsksForAvailableBytes
            testGetExitCodeClearsErrorOfEarlierCall
            """,
        ),
        *_methods(
            "WindowsSubprocessTest",
            """
            testSystemRootIsSetByDefault
            testSystemDriveIsSetByDefault
            testSystemRootIsSet
            testSystemDriveIsSet
            testEmptyEnvironment
            testNonEmptyEnvironment
            testInheritedEnvironment
            testStreamAvailable_zeroAfterClose
            testSubprocessReceivesArgsAsIntended
            """,
        ),
    ],
}

# windows.bazelrc raises the limits, but the tests have to pass with their own: small and medium.
LIMIT_SECONDS = {TARGETS["process"]: 60, TARGETS["java"]: 300}


class TestResult:
    """The status of one target, its failed test methods with their messages, and all methods that ran."""

    def __init__(self):
        self.status = "NOT BUILT"
        self.failures = {}
        self.failures_by_run = []
        self.ran = set()
        self.seconds = None
        self.unreadable = []
        self.runs = 0
        self.failed_runs = 0


def test_cases_in(xml_file):
    """Returns the failed test methods of a test.xml as "Class#method" -> message, and all that ran."""
    failures, ran = {}, set()
    for case in xml.etree.ElementTree.parse(xml_file).getroot().iter("testcase"):
        # A subtest and a parameterized test have their parameters after the name of the method.
        method, parameters = re.fullmatch(r"([^\[( ]*)(.*)", case.get("name", ""), re.DOTALL).groups()
        key = f"{case.get('classname', '').rsplit('.', 1)[-1]}#{method}"
        # JUnit and absl have different marks for a skipped test.
        if case.find("skipped") is None and case.get("status") != "notrun":
            ran.add(key)
        problems = case.findall("failure") + case.findall("error")
        if problems:
            texts = [text for problem in problems for text in (problem.get("message"), problem.text) if text]
            message = " ".join(" ".join([parameters, *texts]).split())
            failures[key] = f"{failures[key]} | {message}" if key in failures else message
    return failures, ran


def read_events(event_file, targets):
    """Returns the results of the targets in a file written with --build_event_json_file."""
    results = {target: TestResult() for target in targets}
    last_attempts = {}
    with open(event_file, encoding="utf-8") as lines:
        for line in lines:
            event = json.loads(line)
            event_id = event.get("id", {})
            if "testSummary" in event_id and "testSummary" in event:
                label = _label(event_id["testSummary"])
                results[label].status = event["testSummary"].get("overallStatus", "NO_STATUS")
            elif "testResult" in event_id and "testResult" in event:
                key = event_id["testResult"]
                shard = (_label(key), key.get("shard", 1), key.get("run", 1))
                attempt = key.get("attempt", 1)
                if attempt >= last_attempts.get(shard, (0, None))[0]:
                    last_attempts[shard] = (attempt, event["testResult"])
    for (label, shard, run), (_, event) in sorted(last_attempts.items(), key=lambda item: item[0]):
        result = results[label]
        result.runs += 1
        result.failed_runs += event.get("status") != "PASSED"
        files = {output["name"]: output["uri"] for output in event.get("testActionOutput", [])}
        try:
            path = urllib.request.url2pathname(urllib.parse.urlparse(files["test.xml"]).path)
            failures, ran = test_cases_in(path)
        except (KeyError, OSError, xml.etree.ElementTree.ParseError) as error:
            failures, ran = {}, set()
            result.unreadable.append(f"shard {shard}, run {run} has no readable test.xml: {error!r}")
        if not failures and event.get("status") != "PASSED":
            result.unreadable.append(f"shard {shard}, run {run} is {event.get('status')} and names no failed test")
        result.failures.update(failures)
        result.failures_by_run += [(run, test, message) for test, message in failures.items()]
        result.ran |= ran
        if "testAttemptDurationMillis" in event:
            # A shard has its own time limit.
            result.seconds = max(result.seconds or 0, int(event["testAttemptDurationMillis"]) / 1000)
    return results


def _label(event_id):
    label = event_id["label"]
    return label[label.index("//") :]


def check(results, must_run, expected, because, runs):
    """Returns the problems. `results` and `must_run` have the same keys."""
    problems = []
    failures = {}
    for target, result in results.items():
        # If a test has to fail, its target is FAILED, and main() checks the exit code of Bazel for that.
        allowed = ("PASSED", "FAILED") if expected else ("PASSED",)
        if result.status not in allowed:
            problems.append(f"{target}: {result.status}")
        problems += [f"{target}: {text}" for text in result.unreadable]
        problems += [f"{test} did not run" for test in must_run[target] if test not in result.ran]
        if result.runs != runs:
            problems.append(f"{target} ran {result.runs} times instead of {runs}")
        limit = LIMIT_SECONDS[target]
        if result.status == "PASSED" and (result.seconds is None or result.seconds >= limit):
            problems.append(f"{target} took {result.seconds} s, the limit is {limit} s")
        failures.update(result.failures)
        problems += [
            f"run {run}: {test} failed for another reason: {message[:400]}"
            for run, test, message in result.failures_by_run
            if test in expected and because not in message
        ]
    problems += [f"{test} did not fail" for test in sorted(expected - failures.keys())]
    problems += [f"{test} failed: {failures[test][:400]}" for test in sorted(failures.keys() - expected)]
    return problems


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--expect", action="append", default=[])
    parser.add_argument("--because", default="")
    parser.add_argument("--only", action="append", default=[])
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("title")
    parser.add_argument("targets", nargs="+", choices=TARGETS)
    options = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")

    must_run = {
        TARGETS[target]: [test.replace(".", "#") for test in options.only] or MUST_RUN[target]
        for target in options.targets
    }
    # gtest separates patterns with a colon. JUnit takes a regular expression, in which "." matches its "#".
    test_filter = (":" if options.targets == ["process"] else "|").join(options.only)
    event_file = pathlib.Path(os.environ["RUNNER_TEMP"]) / "events.json"
    event_file.unlink(missing_ok=True)
    # Not on the command line: on Windows, "bazel" can be a batch file, and cmd.exe takes a "|" for a pipe.
    filter_file = event_file.with_name("test_filter.bazelrc")
    filter_file.write_text(f"test --test_filter={test_filter}\n" if test_filter else "", encoding="utf-8")
    exit_code = subprocess.run(
        [
            shutil.which("bazel"),
            f"--bazelrc={filter_file.as_posix()}",
            *(["--output_user_root=C:/b"] if os.name == "nt" else []),
            "test",
            "--keep_going",
            "--build_tests_only",
            "--verbose_failures",
            "--test_output=errors",
            f"--build_event_json_file={event_file}",
            f"--runs_per_test={options.runs}",
            *must_run,
        ]
    ).returncode

    lines = []
    # 1: a target wasn't built, 3: a test failed. The events have the details of both.
    if exit_code in (0, 1, 3):
        results = read_events(event_file, must_run)
        for target, result in results.items():
            lines.append(
                f"{target}: {result.status}, {result.failed_runs} of {result.runs} runs failed, "
                f"{result.seconds} s, {len(result.ran)} test methods ran"
            )
            lines += [f"failed: {test}: {text[:400]}" for test, text in sorted(result.failures.items())]
        problems = check(results, must_run, set(options.expect), options.because, options.runs)
        if exit_code != (3 if options.expect else 0):
            problems.append(f"bazel test exited with {exit_code}")
    else:
        problems = [f"bazel test exited with {exit_code}"]
    lines += [f"RED: {problem}" for problem in problems] or ["GREEN: exactly the expected result"]
    text = "\n".join([f"### {'RED' if problems else 'GREEN'}: {options.title}", "```", *lines, "```", ""])
    print(text, flush=True)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(text)
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
