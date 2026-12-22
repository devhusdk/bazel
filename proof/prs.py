"""What this run merges and tests. run.py reads this file.

To test a new head of a PR, change its line in HEADS and push. An empty string leaves the PR out,
with its tests and cases. If the new head has other commits, check the PR's cases below too.
"""

import dataclasses
from typing import Dict, Optional, Sequence, Tuple, Union

# dx-10.0.0-dx10 with 128 and 124.
BASE = "77ffa1a9df5809e2248b212bdf75ab4a1f1d9ce5"

# In merge order.
HEADS = {
    148: "f315076aee2756f21a460b2249ed139065ef13b0",
    # Stacked on 148.
    150: "5ffc9c06428639ddde5af1430979dc0a3d303226",
}

# PRs to test. Empty: all of them. Every head is merged either way.
ONLY: Tuple[int, ...] = ()

_LIB = "//src/test/java/com/google/devtools/build/lib"
_PY = "//src/test/py/bazel"

# Tests that have to pass on the merged tree.
TESTS: Dict[str, Dict[int, Sequence[str]]] = {
    "linux": {
        148: (
            f"{_PY}:remote_repo_contents_cache_test",
            "//src/test/shell/bazel/remote:build_without_the_bytes_test",
            f"{_LIB}/remote:RemoteTests",
        ),
        150: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:runfiles_test",
            f"{_LIB}/exec:ExecTests",
        ),
    },
    "windows": {
        148: (f"{_PY}:remote_repo_contents_cache_test",),
        150: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:runfiles_test",
        ),
    },
}

# No failure of another PR is known.
KNOWN = {}


@dataclasses.dataclass(frozen=True)
class Case:
    """Tests with earlier sources: exactly the tests in `fails` have to fail, with these messages."""

    job: str
    pr: int
    name: str
    targets: Sequence[str]
    # Test -> regex for its message, in which any whitespace is one space. No tests: all must pass.
    fails: Dict[str, str]
    # Takes back changes in this order. A number is a PR (all of it), a pair a PR or commit and how
    # many of its last commits.
    revert: Sequence[Union[int, Tuple[Union[int, str], int]]] = ()
    paths: Sequence[str] = ("src/main",)
    # Files that go back to BASE, for changes that can't be taken back one by one.
    restore: Sequence[str] = ()
    # These may pass or fail with this message, for tests that depend on timing.
    may_fail: Dict[str, str] = dataclasses.field(default_factory=dict)
    runs_per_test: int = 1
    # Starts from this commit instead of the merged tree.
    at: Optional[str] = None
    # Runs damaged_marker.sh with this expectation.
    damaged_marker: Optional[str] = None


# In the vendor and profile tests, the message says which reason was missing in Bazel's output.
_FETCH_REASON_FAILURES = {
    "BazelVendorTest#testBuildingOutOfDateVendoredRepo": r"is out-of-date \(one of these changed: .*not found in",
    "BazelVendorTest#testBuildingVendoredRepoWithNoFetch": r"is out-of-date \(one of these changed: .*not found in",
    "BazelVendorTest#testBuildingVendoredRepoWithCrlfMarkerFile": r"is out-of-date \(malformed marker file, .*not found in",
    "BazelVendorTest#testProfileExplainsFetchOfOutOfDateVendoredRepo": r"vendored repo is out-of-date: environment variable LOLOL changed.*not found in",
    "RemoteRepoContentsCacheTest#testProfileExplainsMiss": r"Lists differ:",
    "RemoteRepoContentsCacheTest#testRecordedInputs_unknownType": r"input that this Bazel version can't parse.*not found in|Bazel exited with 37",
    "RepoContentsCacheTest#testProfileExplainsFetch": r"Lists differ:.*no entry for",
}
_FETCH_REASON_FAILURES_BEFORE_FIXES = {
    **_FETCH_REASON_FAILURES,
    "RemoteRepoContentsCacheTest#testProfileDoesNotExplainDisabledUpload": r"has length of",
    "RepoContentsCacheTest#testProfileExplainsFetchAfterRepoMappingChange": r"Lists differ:.*one of these changed",
}
_FETCH_REASON_FAILURES_BEFORE_ALL = {
    **_FETCH_REASON_FAILURES,
    "RemoteRepoContentsCacheTest#testProfileDoesNotExplainDisabledUpload": r"Lists differ: \[\] != \['linking'",
    "RepoContentsCacheTest#testProfileExplainsFetchAfterRepoMappingChange": r"hasn't been fetched yet",
    "RepoContentsCacheTest#testProfileExplainsForcedFetch": r"the command forces a fetch.*not found in",
    "RepoContentsCacheTest#testProfileExplainsWhyRepoIsNotCached": r"not enough values to unpack",
}

# 125 and 133 for upstream's master.
_MASTER_125 = "1aa75e32ed90c1669dd755975ee01717e768f9a6"


_TARGETS = [f"{_PY}:remote_repo_contents_cache_test"]
_RUN = "RemoteRepoContentsCacheTest#testRunWithSourceDirectoryInRunfiles"
_TEST = "RemoteRepoContentsCacheTest#testSourceDirectoryInRunfiles"

CASES = [
    # `bazel run` doesn't download the directory.
    Case(
        job="linux-cases",
        pr=148,
        name="without the change",
        revert=[148],
        targets=_TARGETS,
        fails={_RUN: r"Bazel exited with 1 .*data/data\.txt: No such file or directory"},
    ),
    # The build makes a file symlink to the directory, which cmd refuses to follow.
    Case(
        job="windows-cases",
        pr=150,
        name="without the change",
        revert=[(150, 3)],
        targets=_TARGETS,
        fails={
            _RUN: r"Bazel exited with 1 .*The directory name is invalid\.",
            _TEST: r"Bazel exited with 3 .*The directory name is invalid\.",
        },
    ),
    # A junction to a directory that `bazel run` doesn't download.
    Case(
        job="windows-cases",
        pr=148,
        name="without the change",
        revert=[148],
        targets=_TARGETS,
        fails={_RUN: r"Bazel exited with 1 .*The system cannot find the (path|file) specified\."},
    ),
]
