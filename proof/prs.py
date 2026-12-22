"""What the dx10 integration run merges and tests. run.py reads this file.

To test a new head of a PR, change its line in HEADS and push. An empty string leaves the PR out,
with its tests and cases. If the new head has other commits, check the PR's cases below too.
"""

import dataclasses
from typing import Dict, Optional, Sequence, Tuple, Union

# dx-10.0.0-dx10 before the first merge of these PRs. It stays, because the cases take back a PR
# from here to its head.
BASE = "360174686bd18b524ac34b03db8fa9c3e8976eb7"

# In merge order.
HEADS = {
    134: "feb4d2e4b3309e55d18a63bf088d95fbcd6fe81e",
    128: "39a4b9e46a63f19c6b66c2932eede3f6fc621c13",
    133: "b79a5cce45ca508a4f4f896f172107e9996b4af8",
    139: "4e7f0e74391de57243606377fc2ebd12688edea5",
    124: "5eb1dba8799d1d4ccc96820f2e45ee951b625757",
    129: "e9f58961f0e34ccfcb0ff33412df7ca799b75070",
    # Stacked on 129.
    125: "6af70964d6baa6c26a421f4d996d58655cbbe001",
    131: "2e3a538674256c33fcd468791ea22235d6b963c7",
    154: "d13f5c3d7d820521259843933cb4e8de6802f457",
    # Contains 154.
    130: "fa80ff84614e0a42ea082a48211e6fbe26ab4e7b",
    132: "a3dd8d91ed8076f51aa252c5e73f6660932552b2",
    137: "868af4d480cb2839557fbc61989a308eaac24de2",
    # Stacked on 137.
    138: "e603a699146f688a12471616a49c213f85886688",
    140: "526bdcf5b63124ff1b9d8b558fd1cd90a0597d95",
    141: "82b6dc5873b8df80059357c9439cfc7b719604eb",
    144: "61bb0644932c129f5fa8265e4e27c75bdb245197",
    135: "eed7e299e18fb599500dc6ca9cd9dba545c85ab9",
    145: "0e3caaf02d10add6839ee84a5ebb3c6f56a90ae4",
    148: "f315076aee2756f21a460b2249ed139065ef13b0",
    # Stacked on 148. Left out, because ed4818f245 doesn't compile: symlink_tree_action needs a dep on
    # lib/vfs. Put its new head here.
    150: "",
    155: "a2c3f0518b4f2510382c0e052b64c26687150eb6",
    157: "ab31d3c4bc8b924bbd6a5fa8b9a68a36b0ff1c14",
    # Only bazel_downloader.cfg: the downloads of all jobs test it.
    158: "7ba1c07e99da99d90c3d5f1784a55286382ab96d",
    123: "575d1e30c216f5acb8dda34958c473817e52a21e",
}

# PRs to test, for example (140, 141) after only their heads changed. Empty: all of them. Every
# head is merged either way.
ONLY: Tuple[int, ...] = ()

# PRs whose cases below already ran at the heads above: 132's in run 50953948000, the others' in
# 50975992989. Take a PR out if its cases were red there or its head has changed, and turn
# linux-cases on in the workflow.
CASES_DONE: Tuple[int, ...] = (134, 128, 133, 139, 124, 129, 125, 131, 132)

# Everything here has to build on the merged tree, by job. One PR can change what another one's
# tests use, and most of these targets aren't in TESTS.
BUILDS: Dict[str, Sequence[str]] = {
    "linux-build": ("//src/test/java/...", "//src/test/cpp/..."),
}

_LIB = "//src/test/java/com/google/devtools/build/lib"
_PY = "//src/test/py/bazel"
_REMOTE = "//src/test/shell/bazel/remote"
_TOOLCHAINS = f"{_LIB}/skyframe/toolchains"

_FETCH_REASON_TESTS = (
    f"{_PY}:repo_contents_cache_test",
    f"{_PY}:remote_repo_contents_cache_test",
    f"{_PY}:bazel_vendor_test",
)
_FETCH_REASON_OTHER_TESTS = (
    f"{_PY}:bazel_lockfile_test",
    f"{_LIB}/bazel/repository:RepositoryTests",
    f"{_LIB}/remote:RemoteTests",
    f"{_LIB}/rules:rules_tests",
)
_LAUNCHER_TESTS = (
    f"{_PY}:launcher_test",
    "//src/tools/launcher:launcher_test",
    "//src/tools/launcher/util:util_test",
)
_GLOB_TESTS = (
    f"{_LIB}/skyframe:GlobFunctionTest",
    f"{_LIB}/skyframe:GlobsFunctionTest",
    f"{_LIB}/skyframe:GlobsValueTest",
    f"{_LIB}/skyframe:PackageFunctionTest",
    f"{_LIB}/skyframe/packages:BazelPackageLoaderTest",
)
_GLOB_LOADING_TESTS = _GLOB_TESTS + (
    f"{_LIB}/pkgcache:BuildFileModificationTest",
    f"{_LIB}/pkgcache:IncrementalLoadingTest",
    f"{_LIB}/pkgcache:IOExceptionsTest",
    f"{_LIB}/pkgcache:PackageLoadingTest",
    f"{_LIB}/query2:RBuildFilesVisitorTest",
)

# Tests that have to pass on the merged tree.
TESTS: Dict[str, Dict[int, Sequence[str]]] = {
    "linux": {
        134: (
            f"{_PY}:remote_worker_test",
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:remote_repo_contents_cache_rewinding_test",
            f"{_PY}:py_test",
            "//src/test/shell/bazel:path_mapping_test",
            f"{_REMOTE}:build_without_the_bytes_test",
            f"{_REMOTE}:remote_build_event_uploader_test",
            f"{_REMOTE}:remote_downloader_test",
            f"{_REMOTE}:remote_execution_http_test",
            f"{_REMOTE}:remote_execution_mtls_test",
            f"{_REMOTE}:remote_execution_sandboxing_test",
            f"{_REMOTE}:remote_execution_test",
            f"{_REMOTE}:remote_execution_tls_test",
            f"{_REMOTE}:remote_execution_with_xattr_test",
        ),
        128: (
            f"{_LIB}/analysis/actions:PathMappersTest",
            "//src/test/shell/bazel:path_mapping_test",
        ),
        133: (
            f"{_LIB}/bazel/bzlmod:BzlmodTests",
            f"{_PY}:bazel_lockfile_test",
        ),
        139: (
            f"{_LIB}/rules:rules_tests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
        ),
        124: ("//src/test/cpp:proc_stat_parse_test",),
        129: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:remote_repo_contents_cache_rewinding_test",
            f"{_PY}:repo_contents_cache_test",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/remote:RemoteTests",
        ),
        125: _FETCH_REASON_TESTS + _FETCH_REASON_OTHER_TESTS + (f"{_LIB}/profiler:ProfilerTests",),
        131: _GLOB_LOADING_TESTS,
        154: (f"{_LIB}/worker:WorkerTests",),
        130: (
            f"{_LIB}/worker:WorkerTests",
            f"{_LIB}/sandbox:SmallTests",
            "//src/test/shell/integration:bazel_sandboxed_worker_test",
            "//src/test/shell/integration:bazel_worker_multiplexer_test",
        ),
        132: _GLOB_LOADING_TESTS + (f"{_LIB}/skyframe:ExternalRepositoryGlobIntegrationTest",),
        140: (
            f"{_LIB}/bazel/repository/decompressor:DecompressorTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            f"{_LIB}/concurrent:ConcurrentTests",
            "//src/test/shell/bazel:starlark_repository_test",
            # Covers Ctrl-C.
            "//src/test/shell/bazel:repository_abort_test",
        ),
        141: (
            "//src/test/java/com/google/devtools/build/skyframe:SkyframeTests",
            f"{_LIB}/concurrent:ConcurrentTests",
            f"{_LIB}/runtime:RuntimeTests",
            f"{_LIB}/bazel/bzlmod:BzlmodTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            "//src/test/shell/bazel:starlark_repository_test",
            "//src/test/shell/bazel:repository_abort_test",
        ),
        144: (
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            f"{_LIB}/rules:rules_tests",
            f"{_PY}:remote_repo_contents_cache_test",
        ),
        123: (
            f"{_LIB}/bazel:BazelRepositoryModuleTest",
            f"{_LIB}/runtime:RuntimeTests",
            f"{_LIB}/bazel/repository/cache:RepositoryCacheTests",
            f"{_LIB}/worker:WorkerTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_PY}:repo_contents_cache_test",
        ),
        135: (
            "//src/test/shell/integration:target_compatible_with_test",
            "//src/test/shell/integration:build_event_stream_test",
        ),
        145: (
            f"{_TOOLCHAINS}:ConstraintValueLookupUtilTest",
            f"{_TOOLCHAINS}:PlatformLookupUtilTest",
            f"{_TOOLCHAINS}:RegisteredExecutionPlatformsFunctionTest",
            f"{_TOOLCHAINS}:RegisteredToolchainsFunctionTest",
            f"{_TOOLCHAINS}:SingleToolchainResolutionFunctionTest",
            f"{_TOOLCHAINS}:ToolchainResolutionFunctionTest",
            f"{_TOOLCHAINS}:ToolchainTypeLookupUtilTest",
            f"{_TOOLCHAINS}:ToolchainsForTargetsTest",
            f"{_LIB}/skyframe/serialization/analysis:BazelSkycacheIntegrationTest",
        ),
        148: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_REMOTE}:build_without_the_bytes_test",
            f"{_LIB}/remote:RemoteTests",
        ),
        150: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:runfiles_test",
            f"{_LIB}/exec:ExecTests",
            f"{_LIB}/exec/local:ExecLocalTests",
            f"{_LIB}/worker:WorkerTests",
        ),
        155: (
            f"{_LIB}/actions:ActionsTests",
            f"{_LIB}/exec:ExecTests",
            f"{_LIB}/exec/local:ExecLocalTests",
            f"{_LIB}/sandbox:SmallTests",
            f"{_LIB}/sandbox:SpawnRunnerTests",
            f"{_LIB}/worker:WorkerTests",
        ),
        157: (f"{_LIB}/skyframe:LocalRepositoryLookupFunctionTest",),
    },
    "windows": {
        134: (
            f"{_PY}:remote_worker_test",
            f"{_PY}:windows_remote_test",
            f"{_PY}:py_test",
            # With 134, a release needs all Windows tests of dx-release.yml.
            f"{_PY}:launcher_test",
            "//src/tools/launcher:launcher_test",
            "//src/test/cpp:blaze_util_test",
            "//src/test/cpp/util:file_test",
            f"{_LIB}/vfs:VfsWindowsTests",
            f"{_LIB}/bazel/repository/decompressor:DecompressorTests",
            f"{_LIB}/sandbox:HardlinkSandboxedSpawnRunnerTest",
            f"{_LIB}/bazel/rules:BazelStrategyModuleTest",
            f"{_LIB}/sandbox:SmallTests",
            f"{_LIB}/remote/disk:disk",
            f"{_PY}:bazel_windows_symlinks_test",
        ),
        129: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:repo_contents_cache_test",
        ),
        125: _FETCH_REASON_TESTS,
        154: (
            f"{_LIB}/worker:WorkerTests",
            f"{_PY}:bazel_windows_symlinks_test",
        ),
        130: (
            f"{_LIB}/worker:WorkerTests",
            f"{_LIB}/sandbox:SmallTests",
            f"{_PY}:bazel_windows_symlinks_test",
        ),
        137: _LAUNCHER_TESTS,
        138: _LAUNCHER_TESTS,
        # repository_abort_test has the tag no_windows.
        140: (
            f"{_LIB}/bazel/repository/decompressor:DecompressorTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            "//src/test/shell/bazel:starlark_repository_test",
        ),
        141: (
            "//src/test/java/com/google/devtools/build/skyframe:SkyframeTests",
            f"{_LIB}/concurrent:ConcurrentTests",
            f"{_LIB}/runtime:RuntimeTests",
            f"{_LIB}/bazel/bzlmod:BzlmodTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            "//src/test/shell/bazel:starlark_repository_test",
        ),
        144: (
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
            f"{_LIB}/rules:rules_tests",
            f"{_PY}:remote_repo_contents_cache_test",
        ),
        123: (
            f"{_LIB}/bazel:BazelRepositoryModuleTest",
            f"{_LIB}/bazel/repository/cache:RepositoryCacheTests",
            f"{_PY}:repo_contents_cache_test",
        ),
        148: (f"{_PY}:remote_repo_contents_cache_test",),
        150: (
            f"{_PY}:remote_repo_contents_cache_test",
            f"{_PY}:runfiles_test",
        ),
    },
}

# Failures that one PR causes on the merged tree, as test -> (PR, regex). They count against that
# PR, but not against others with the same test target.
KNOWN = {
    # Bazel crashed because the key that 129 used for a file of the local repo contents cache wasn't
    # part of its path. Its second commit should fix that, but no run has tested it yet.
    "RemoteRepoContentsCacheTest#testFreshFetchIsMovedIntoLocalRepoContentsCache": (
        129,
        r"digest cache key .* does not identify",
    ),
    "RemoteRepoContentsCacheTest#testLocalRepoContentsCacheInteraction": (
        129,
        r"digest cache key .* does not identify",
    ),
}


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
    # (file, text, new text), for changes that the tests don't compile without.
    replace: Sequence[Tuple[str, str, str]] = ()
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

_RESOURCE_MANAGER = "src/main/java/com/google/devtools/build/lib/actions/ResourceManager.java"

# The cases of 130, 135, 137, 138, 140, 141, 144, 145, 148, 150 and 123 are in their own runs.
# Every case builds on what the one before it left, so cases with similar sources are neighbours.
CASES = [
    Case(
        job="linux",
        pr=139,
        name="merged, with a damaged marker file",
        targets=[],
        fails={},
        damaged_marker="refetch",
    ),
    Case(
        job="linux-cases",
        pr=134,
        name="without the change",
        revert=[134],
        paths=["src/tools/remote", "src/test/py/bazel/test_base.py"],
        targets=[f"{_PY}:remote_worker_test"],
        fails={
            "RemoteWorkerTest#testPortCannotBeTakenByAnotherProcess": r"assertEmpty\(taken_ports\)",
            "RemoteWorkerTest#testWorkerThatDoesNotStartFailsTheTest": r"assertRaisesRegex\(AssertionError, 'Worker exited during startup'\)",
        },
    ),
    Case(
        job="linux-cases",
        pr=124,
        name="without the last commit",
        revert=[(124, 1)],
        targets=["//src/test/cpp:proc_stat_parse_test"],
        runs_per_test=100,
        fails={
            "ProcStatParse#ZombieMainThreadDiagnosis": r"other threads have not",
            "VerifyServerProcess#MainThreadExitsFirst": r"VerifyServerProcess\(pid, output_base\)",
        },
    ),
    Case(
        job="linux-cases",
        pr=128,
        name="without the change",
        revert=[128],
        targets=[f"{_LIB}/analysis/actions:PathMappersTest"],
        fails={
            "PathMappersTest#starlarkRule_workspaceStatusFiles": r"isNoop\(\)",
            "PathMappersTest#forActionKey": r"value of: map\(",
        },
    ),
    Case(
        job="linux-cases",
        pr=131,
        name="without the change",
        revert=[131],
        targets=_GLOB_TESTS,
        fails={"GlobsValueTest#testDoesNotRetainMatches": r"second timeout"},
    ),
    Case(
        job="linux-cases",
        pr=132,
        name="without the change",
        revert=[132],
        targets=_GLOB_TESTS,
        fails={
            "GlobsFunctionTest#testGlobs_externalRepoSkipsPackageLookupOfDirectoryWithoutBuildFile": r"expected *: null",
            "PackageFunctionTest#testLabelsCrossesSubpackageBoundaries_skipsLookupsForGlobResultDirectories": r"expected not to contain any of",
        },
    ),
    Case(
        job="linux-cases",
        pr=133,
        name="without the change",
        revert=[133],
        targets=[f"{_LIB}/bazel/bzlmod:BzlmodTests", f"{_PY}:bazel_lockfile_test"],
        fails={
            "BazelLockFileModuleTest#updateLockfileKeepsRecordedInputOfUnknownType": r"UnsupportedOperationException",
            "BazelLockfileTest#testUnknownRecordedInputOfUnevaluatedExtension": r"UnsupportedOperationException|exited with 37",
        },
    ),
    Case(
        job="linux-cases",
        pr=139,
        name="without the change",
        revert=[139],
        targets=[f"{_LIB}/rules:rules_tests"],
        fails={
            "RepoRecordedInputTest#testParse_rejectsInvalidRepoCacheFriendlyPaths": r"nothing was thrown",
            "RepoRecordedInputTest#testCreateInsideWorkspace_rejectsUplevelReferences": r"nothing was thrown",
        },
        damaged_marker="crash",
    ),
    Case(
        job="linux-cases",
        pr=125,
        name="without the last commit",
        revert=[(125, 1)],
        targets=_FETCH_REASON_TESTS,
        fails={
            "BazelVendorTest#testBuildingVendoredRepoWithCrlfMarkerFile": r"is out-of-date \(malformed marker file, .*not found in",
            "RepoContentsCacheTest#testProfileExplainsFetch": r"Lists differ:.*malformed marker file,",
        },
    ),
    Case(
        job="linux-cases",
        pr=125,
        name="without the last four commits",
        revert=[(125, 4)],
        targets=_FETCH_REASON_TESTS + (f"{_LIB}/profiler:ProfilerTests",),
        fails={
            **_FETCH_REASON_FAILURES_BEFORE_FIXES,
            "ProfilerTest#testLogEventBeforeFirstStart": r"NullPointerException",
        },
    ),
    Case(
        job="linux-cases",
        pr=129,
        name="without the change and 125",
        revert=[(125, 5), 129],
        targets=_FETCH_REASON_TESTS,
        fails={
            **_FETCH_REASON_FAILURES_BEFORE_ALL,
            "RemoteRepoContentsCacheTest#testFreshFetchIsMovedIntoLocalRepoContentsCache": r"os\.stat\(cached_file\)\.st_ino",
        },
    ),
    Case(
        job="linux-master",
        pr=125,
        name="for master",
        at=_MASTER_125,
        targets=_FETCH_REASON_TESTS + _FETCH_REASON_OTHER_TESTS,
        fails={},
    ),
    Case(
        job="linux-master",
        pr=125,
        name="for master, without the last four commits",
        at=_MASTER_125,
        revert=[(_MASTER_125, 4)],
        targets=_FETCH_REASON_TESTS,
        fails=_FETCH_REASON_FAILURES_BEFORE_FIXES,
    ),
    Case(
        job="linux-master",
        pr=125,
        name="for master, without all commits",
        at=_MASTER_125,
        revert=[(_MASTER_125, 5)],
        targets=_FETCH_REASON_TESTS,
        fails=_FETCH_REASON_FAILURES_BEFORE_ALL,
    ),
    # Marks no spawn as completing an action, and lets those that a test marks wait like others.
    Case(
        job="linux-build",
        pr=155,
        name="without the two effects of the change",
        replace=[
            (
                _RESOURCE_MANAGER,
                "return spawn.completesStartedAction() ? LOCAL_COMPLETING : LOCAL;",
                "return LOCAL;",
            ),
            (
                _RESOURCE_MANAGER,
                "case LOCAL_COMPLETING -> localCompletingRequests.addLast(waitingRequest);",
                "case LOCAL_COMPLETING -> localRequests.addLast(waitingRequest);",
            ),
        ],
        targets=[
            f"{_LIB}/actions:ActionsTests",
            f"{_LIB}/exec:ExecTests",
            f"{_LIB}/exec/local:ExecLocalTests",
            f"{_LIB}/sandbox:SpawnRunnerTests",
            f"{_LIB}/worker:WorkerTests",
        ],
        fails={
            "ResourceManagerTest#testRelease_localCompletingBeforeEarlierLocal": r"expected *: 1",
            "LocalSpawnRunnerTest#exec_spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns": (
                r"Argument\(s\) are different"
            ),
            "ProcessWrapperSandboxedSpawnRunnerTest#spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns": (
                r"Argument\(s\) are different"
            ),
            "WorkerSpawnRunnerTest#testExecInWorker_spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns": (
                r"Argument\(s\) are different"
            ),
            "StandaloneTestStrategyTest#xmlGeneratingSpawnDoesNotInheritTestResourceDeclarations": (
                r"expected *: LOCAL_COMPLETING"
            ),
            "StandaloneTestStrategyTest#xmlGeneratingSpawnWithLegacyMnemonicDoesNotInheritTestResourceDeclarations": (
                r"expected *: LOCAL_COMPLETING"
            ),
        },
    ),
]
