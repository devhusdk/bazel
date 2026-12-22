"""What this run merges and tests. run.py reads this file.

To test a new head of a PR, change its line in HEADS and push. An empty string leaves the PR out,
with its tests and cases. If the new head has other commits, check the PR's cases below too.
"""

import dataclasses
from typing import Dict, Optional, Sequence, Tuple, Union

# dx-10.0.0-dx10 with 132 and 145.
BASE = "226a910e5859320046a26c4779939bca44555e9b"

# In merge order.
HEADS = {
    135: "98bcc75a0b583162834515b91ce042813f91895d",
}

# PRs to test. Empty: all of them. Every head is merged either way.
ONLY: Tuple[int, ...] = ()

# Targets that have to build on the merged tree.
BUILDS: Dict[str, Dict[int, Sequence[str]]] = {
    "linux": {
        135: ("//src/main/java/com/google/devtools/build/lib/buildtool:buildtool",),
    },
}

_SHELL = "//src/test/shell/integration"

# Tests that have to pass on the merged tree.
TESTS: Dict[str, Dict[int, Sequence[str]]] = {
    "linux": {
        135: (
            f"{_SHELL}:target_compatible_with_test",
            f"{_SHELL}:build_event_stream_test",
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


CASES = [
    # The events say that the targets were skipped, but not why.
    Case(
        job="linux",
        pr=135,
        name="without the change",
        revert=[135],
        targets=[f"{_SHELL}:target_compatible_with_test"],
        fails={
            "#test_build_event_protocol": (
                r"Expected regexp '//target_skipping:fail_on_foo2 [^']*<-- target platform [^']*' not found"
            ),
            "#test_build_event_protocol_explains_incompatibility": (
                r"Expected regexp 'Target //target_skipping:uses_foo3_target build was skipped"
                r"[^']*<-- target platform [^']*' not found"
            ),
        },
    ),
]
