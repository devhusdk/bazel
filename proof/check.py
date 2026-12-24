"""Tests the Bazel checkout in the current directory. Fails unless exactly the given test methods fail.

Usage: check.py [--expect CLASS#METHOD ...] TITLE TARGET ...

A TARGET is a key of TARGETS. Prints GREEN or RED with the reasons, also to the step summary. A target that
is flaky, times out or isn't built is RED, and so is a test in MUST_RUN that was skipped or doesn't exist.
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

_LIB = "//src/test/java/com/google/devtools/build/lib"
# Short names, because the shell on Windows rewrites arguments that start with a slash.
TARGETS = {
    "action": f"{_LIB}/analysis/actions:SymlinkTreeActionTest",
    "exec": f"{_LIB}/exec:ExecTests",
    "worker": f"{_LIB}/worker:WorkerTests",
    "symlinks": "//src/test/py/bazel:bazel_windows_symlinks_test",
}


def _methods(class_name, methods):
    return [f"{class_name}#{method}" for method in methods.split()]


_ACTION = _methods("SymlinkTreeActionTest", "testComputeKey testNullRunfilesThrows")
_EXEC = [
    *_methods(
        "SymlinkTreeStrategyTest", "testArtifactToPathConversion withOutputService withoutOutputService"
    ),
    *_methods(
        "RunfilesTreeUpdaterTest",
        """
        copies_unchangedTree_isNotTouched
        copies_unchangedTree_isOnlyReadOnce
        copies_editThatKeepsSizeAndModificationTime_isCopied
        copies_modifiedCopy_isReplaced
        copies_changedTargetPath_isCopied
        copies_fileThatIsNowExpectedToBeEmpty_isReplaced
        copies_junctionToFileThatWasMissing_isReplaced
        copies_outdatedCopyInUse_isReplacedAfterRelease
        copies_outdatedCopyStillInUse_fails
        copies_failureNotCausedByFileInUse_isNotRetried
        copies_missingFile_isCopiedOnceItExistsInTheSameCommand
        copies_missingFile_isCopiedForSpawnThatWaitedForUpdate
        copies_missingDirectoryOrUnresolvedSymlink_isOnlyUpdatedOnce
        copies_unchangedCopyInUse_isKept
        switchFromCopiesToSymlinks
        switchFromCopiesToSymlinks_fileInUse_isFinishedByNextUpdate
        switchFromCopiesToSymlinks_directoryInUse_isKept
        switchFromSymlinksToCopies
        treeStamp_isDeletedByUpdate
        treeStamp_isDeletedByFailedUpdate
        symlinks_unchangedTree_keepsSymlinks
        """,
    ),
]
_WORKER = [
    "WorkerModuleTest#runfilesTreeInUse_destroysIdleWorkers",
    "WorkerSpawnRunnerTest#testExec_prefetchesInputsBeforeUpdatingRunfiles",
]
_SYMLINKS = _methods(
    "BazelWindowsSymlinksTest",
    """
    testWindowsSymlinkedOutput
    testEditOfCopiedRunfile
    testCopiedRunfileAfterChangeOfBuildRunfileLinks
    testRunfilesAfterChangeOfWindowsEnableSymlinks
    testEditOfCopiedRunfileInUseByIdleWorker
    testChangedRunfileOfWorkerIsOnlyInCache
    """,
)
# Tests that have to run whenever their target does, by the version in $VERSION.
MUST_RUN = {
    "fork": {
        "action": _ACTION,
        "exec": [*_EXEC, "RunfilesTreeUpdaterTest#copies_missingSourceDirectory_isOnlyUpdatedOnce"],
        "worker": [*_WORKER, "WorkerPoolTest#testDestroyIdleWorkers_keepsActiveWorkersAndPoolSize"],
        "symlinks": [*_SYMLINKS, "BazelWindowsSymlinksTest#testTargetPathToExistingFile"],
    },
    "upstream": {
        "action": _ACTION,
        "exec": _EXEC,
        "worker": [*_WORKER, "WorkerPoolTest#testDestroyIdleWorkers_keepsActiveWorkersAndQuota"],
        "symlinks": _SYMLINKS,
    },
}

# windows.bazelrc raises the limit, but the tests have to pass with timeout = "long".
LIMIT_SECONDS = 900


class TestResult:
    """The status of one target, its failed test methods with their messages, and all methods that ran."""

    def __init__(self):
        self.status = "NOT BUILT"
        self.failures = {}
        self.ran = set()
        self.seconds = None
        self.unreadable = []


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
                shard = (_label(key), key.get("shard", 1))
                attempt = key.get("attempt", 1)
                if attempt >= last_attempts.get(shard, (0, None))[0]:
                    last_attempts[shard] = (attempt, event["testResult"])
    for (label, shard), (_, event) in sorted(last_attempts.items(), key=lambda item: item[0]):
        result = results[label]
        files = {output["name"]: output["uri"] for output in event.get("testActionOutput", [])}
        try:
            path = urllib.request.url2pathname(urllib.parse.urlparse(files["test.xml"]).path)
            failures, ran = test_cases_in(path)
        except (KeyError, OSError, xml.etree.ElementTree.ParseError) as error:
            failures, ran = {}, set()
            result.unreadable.append(f"shard {shard} has no readable test.xml: {error!r}")
        if not failures and event.get("status") != "PASSED":
            result.unreadable.append(f"shard {shard} is {event.get('status')} and names no failed test")
        result.failures.update(failures)
        result.ran |= ran
        if "testAttemptDurationMillis" in event:
            # A shard has its own time limit.
            result.seconds = max(result.seconds or 0, int(event["testAttemptDurationMillis"]) / 1000)
    return results


def _label(event_id):
    label = event_id["label"]
    return label[label.index("//") :]


def check(results, must_run, expected):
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
        if result.status == "PASSED" and (result.seconds is None or result.seconds >= LIMIT_SECONDS):
            problems.append(f"{target} took {result.seconds} s, the limit is {LIMIT_SECONDS} s")
        failures.update(result.failures)
    problems += [f"{test} did not fail" for test in sorted(expected - failures.keys())]
    problems += [f"{test} failed: {failures[test][:400]}" for test in sorted(failures.keys() - expected)]
    return problems


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--expect", action="append", default=[])
    parser.add_argument("title")
    parser.add_argument("targets", nargs="+", choices=TARGETS)
    options = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")

    version = os.environ["VERSION"]
    must_run = {TARGETS[target]: MUST_RUN[version][target] for target in options.targets}
    event_file = pathlib.Path(os.environ["RUNNER_TEMP"]) / "events.json"
    event_file.unlink(missing_ok=True)
    exit_code = subprocess.run(
        [
            shutil.which("bazel"),
            *(["--output_user_root=C:/b"] if os.name == "nt" else []),
            "test",
            "--keep_going",
            "--build_tests_only",
            "--verbose_failures",
            "--test_output=errors",
            f"--build_event_json_file={event_file}",
            *must_run,
        ]
    ).returncode

    lines = []
    # 1: a target wasn't built, 3: a test failed. The events have the details of both.
    if exit_code in (0, 1, 3):
        results = read_events(event_file, must_run)
        for target, result in results.items():
            lines.append(f"{target}: {result.status}, {result.seconds} s, {len(result.ran)} test methods ran")
            lines += [f"failed: {test}: {text[:400]}" for test, text in sorted(result.failures.items())]
        problems = check(results, must_run, set(options.expect))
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
