"""Checks out the dx11 PRs as they land, see prs.py, and runs one job's tests and must-fail cases.

Usage: run.py JOB WORK_DIR

Prints one result line per PR and case, also to the step summary. Exits with 1 if one of them is
not as expected. WORK_DIR gets the Bazel sources and the logs. It can't be in /tmp, see main().
"""

import argparse
import collections
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree

import prs

WINDOWS = os.name == "nt"

# Maven Central often answers "429 Too Many Requests". The lines have to be in this order: Bazel
# tries the mirror first, then the original.
MAVEN_MIRROR_HOST = "maven-central.storage-download.googleapis.com"
MAVEN_MIRROR = r"""
rewrite repo1.maven.org/maven2/(.*) https://maven-central.storage-download.googleapis.com/maven2/$1
rewrite (repo1.maven.org)/(.*) https://$1/$2
"""

OUTPUT_USER_ROOT = pathlib.Path("C:/b") if WINDOWS else pathlib.Path.home() / "b"
TEST_FLAGS = ["--test_output=errors", "--keep_going", "--build_tests_only", "--verbose_failures"]
if WINDOWS:
    # As in dx-release.yml.
    TEST_FLAGS += [
        "--copt=-w",
        "--host_copt=-w",
        "--test_env=BAZEL_SH",
        "--test_env=BAZEL_VC",
        "--test_env=JAVA_HOME",
        # With four at a time, a shard of remote_repo_contents_cache_test took more than its 900 s.
        "--local_test_jobs=2",
        # A shard of remote_repo_contents_cache_test took 887 s of its 900 s in run 50987130239.
        "--test_timeout=-1,-1,1800,-1",
    ]


def say(text):
    print(text, flush=True)


class Sources:
    """A clone of the fork with all heads, and the tree that dx11 gets."""

    def __init__(self, path, repository, wanted_commits):
        self.path = path
        path.mkdir(parents=True)
        self.git("init", "-q")
        # Line endings have to be as in the repository on Windows too.
        self.git("config", "core.autocrlf", "false")
        self.git("config", "user.name", "TrapsterDK")
        self.git("config", "user.email", "56176095+TrapsterDK@users.noreply.github.com")
        # Enough history for the merge base of every PR.
        self.git("fetch", "-q", "--no-tags", "--depth=40", repository, prs.BASE, prs.LANDING, *wanted_commits)
        self.merged = prs.LANDING
        for pr, head in active_heads().items():
            contained = subprocess.run(["git", "merge-base", "--is-ancestor", head, self.merged], cwd=path)
            if contained.returncode != 0:
                raise RuntimeError(f"LANDING doesn't contain {head}, the head of PR {pr}")

    def git(self, *args, stdin=None):
        result = subprocess.run(
            ["git", *args], cwd=self.path, input=stdin, stdout=subprocess.PIPE, stderr=subprocess.PIPE
        )
        if result.returncode != 0:
            raise RuntimeError(
                f"git {' '.join(args)} failed with exit code {result.returncode}:\n"
                + (result.stdout + result.stderr).decode(errors="replace")
            )
        return result.stdout

    def missing_tests(self, tests):
        """Returns the tests whose class or method isn't in the checked out sources."""
        lines = self.git(
            "grep", "-hE", r"class [A-Za-z]|(void|def|function) +[A-Za-z]|^TEST", "--", "src/test", "src/tools"
        ).decode(errors="replace")
        classes = {"", *re.findall(r"\bclass (\w+)", lines)}
        methods = set(re.findall(r"\b(?:void|def|function) +(\w+) *\(", lines))
        for test_class, method in re.findall(r"^TEST(?:_F)?\((\w+), (\w+)\)", lines, re.MULTILINE):
            classes.add(test_class)
            methods.add(method)
        names = {test: test.split("#") for test in tests}
        return sorted(test for test, (cls, method) in names.items() if cls not in classes or method not in methods)

    def check_out(self, commit):
        self.git("reset", "-q", "--hard", commit)

    def take_back(self, change, paths):
        pr_or_commit, count = change if isinstance(change, tuple) else (change, None)
        commit = prs.HEADS.get(pr_or_commit, pr_or_commit)
        if count is None:
            before = self.git("merge-base", prs.BASE, commit).decode().strip()
        else:
            before = f"{commit}~{count}"
        patch = self.git("diff", "--binary", "--full-index", before, commit, "--", *paths)
        if not patch:
            raise RuntimeError(f"{change} changes nothing in {paths}")
        self.git("apply", "-R", "--3way", "-", stdin=patch)

    def prepare(self, case):
        """Checks out the sources of a case and returns which files differ from its start."""
        start = case.at or self.merged
        self.check_out(start)
        for change in case.revert:
            self.take_back(change, case.paths)
        if case.restore:
            self.git("checkout", "-q", prs.BASE, "--", *case.restore)
        for name, old, new in case.replace:
            path = self.path / name
            text = path.read_bytes().decode()
            if text.count(old) != 1:
                raise RuntimeError(f"{name} has {text.count(old)} times: {old}")
            path.write_bytes(text.replace(old, new).encode())
        return self.git("diff", "--stat", start).decode().strip()


def active_heads():
    return {pr: head for pr, head in prs.HEADS.items() if head}


def is_tested(pr):
    return bool(prs.HEADS[pr]) and (not prs.ONLY or pr in prs.ONLY)


def label_of(event_label):
    return event_label[event_label.index("//") :]


def path_of(uri):
    return pathlib.Path(urllib.request.url2pathname(urllib.parse.urlparse(uri).path))


def test_cases_in(xml_file):
    """Returns the failed test cases of a test.xml as "Class#method" -> message, and all that ran."""
    failures, ran = {}, set()
    for suite in xml.etree.ElementTree.parse(xml_file).getroot().iter("testsuite"):
        for case in suite.findall("testcase"):
            problems = case.findall("failure") + case.findall("error")
            class_name = case.get("classname", "").rsplit(".", 1)[-1]
            # Without parameters.
            name = re.split(r"[\[( ]", case.get("name", ""), maxsplit=1)[0]
            # JUnit and absl have different marks for a skipped test.
            if case.find("skipped") is None and case.get("status") != "notrun":
                ran.add(f"{class_name}#{name}")
            if not problems:
                continue
            texts = [part for problem in problems for part in (problem.get("message"), problem.text)]
            if not class_name:
                # Bazel wrote this file, because the test ended without one. The name is the target.
                name = re.split(r"[/:]", name)[-1]
                name = name[: -len(".exe")] if name.endswith(".exe") else name
                texts += [suite.findtext("system-out")]
            message = " ".join(" ".join(text for text in texts if text).split())
            key = f"{class_name}#{name}"
            failures[key] = f"{failures[key]} {message}" if key in failures else message
    return failures, ran


class TestResult:
    """The status of one target, the failed test cases of each run, and all test cases that ran."""

    def __init__(self):
        self.status = "NOT BUILT"
        self.failures = collections.defaultdict(dict)
        self.ran = set()
        # Shards that didn't pass and don't say why.
        self.unreadable = []
        # Shards that passed without a test.xml that can be read. Their tests don't count as run.
        self.unknown = []


def read_events(event_file, targets):
    results = {target: TestResult() for target in targets}
    last_attempts = {}
    with open(event_file, encoding="utf-8") as lines:
        for line in lines:
            event = json.loads(line)
            event_id = event.get("id", {})
            if "testSummary" in event_id and "testSummary" in event:
                label = label_of(event_id["testSummary"]["label"])
                results[label].status = event["testSummary"].get("overallStatus", "NO_STATUS")
            elif "testResult" in event_id and "testResult" in event:
                key = event_id["testResult"]
                shard = (label_of(key["label"]), key.get("run", 1), key.get("shard", 1))
                attempt = key.get("attempt", 1)
                if attempt >= last_attempts.get(shard, (0, None))[0]:
                    last_attempts[shard] = (attempt, event["testResult"])
    for (label, run, shard), (_, result) in sorted(last_attempts.items()):
        passed = result.get("status") == "PASSED"
        files = {output["name"]: output["uri"] for output in result.get("testActionOutput", [])}
        try:
            failures, ran = test_cases_in(path_of(files["test.xml"]))
        except (KeyError, OSError, xml.etree.ElementTree.ParseError) as error:
            failures, ran = {}, set()
            unreadable = results[label].unknown if passed else results[label].unreadable
            unreadable.append(f"run {run}, shard {shard}: {error!r}")
        results[label].ran |= ran
        if not failures and result.get("status") == "FAILED":
            results[label].unreadable.append(f"run {run}, shard {shard} names no failed test")
        results[label].failures[run].update(failures)
    return results


def not_built(event_file):
    failed = set()
    with open(event_file, encoding="utf-8") as lines:
        for line in lines:
            event = json.loads(line)
            for kind in ("targetCompleted", "configuredLabel", "unconfiguredLabel"):
                if kind not in event.get("id", {}):
                    continue
                label = event["id"][kind]["label"]
                if "aborted" in event:
                    # Targets that aren't for this platform.
                    if event["aborted"].get("reason") != "SKIPPED":
                        failed.add(f"{label}: {event['aborted'].get('reason')}")
                elif kind == "targetCompleted" and not event.get("completed", {}).get("success"):
                    failed.add(f"{label}: FAILED TO BUILD")
    return sorted(failed)


class Bazel:
    def __init__(self, sources, logs, filters):
        self.sources = sources
        self.logs = logs
        self.filters = filters
        self.executable = shutil.which("bazel")
        self.count = 0

    def run(self, *args):
        return subprocess.run([self.executable, f"--output_user_root={OUTPUT_USER_ROOT.as_posix()}", *args], cwd=self.sources.path).returncode

    def fetch(self, targets, flags):
        # The next checkout takes this back.
        config = self.sources.path / "bazel_downloader.cfg"
        # The dx11 tree has these lines, older commits may not.
        if MAVEN_MIRROR_HOST not in config.read_text(encoding="utf-8"):
            with open(config, "a", encoding="utf-8", newline="\n") as lines:
                lines.write(MAVEN_MIRROR)
        # A download that fails would count as a failed test.
        for attempt in range(6):
            if attempt:
                time.sleep(60 * attempt)
            # With the flags of the build that follows, so that it can use this analysis.
            if self.run("build", "--nobuild", *flags, *targets) == 0:
                return
        raise RuntimeError("the external repositories of the tests can't be fetched")

    def next_event_file(self):
        self.count += 1
        return self.logs / f"events{self.count}.json"

    def build_tests(self, patterns):
        """Builds all tests of the patterns and returns what is wrong."""
        # Again if it fails, because that can be a download. What has been built stays.
        for _ in range(3):
            event_file = self.next_event_file()
            exit_code = self.run(
                "build",
                "--keep_going",
                "--build_tests_only",
                "--verbose_failures",
                f"--build_event_json_file={event_file}",
                *patterns,
            )
            if exit_code == 0:
                return []
        return [f"bazel build failed with exit code {exit_code}", *not_built(event_file)]

    def test(self, targets, runs_per_test=1):
        groups = collections.defaultdict(list)
        for target in targets:
            flags = list(TEST_FLAGS)
            if WINDOWS and target in prs.SPLIT_ON_WINDOWS:
                flags.append("--test_sharding_strategy=forced=4")
            if target in self.filters:
                flags.append(f"--test_filter={self.filters[target]}")
            groups[tuple(flags)].append(target)
        results = {}
        for flags, group in groups.items():
            results.update(self.test_together(group, flags, runs_per_test))
        return results

    def test_together(self, targets, flags, runs_per_test):
        self.fetch(targets, flags)
        event_file = self.next_event_file()
        exit_code = self.run(
            "test",
            *flags,
            f"--runs_per_test={runs_per_test}",
            f"--build_event_json_file={event_file}",
            *targets,
        )
        # 1: a target didn't build, 3: a test failed. The results have both. 4: no tests.
        if exit_code not in (0, 1, 3):
            raise RuntimeError(f"bazel test failed with exit code {exit_code}")
        return read_events(event_file, targets)


def known_failure(test, message):
    """Returns the PR that is known to cause this failure."""
    pr, pattern = prs.KNOWN.get(test, (None, None))
    return pr if pr and prs.HEADS[pr] and re.search(pattern, message) else None


def shorten(message):
    return message if len(message) <= 400 else f"{message[:200]} ... {message[-200:]}"


class Report:
    def __init__(self, job):
        self.job = job
        self.red = False
        self.summary = os.environ.get("GITHUB_STEP_SUMMARY")

    def write(self, text):
        say(text)
        if self.summary:
            with open(self.summary, "a", encoding="utf-8") as summary:
                summary.write(text + "\n")

    def result(self, title, problems, notes=()):
        self.red |= bool(problems)
        self.write(f"- **{'RED' if problems else 'GREEN'}** {self.job}: {title}")
        for line in [*problems, *(f"note: {note}" for note in notes)]:
            # Indented as code: messages can have any characters.
            self.write(f"  - `{line.replace('`', chr(39))}`")


def must_run(job, pr, target):
    tests = prs.MUST_RUN.get(pr, {}).get(target, ())
    return [test for test in tests if test not in prs.SKIPPED.get(job, ())]


def check_passes(job, pr, targets, results):
    problems, notes = [], []
    for target in targets:
        result = results[target]
        named = must_run(job, pr, target)
        not_run = [test for test in named if test not in result.ran]
        if not_run:
            problems.append(f"{target}: did not run: {', '.join(not_run)}")
        notes += [f"{target}: passed, but its test.xml can't be read: {line}" for line in result.unknown]
        if result.status == "PASSED":
            if not result.ran:
                problems.append(f"{target}: passed, but no test case ran")
            notes.append(f"{target}: passed, {len(result.ran)} test cases ran, {len(named) - len(not_run)} of them named")
            continue
        others, own = [], []
        for run, failures in sorted(result.failures.items()):
            for test, message in failures.items():
                cause = known_failure(test, message)
                line = f"{test}: {shorten(message)}"
                if cause in (None, pr):
                    own.append(line)
                else:
                    others.append(f"{test} fails because of PR {cause}")
        if result.status != "FAILED" or result.unreadable or not (own or others):
            own.append(f"{target}: {result.status} {'; '.join(result.unreadable)}")
        problems += own
        notes += others
    return problems, notes


def check_fails(case, results):
    problems, notes = [], []
    runs = collections.defaultdict(dict)
    for target in case.targets:
        result = results[target]
        if result.status not in ("PASSED", "FAILED") or result.unreadable:
            problems.append(f"{target}: {result.status} {'; '.join(result.unreadable)}")
        for run, failures in result.failures.items():
            runs[run].update(failures)
    for run in range(1, case.runs_per_test + 1):
        failures = runs[run]
        prefix = f"run {run}: " if case.runs_per_test > 1 else ""
        for test, pattern in case.fails.items():
            if test not in failures:
                problems.append(f"{prefix}{test} did not fail")
            elif not re.search(pattern, failures[test]):
                problems.append(f"{prefix}{test} failed without /{pattern}/: {shorten(failures[test])}")
            elif run == 1:
                notes.append(f"{test} fails as expected: {shorten(failures[test])}")
        for test in sorted(failures.keys() - case.fails.keys()):
            if test in case.may_fail and re.search(case.may_fail[test], failures[test]):
                notes.append(f"{prefix}{test} failed too, which depends on timing")
            elif known_failure(test, failures[test]):
                notes.append(f"{prefix}{test} fails because of PR {known_failure(test, failures[test])}")
            else:
                problems.append(f"{prefix}{test} failed too: {shorten(failures[test])}")
    return problems, notes


def cases_of(job):
    return [
        case
        for case in prs.CASES
        if case.job == job and is_tested(case.pr) and case.pr not in prs.CASES_DONE
    ]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("job")
    parser.add_argument("work_dir", type=pathlib.Path)
    options = parser.parse_args()

    work_dir = options.work_dir.resolve()
    # Bazel's own tests run Bazel in the sandbox of the outer one, and the inner sandbox mounts an
    # empty /tmp. With the outer output root in there, tests fail that have no fault.
    if not WINDOWS:
        for path in (work_dir, OUTPUT_USER_ROOT.resolve()):
            if path.is_relative_to(pathlib.Path("/tmp").resolve()):
                sys.exit(f"{path} is in /tmp")
    repository = f"https://github.com/{os.environ['GITHUB_REPOSITORY']}"
    tests = {pr: targets for pr, targets in prs.TESTS.get(options.job, {}).items() if is_tested(pr)}
    cases = cases_of(options.job)
    patterns = prs.BUILDS.get(options.job)
    if not tests and not cases and not patterns:
        sys.exit(f"prs.py has nothing to do for {options.job}")
    exact_commits = [case.at for case in cases if case.at]

    report = Report(options.job)
    sources = Sources(work_dir / "bazel", repository, [*active_heads().values(), *exact_commits])
    sources.check_out(prs.LANDING)
    tree = sources.git("rev-parse", "HEAD^{tree}").decode().strip()
    report.write(f"{options.job}: tree {tree} of {active_heads()}")
    # A wrong name or a change that can't be taken back should show now, not after hours of tests.
    missing = sources.missing_tests(
        test for pr, targets in tests.items() for target in targets for test in must_run(options.job, pr, target)
    )
    if missing:
        sys.exit(f"MUST_RUN has tests that aren't in the merged tree: {', '.join(missing)}")
    for case in cases:
        say(f"PR {case.pr} {case.name}:\n{sources.prepare(case)}")

    logs = work_dir / "logs"
    logs.mkdir()
    bazel = Bazel(sources, logs, prs.FILTERS.get(options.job, {}))

    sources.check_out(sources.merged)
    if patterns:
        report.result(f"merged, build of {' '.join(patterns)}", bazel.build_tests(patterns))
    results = {}
    for pr, targets in tests.items():
        try:
            missing = [target for target in targets if target not in results]
            if missing:
                results.update(bazel.test(missing))
            problems, notes = check_passes(options.job, pr, targets, results)
        except RuntimeError as error:
            problems, notes = [str(error)], []
        report.result(f"PR {pr} merged", problems, notes)

    for case in cases:
        try:
            sources.prepare(case)
            problems, notes = check_fails(case, bazel.test(case.targets, case.runs_per_test))
        except RuntimeError as error:
            problems, notes = [str(error)], []
        report.result(f"PR {case.pr} {case.name}", problems, notes)

    sys.exit(1 if report.red else 0)


if __name__ == "__main__":
    main()
