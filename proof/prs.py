"""What the dx10 integration run tests. run.py reads this file.

An empty string in HEADS leaves the tests and cases of a PR out. For a new head, make LANDING again
too, and check the PR's cases below.
"""

import dataclasses
from typing import Dict, Optional, Sequence, Tuple, Union

# dx-10.0.0-dx10 before the first merge of these PRs. It stays, because the cases take back a PR
# from here to its head.
BASE = "360174686bd18b524ac34b03db8fa9c3e8976eb7"

# The tested tree, f950c564790526590cfbdf19fdbfe0d939187cea: dx-10.0.0-dx10 @e10a13f6ad with 130, 150
# and 123 merged in this order, the way they land. This run counts for the release only if
# dx-10.0.0-dx10 has the same tree after their merges. The conflicts of 123 (DX_PATCHES.md and an
# import in WorkerModuleTest.java) are resolved by keeping both sides.
LANDING = "8c82f1b94b4edd51341b56cfb037afa635a67680"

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
    # The approved 3ba9882d01, and dx-10.0.0-dx10 @1e168b9ffe with everything merged there.
    154: "c5eb500fc95bf5f7035d1357c6593b8fd6d6f05b",
    # Contains 154. The approved dd93064a89, the same merge, and one more note in DX_PATCHES.md.
    130: "9541e297f104084a206cf9cc326b24f3909b24f7",
    132: "a3dd8d91ed8076f51aa252c5e73f6660932552b2",
    137: "868af4d480cb2839557fbc61989a308eaac24de2",
    # Stacked on 137.
    138: "e603a699146f688a12471616a49c213f85886688",
    140: "526bdcf5b63124ff1b9d8b558fd1cd90a0597d95",
    141: "82b6dc5873b8df80059357c9439cfc7b719604eb",
    144: "61bb0644932c129f5fa8265e4e27c75bdb245197",
    # Contains dx-10.0.0-dx10 with everything merged there up to 145.
    135: "98bcc75a0b583162834515b91ce042813f91895d",
    145: "0e3caaf02d10add6839ee84a5ebb3c6f56a90ae4",
    148: "f315076aee2756f21a460b2249ed139065ef13b0",
    # Stacked on 148.
    150: "864a051bd215ac793b6d3960e302175c6f3bb18e",
    # Moved to dx11, and not in LANDING.
    155: "",
    157: "ab31d3c4bc8b924bbd6a5fa8b9a68a36b0ff1c14",
    # Only bazel_downloader.cfg: the downloads of all jobs test it.
    158: "7ba1c07e99da99d90c3d5f1784a55286382ab96d",
    123: "575d1e30c216f5acb8dda34958c473817e52a21e",
}

# PRs to test, for example (140, 141) after only their heads changed. Empty: all of them.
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

# On Windows, 12 of the 19 tests took 900 s in one piece. Not for all targets, because shell tests
# can't be split.
SPLIT_ON_WINDOWS = (f"{_PY}:runfiles_test",)

# Tests that have to pass on the merged tree. No test suites: Bazel reports only the tests in them.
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
            f"{_LIB}/exec/local:LocalSpawnRunnerTest",
            f"{_LIB}/worker:WorkerTests",
        ),
        155: (
            f"{_LIB}/actions:ActionsTests",
            f"{_LIB}/exec:ExecTests",
            f"{_LIB}/exec/local:LocalSpawnRunnerTest",
            f"{_LIB}/sandbox:SmallTests",
            f"{_LIB}/sandbox:SpawnRunnerTests",
            f"{_LIB}/worker:WorkerTests",
        ),
        157: (f"{_LIB}/skyframe:LocalRepositoryLookupFunctionTest",),
    },
    "windows": {
        # Without windows_remote_test, which is manual: its Java tests can't load java_test on the base
        # either.
        134: (
            f"{_PY}:remote_worker_test",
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
            "//src/test/native/windows:file_test",
        ),
        137: _LAUNCHER_TESTS,
        138: _LAUNCHER_TESTS,
        # repository_abort_test has the tag no_windows. starlark_repository_test can't run on this
        # image, with or without the PRs: "cannot find @bazel_tools//tools/bash/runfiles:runfiles.bash".
        140: (
            f"{_LIB}/bazel/repository/decompressor:DecompressorTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
        ),
        141: (
            "//src/test/java/com/google/devtools/build/skyframe:SkyframeTests",
            f"{_LIB}/concurrent:ConcurrentTests",
            f"{_LIB}/runtime:RuntimeTests",
            f"{_LIB}/bazel/bzlmod:BzlmodTests",
            f"{_LIB}/bazel/repository:RepositoryTests",
            f"{_LIB}/bazel/repository/starlark:StarlarkTests",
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

_REPO_CONTENTS_CACHE = "RepoContentsCacheTest"
_REMOTE_REPO_CONTENTS_CACHE = "RemoteRepoContentsCacheTest"


def _tests(test_class, *names):
    return tuple(f"{test_class}#{name}" for name in names)


# The tests that each PR adds or is about, by target: these have to be in the test.xml files and not
# skipped. A target also passes if it skips a test or doesn't have it. They count in every job that
# has the target in the PR's TESTS.
MUST_RUN: Dict[int, Dict[str, Sequence[str]]] = {
    134: {
        f"{_PY}:remote_worker_test": _tests(
            "RemoteWorkerTest", "testPortCannotBeTakenByAnotherProcess", "testWorkerThatDoesNotStartFailsTheTest"
        ),
    },
    128: {
        f"{_LIB}/analysis/actions:PathMappersTest": _tests("PathMappersTest", "starlarkRule_workspaceStatusFiles"),
    },
    133: {
        f"{_LIB}/bazel/bzlmod:BzlmodTests": _tests(
            "BazelLockFileModuleTest", "updateLockfileKeepsRecordedInputOfUnknownType"
        ),
        f"{_PY}:bazel_lockfile_test": _tests("BazelLockfileTest", "testUnknownRecordedInputOfUnevaluatedExtension"),
    },
    139: {
        f"{_LIB}/rules:rules_tests": _tests(
            "RepoRecordedInputTest",
            "testParse_rejectsInvalidRepoCacheFriendlyPaths",
            "testCreateInsideWorkspace_rejectsUplevelReferences",
            "testParse_acceptsValidWorkspaceAndOutsidePaths",
        ),
    },
    124: {
        "//src/test/cpp:proc_stat_parse_test": (
            "ProcStatParse#ZombieMainThreadDiagnosis",
            "VerifyServerProcess#MainThreadExitsFirst",
        ),
    },
    129: {
        f"{_LIB}/remote:RemoteTests": (
            "RemoteExternalOverlayFileSystemTest#injectUploadedRepo_fromOtherDirectory_servedFromDisk",
            "RemoteRepoContentsCacheImplTest#addToCache_repoMovedIntoLocalCache_uploadsFiles",
        ),
        f"{_PY}:remote_repo_contents_cache_test": _tests(
            _REMOTE_REPO_CONTENTS_CACHE,
            "testFreshFetchIsMovedIntoLocalRepoContentsCache",
            "testLocalRepoContentsCacheInteraction",
        ),
    },
    125: {
        f"{_LIB}/profiler:ProfilerTests": _tests("ProfilerTest", "testLogEventBeforeFirstStart"),
        f"{_PY}:bazel_vendor_test": _tests(
            "BazelVendorTest",
            "testBuildingOutOfDateVendoredRepo",
            "testBuildingVendoredRepoWithNoFetch",
            "testBuildingVendoredRepoWithCrlfMarkerFile",
            "testProfileExplainsFetchOfOutOfDateVendoredRepo",
        ),
        f"{_PY}:remote_repo_contents_cache_test": _tests(
            _REMOTE_REPO_CONTENTS_CACHE,
            "testProfileExplainsMiss",
            "testProfileDoesNotExplainDisabledUpload",
            "testRecordedInputs_unknownType",
        ),
        f"{_PY}:repo_contents_cache_test": _tests(
            _REPO_CONTENTS_CACHE,
            "testProfileExplainsFetch",
            "testProfileExplainsFetchAfterRepoMappingChange",
            "testProfileExplainsForcedFetch",
            "testProfileExplainsWhyRepoIsNotCached",
        ),
    },
    131: {
        f"{_LIB}/skyframe:GlobsFunctionTest": _tests("GlobsFunctionTest", "testGlobs_changePruning"),
        f"{_LIB}/skyframe:GlobsValueTest": _tests(
            "GlobsValueTest", "testEquality_dependsOnMatchesButNotOnTheirOrder", "testDoesNotRetainMatches"
        ),
        f"{_LIB}/skyframe:PackageFunctionTest": _tests("PackageFunctionTest", "testGlobAfterIncrementalChange"),
    },
    154: {
        f"{_LIB}/worker:WorkerTests": (
            "SandboxedWorkerTest#destroy_deletesDirectoriesOfWorker",
            "WorkerModuleTest#buildStarting_deletesWorkerDirsOfEarlierServerOnFirstBuild",
            "WorkerModuleTest#buildStarting_leftoverThatCannotBeDeletedDoesNotKeepOthers",
        ),
    },
    130: {
        f"{_LIB}/worker:WorkerTests": (
            *_tests(
                "WorkerExecRootTest",
                "hardLinksOnlyTheJvmModulesOfTheWorker",
                "symlinksJvmModulesThatAreNotAFile",
                "hardLinksTheFileThatAWorkerFileSymlinkPointsTo",
                "keepsHardLinksForTheNextRequest",
                "replacesAWorkerFileThatARequestHasChanged",
                "keepsHardLinksForTheSameToolOfAnotherExecConfig",
                "keepsCopiedWorkerFilesForTheNextRequest",
                "doesNotKeepTheFilesOfAnEarlierWorker",
                "copiesAWorkerFileWithoutFreeHardLinks",
                "copiesAWorkerFileFromAnotherDrive",
            ),
            "WorkerFactoryTest#create_doesNotUseSandboxDirectoryOfEarlierServer",
            "WorkerFactoryTest#create_doesNotUseMultiplexSandboxDirectoryOfEarlierServer",
            "WorkerModuleTest#buildStarting_workerDoesNotGetLeftoverThatCannotBeDeleted",
        ),
        f"{_PY}:bazel_windows_symlinks_test": _tests(
            "BazelWindowsSymlinksTest",
            "testJavacWorkerStartsInWorkerSandbox",
            "testWorkerStartsIfSandboxOfEarlierServerCannotBeDeleted",
        ),
        "//src/test/native/windows:file_test": _tests(
            "WindowsFileOperationsTest", "TestCanDeleteOtherHardLinkOfMappedFile"
        ),
    },
    132: {
        f"{_LIB}/skyframe:ExternalRepositoryGlobIntegrationTest": _tests(
            "ExternalRepositoryGlobIntegrationTest",
            "deletedPackagesChanged",
            "ignoredDirectoriesChanged",
            "buildFileReplacedByDirectory",
            "heuristicallyDropNodes",
        ),
        f"{_LIB}/skyframe:GlobsFunctionTest": _tests(
            "GlobsFunctionTest",
            "testGlobs_externalRepoSkipsPackageLookupOfDirectoryWithoutBuildFile",
            "testGlobs_externalRepoBuildFileAddedLater",
            "testGlobs_externalRepoIncrementalChanges",
            "testGlobs_externalRepoUnreadableSubpackage",
        ),
        f"{_LIB}/skyframe:PackageFunctionTest": _tests(
            "PackageFunctionTest",
            "testGlobAfterChangingDeletedPackages",
            "testGlobAfterChangingIgnoredDirectories",
            "testLabelsCrossesSubpackageBoundaries_skipsLookupsForGlobResultDirectories",
            "testLabelsCrossesSubpackageBoundaries_buildFileAddedToGlobResultDirectory",
            "testLabelsCrossesSubpackageBoundaries_deletedPackagesChanged",
            "testSymlinkCycleEncounteredInGlobResultDirectory",
            "testSymlinkCycleEncounteredInGlobResultDirectory_packageAlreadyInError",
        ),
        f"{_LIB}/skyframe/packages:BazelPackageLoaderTest": _tests(
            "BazelPackageLoaderTest", "buildFileSymlinkCycleInGlobbedDirectory"
        ),
    },
    138: {
        f"{_PY}:launcher_test": _tests("LauncherTest", "testWindowsJavaLauncherNonAsciiClasspathInFlagfile"),
        "//src/tools/launcher:launcher_test": (
            "LauncherManifestTest#ResolvesNonAsciiAndEscapedKeys",
            "LauncherCodePageTest#ReadsCodePageFromManifest",
        ),
        "//src/tools/launcher/util:util_test": _tests(
            "LaunchUtilTest",
            "EncodeForJavaFlagfileTest",
            "EncodeForJavaFlagfileDoublesTrailingBackslashByte",
            "EncodeForJavaFlagfileRejectsMissingCharacters",
        ),
    },
    140: {
        f"{_LIB}/bazel/repository/decompressor:DecompressorTests": _tests(
            "DecompressorValueTest",
            "decompress_calledOnVirtualThread_extractsOnPlatformThread",
            "decompress_failure_isReportedToCaller",
            "decompress_interrupted_endsExtractionFirst",
            "decompress_runsOneExtractionPerCpu",
        ),
        f"{_LIB}/concurrent:ConcurrentTests": _tests(
            "TaskGroupTest", "fork_threadFailsToStart_closeDoesNotWaitForIt"
        ),
    },
    141: {
        "//src/test/java/com/google/devtools/build/skyframe:SkyframeTests": _tests(
            "WorkerSkyKeyComputeStateTest",
            "startOrContinueWork_whileHostThreadWaits_poolRunsOtherTasks",
            "startOrContinueWork_hostThreadInterruptedWhileWaiting_throws",
            "evaluate_whileHostThreadWaits_evaluatesOtherKeys",
            "acquireEvaluationPermit_hasOnePermitPerThreadOfTheRunningEvaluation",
        ),
        f"{_LIB}/bazel/repository/starlark:StarlarkTests": _tests(
            "StarlarkBaseExternalContextTest", "execute_noFreePermit_waitsForOne"
        ),
        # Bazel's shell tests have no class name.
        "//src/test/shell/bazel:starlark_repository_test": _tests(
            "", "test_query_with_one_loading_thread_runs_programs_in_parallel"
        ),
    },
    144: {
        f"{_LIB}/bazel/repository/starlark:StarlarkTests": _tests(
            "StarlarkRepositoryContextTest", "watchRequestsReposOfAllLabelsTogether"
        ),
        f"{_LIB}/rules:rules_tests": _tests("RepoRecordedInputTest", "testSplitIntoBatches_inputsRequestedTogether"),
        f"{_PY}:remote_repo_contents_cache_test": _tests(
            _REMOTE_REPO_CONTENTS_CACHE,
            "testReposWatchedTogetherAreFetchedInParallel",
            "testReverseDependencyDirection_watchedTogether",
        ),
    },
    135: {
        "//src/test/shell/integration:target_compatible_with_test": _tests(
            "", "test_build_event_protocol", "test_build_event_protocol_explains_incompatibility"
        ),
    },
    145: {
        f"{_TOOLCHAINS}:RegisteredToolchainsFunctionTest": _tests(
            "RegisteredToolchainsFunctionTest",
            "onlyRequestedTypeIsConfigured_typeAlias",
            "typeAliasCycleReportsError",
            "typeAliasToMissingTargetReportsToolchain",
            "typeAliasToMissingPackageReportsToolchain",
            "typeAliasToMissingPackageReportsToolchainWithKeepGoing",
            "editedTypeAliasIsFollowedAgain",
            "typeAliasChainEndingInSelectIsPreserved",
        ),
        f"{_TOOLCHAINS}:ToolchainsForTargetsTest": _tests(
            "ToolchainsForTargetsTest", "execGroups_aliasedToolchainTypes"
        ),
    },
    148: {
        f"{_PY}:remote_repo_contents_cache_test": _tests(
            _REMOTE_REPO_CONTENTS_CACHE, "testRunWithSourceDirectoryInRunfiles"
        ),
    },
    150: {
        f"{_PY}:remote_repo_contents_cache_test": _tests(
            _REMOTE_REPO_CONTENTS_CACHE, "testRunWithSourceDirectoryInRunfiles", "testSourceDirectoryInRunfiles"
        ),
        f"{_LIB}/exec:ExecTests": _tests("SymlinkTreeHelperTest", "createRunfilesSymlinks_passesTargetType"),
        # All of its tests.
        f"{_PY}:runfiles_test": _tests(
            "RunfilesTest",
            "testPythonRunfilesLibraryInBazelToolsRepo",
            "testJavaRunfilesLibraryInBazelToolsRepo",
            "testBashRunfilesLibraryInBazelToolsRepo",
            "testCppRunfilesLibraryInBazelToolsRepo",
            "testRunfilesLibrariesFindRunfilesWithoutEnvvars",
            "testRunfilesLibrariesFindRunfilesWithRunfilesManifestEnvvar",
            "testRunfilesLibrariesFindRlocationpathExpansion",
            "testRunfilesDirectoryIncrementalityEnableRunfilesFlippedOn",
            "testRunfilesDirectoryIncrementalityEnableRunfilesFlippedOff",
            "testRunfilesDirectoryIncrementalityNoBuildRunfileLinksEnableRunfilesFlippedOn",
            "testRunfilesDirectoryIncrementalityNoBuildRunfileLinksEnableRunfilesFlippedOff",
            "testRunfilesDirectoryIncrementalityEnableRunfilesFlippedOnRun",
            "testRunfilesDirectoryIncrementalityEnableRunfilesFlippedOffRun",
            "testRunfilesDirectoryIncrementalityNoBuildRunfileLinksEnableRunfilesFlippedOnRun",
            "testRunfilesDirectoryIncrementalityNoBuildRunfileLinksEnableRunfilesFlippedOffRun",
            "testTestsRunWithNoBuildRunfileLinksAndNoEnableRunfiles",
            "testWrappedShBinary",
            "testWrappedJavaBinary",
            "testWorkerToolWithRunfilesOnlyInCache",
        ),
    },
    155: {
        f"{_LIB}/actions:ActionsTests": _tests("ResourceManagerTest", "testRelease_localCompletingBeforeEarlierLocal"),
        f"{_LIB}/exec/local:LocalSpawnRunnerTest": _tests(
            "LocalSpawnRunnerTest", "exec_spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns"
        ),
        f"{_LIB}/sandbox:SpawnRunnerTests": _tests(
            "ProcessWrapperSandboxedSpawnRunnerTest", "spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns"
        ),
        f"{_LIB}/worker:WorkerTests": _tests(
            "WorkerSpawnRunnerTest",
            "testExecInWorker_spawnCompletesStartedAction_goesAheadOfOtherLocalSpawns",
        ),
    },
    123: {
        f"{_LIB}/bazel:BazelRepositoryModuleTest": _tests(
            "BazelRepositoryModuleTest",
            "fullDisk_repoContentsCacheStillFreesSpace",
            "disabledRepoContentsCache_leasesTheEntriesLinkedInEarlierCommands",
            "disabledRepoContentsCache_marksTheEntriesUsedByAnalysis",
        ),
        f"{_LIB}/runtime:RuntimeTests": _tests(
            "BlazeCommandDispatcherTest",
            "idleTasks_keptIfAModuleAbortsTheCommand",
            "idleTasks_keptIfTheCommandFailsOnceTheModulesAreSetUp",
            "idleTasks_keptIfPackageLoadingIsInterrupted",
            "idleTasks_keptIfTheMainRepoMappingIsInterrupted",
            "idleTasks_droppedIfTheOptionsAreInvalid",
        ),
        f"{_LIB}/bazel/repository/cache:RepositoryCacheTests": _tests(
            "LocalRepoContentsCacheTest",
            "gc_deletesTheTrashOfAnInterruptedGcFirst",
            "gc_maxSizeKeepsAnEntryItCannotMoveAndDeletesTheNextOne",
            "gc_keepsAnEntryItCannotMoveWhileAnotherServerDeletesTheTrash",
            "startCommand_leasesLinkedEntriesInTheCacheOfAnEarlierPath",
            "startCommand_ignoresTheCacheOfAnEarlierPathThatBecameInaccessible",
            "startCommand_marksLinkedEntriesAsUsedAfterTheMachineWasSuspended",
            "startCommand_recordsAQueryAgainAfterThatFailed",
            "startCommand_refreshesAnEntryAgainAfterThatFailed",
            "endCommand_marksLinkedEntriesAsUsedAfterALongCommand",
            "useLinkedEntry_leasesAnEntryInAnotherCache",
            "useLinkedEntry_usesAnEntryInAnotherCacheThatCannotBeLocked",
            "freeSpace_deletesLeastRecentlyUsedUntilEnoughIsFree",
            "freeSpace_deletesTheTrashBeforeAnyEntry",
            "freeSpace_freesTheSpaceOfEachEntryBeforeTheNext",
            "freeSpace_keepsAnEntryAQueryUsedSinceItWasListed",
            "freeSpace_keepsAnEntryForTwoHoursAfterTheLastCommandThatUsedIt",
            "freeSpace_keepsAnEntryForTwoHoursAfterTheLastQueryThatUsedIt",
            "freeSpace_keepsAnEntryItCannotMoveAndDeletesTheNextOne",
            "freeSpace_keepsEntriesWhileEnoughIsFree",
            "freeSpace_keepsLeasedEntriesAndDeletesTheNextOnes",
            "freeSpace_keepsRecentlyUsedEntriesEvenIfTooLittleIsFree",
            "freeSpace_keepsTheSpaceFreeWhileOtherProcessesUseIt",
            "freeSpace_leavesItToAServerThatIsFreeingSpace",
            "freeSpace_ordersEntriesByTheirLastUseInAnyCommand",
            "freeSpace_skipsAHashDirectoryItCannotRead",
            "missingSpace_doesNotErodeWithConcurrentWrites",
            "missingSpace_isZeroOnceEnoughIsFree",
            "usableSpaceOf_tellsAFullDiskFromUnknownSpace",
        ),
        f"{_LIB}/worker:WorkerTests": _tests("WorkerModuleTest", "repoContentsMoved_destroysIdleWorkers"),
        f"{_LIB}/bazel/repository:RepositoryTests": _tests(
            "RepositoryDelegatorTest", "repoLinkedToAnotherDirectory_postsRepoContentsMovedEvent"
        ),
        f"{_PY}:repo_contents_cache_test": _tests(
            _REPO_CONTENTS_CACHE,
            "testGc_minFreeSpace",
            "testGc_minFreeSpace_afterTheRepoOfAStarlarkFlagWasNotFetched",
            "testWorkerRestartedAfterItsRepoWasDeleted",
            "testWorkerRestartedAfterItsRepoWasFetchedAgain",
        ),
    },
}

# These skip themselves on the system of the job.
SKIPPED: Dict[str, Sequence[str]] = {
    "linux": ("WorkerExecRootTest#copiesAWorkerFileFromAnotherDrive",),
    "windows": ("RemoteRepoContentsCacheTest#testFreshFetchIsMovedIntoLocalRepoContentsCache",),
}

# Failures that one PR causes on the merged tree, as test -> (PR, regex). They count against that
# PR, but not against others with the same test target.
KNOWN: Dict[str, Tuple[int, str]] = {}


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
            f"{_LIB}/exec/local:LocalSpawnRunnerTest",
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
