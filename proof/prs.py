"""What the dx11 integration run tests. run.py reads this file.

This version tests what the dry run 51187813064 of dx-release.yml leaves out at the same commit: see TESTS.

An empty string in HEADS leaves the tests and cases of a PR out. To add a PR: merge it into
test-dx11-integration, then set LANDING and add it to HEADS, TESTS and MUST_RUN. run.py stops at once if
a head isn't in LANDING or if a target doesn't have a test that MUST_RUN names. check_targets.py finds the
latter without a build.
"""

import dataclasses
from typing import Dict, Optional, Sequence, Tuple, Union

# dx-10.0.0-dx10 before 150. With 150 its tree is 014fe0d4685ed53eac6d680d50d5f4520aa3a883.
BASE = "6ee9013a8a3664c5e4f8d3752c146f7ad98c3782"

# The tested commit: dx-10.0.0-dx11.
LANDING = "a1586abbcad814511b6a7e79cd6b18d3fb6240aa"

# In merge order. Review and proof of each: see bazel-10.0.0-dx11.md in the plans.
HEADS = {
    150: "864a051bd215ac793b6d3960e302175c6f3bb18e",
    # Contains 150.
    146: "d2c5f60d14208152503c28b27f33c15879113bf0",
    162: "82ca7b8d40a62e7de3800847ae07e6781ac8523d",
    164: "980eeff4023911a7660eb1b0f782fce1714031d8",
    153: "47a892f0a25ba3dade36ebabd14c01826dd12f31",
    147: "d64b2e56898f40968f1b8a74f6efb1ba1a078e0e",
    155: "a2c3f0518b4f2510382c0e052b64c26687150eb6",
    163: "054482a061ef5aacfe07e5be8af8f323abf42fee",
    149: "b37ffa6a9771efcf12a10cdb9c1fd8274607f0aa",
    172: "47e29cbd57c7ba86c89ff387440ac9c5ab6f2537",
    176: "a6f67470330c35c4116d1105553a5c8eb162ea40",
    177: "ebfeb037f055af36f43e336ad10126e404db364d",
    126: "66dfb9fd12bed50616777946ba603d06250da7c9",
    178: "e83dad8d703582680faf786f77a6a43a83d7109c",
    171: "9eeee512ec5f5fd853ba208faad2200cf92cdf40",
    179: "444ba614d9b7f4833b49d4c3086fd5c7f8851e9b",
    184: "e59c86511c8d4b746b68ad3663f64c291cc087a7",
    169: "65d955f1fd37d3a319283af323d97f53174a568b",
    168: "073acff58660257b8fef240c4a383cec0a7efe1e",
    174: "7b3c2fd5b85504594024545563e053d1b0b54cdd",
    182: "af08d15be9e54e5be54f19ddd2e257f9e671bab6",
    183: "251b716139a09b0195effbcc7a53d4f1d015f36e",
    173: "8e84b09379d052b09aaeb5bfc4e6c4d2da90661e",
    180: "45e85b77a1dc8a1a560647db61d0d4e388186201",
    181: "e3400f8cd895ed085eb76f16a90a10c5dde6a02d",
    187: "c68b7ba3a986dae0341d3d25c9ba0273a21c48be",
    186: "e4bcad5535c2a1afe004761fbcac009e7f208e25",
    175: "1daa8c14b637ffc21f3d08018cda700108bdee03",
    188: "ce4fe47c3314536ce838bbd14286b03bfc9ad77d",
    189: "9c9e5c2b3514a95ea2f9066979d21e31469903c6",
    # Stands for all of the stack 123, 156, 166, 170 and 143.
    123: "fd7eddb6028c9b5c814968c650f6b7ddbccf1178",
}

# PRs to test, for example (146, 155) after only their heads changed. Empty: all of them.
ONLY: Tuple[int, ...] = ()

# PRs whose cases below already ran at the heads above.
CASES_DONE: Tuple[int, ...] = ()

# Everything here has to build on the merged tree, by job. One PR can change what another one's
# tests use, and most of these targets aren't in TESTS.
BUILDS: Dict[str, Sequence[str]] = {
    "linux-build": ("//src/test/java/...", "//src/test/cpp/..."),
}

_LIB = "//src/test/java/com/google/devtools/build/lib"
_PY = "//src/test/py/bazel"
_SHELL = "//src/test/shell"

# On Windows, 12 of the 19 tests took 900 s in one piece. Not for all targets, because shell tests
# can't be split.
SPLIT_ON_WINDOWS = (f"{_PY}:runfiles_test",)

# Targets of which a job runs only some tests, as target -> --test_filter.
FILTERS: Dict[str, Dict[str, str]] = {
    # The target has the tag no_windows, but the error that 178 keeps has its own code on Windows.
    "windows": {f"{_LIB}/vfs:VfsTests": "JavaIoFileSystemTest#testCreateDirectory_unexpectedErrorKeepsItsReason"},
}

# The Java tests of a PR, on every system unless a job leaves them out below. Bazel's own CI runs all of
# them on Windows too, apart from those with the tag no_windows.
_JAVA: Dict[int, Sequence[str]] = {
    150: (
        f"{_LIB}/exec:ExecTests",
        f"{_LIB}/exec/local:LocalSpawnRunnerTest",
        f"{_LIB}/worker:WorkerTests",
    ),
    146: (
        f"{_LIB}/exec:ExecTests",
        f"{_LIB}/analysis/actions:SymlinkTreeActionTest",
        f"{_LIB}/worker:WorkerTests",
    ),
    162: (
        f"{_LIB}/actions:ActionsTests",
        f"{_LIB}/dynamic:DynamicSpawnStrategyTest",
        f"{_LIB}/remote:RemoteTests",
        f"{_LIB}/remote:BuildWithoutTheBytesIntegrationTest",
        f"{_LIB}/skyframe:RewoundActionOutputsTest",
    ),
    164: (f"{_LIB}/remote:RemoteTests",),
    153: (
        f"{_LIB}/analysis/starlark:UnresolvedSymlinkActionTest",
        f"{_LIB}/remote:RemoteTests",
    ),
    147: (
        f"{_LIB}/actions:ActionsTests",
        f"{_LIB}/actions/cache:ActionCacheTests",
        f"{_LIB}/rules/cpp:CcCommonTest",
        f"{_LIB}/skyframe:LateDiscoveredInputsTest",
        f"{_LIB}/skyframe:TimestampBuilderTest",
        # 147 changes the format of this cache.
        f"{_LIB}/skyframe:TimestampBuilderWithCompactPersistentActionCacheTest",
    ),
    155: (
        f"{_LIB}/actions:ActionsTests",
        f"{_LIB}/exec:ExecTests",
        f"{_LIB}/exec/local:LocalSpawnRunnerTest",
        f"{_LIB}/worker:WorkerTests",
    ),
    163: (f"{_LIB}/exec:ExecTests",),
    149: (
        f"{_LIB}/analysis/starlark:StarlarkAttrTransitionProviderTest",
        f"{_LIB}/analysis/starlark:StarlarkRuleTransitionProviderTest",
        "//src/test/java/net/starlark/java/eval:EvalTests",
    ),
    172: (
        f"{_LIB}/remote/merkletree:merkletree",
        f"{_LIB}/skyframe:ArtifactFunctionTest",
        f"{_LIB}/skyframe:RecursiveFilesystemTraversalFunctionTest",
    ),
    176: (f"{_LIB}/rules:rules_tests",),
    177: (f"{_LIB}/analysis/config:BuildConfigurationFunctionTest",),
    126: (f"{_LIB}/bazel/bzlmod:BzlmodTests",),
    178: (f"{_LIB}/vfs:VfsTests",),
    179: (f"{_LIB}/worker:WorkerTests",),
    184: (
        f"{_LIB}/sandbox:SmallTests",
        f"{_LIB}/worker:WorkerTests",
    ),
    169: (f"{_LIB}/remote:RemoteTests",),
    168: (
        f"{_LIB}/analysis:BuildViewTest",
        f"{_LIB}/analysis:OutputGroupProviderTest",
        f"{_LIB}/analysis:TopLevelArtifactHelperTest",
        f"{_LIB}/buildtool:OutputArtifactConflictTest",
        f"{_LIB}/query2/cquery:FilesOutputFormatterCallbackTest",
        f"{_LIB}/remote:RemoteTests",
        f"{_LIB}/skyframe:SequencedSkyframeExecutorTest",
    ),
    174: (
        f"{_LIB}/bazel/bzlmod:BzlmodTests",
        f"{_LIB}/bazel/repository/downloader:DownloaderTestSuite",
    ),
    173: (
        f"{_LIB}/exec:ExecTests",
        f"{_LIB}/remote:RemoteCircuitBreakerRecoveryIntegrationTest",
        f"{_LIB}/remote:RemoteTests",
        f"{_LIB}/remote/common:common",
        f"{_LIB}/remote/http:http",
        f"{_LIB}/remote/zstd:zstd",
    ),
    180: (f"{_LIB}/remote:RemoteTests",),
    181: (
        f"{_LIB}/remote:RemoteTests",
        f"{_LIB}/remote/grpc:grpc",
    ),
    187: (
        f"{_LIB}/remote:RemoteTests",
        f"{_LIB}/remote/zstd:zstd",
    ),
}


def _with_java(others: Dict[int, Sequence[str]]) -> Dict[int, Sequence[str]]:
    return {pr: (*targets, *others.get(pr, ())) for pr, targets in _JAVA.items()}


_REMOTE = f"{_LIB}/remote:RemoteTests"
_REPOSITORY = f"{_LIB}/bazel/repository"
_REPO_CONTENTS_CACHE_PY = f"{_PY}:repo_contents_cache_test"

# Tests that have to pass on the merged tree. No test suites: Bazel reports only the tests in them.
TESTS: Dict[str, Dict[int, Sequence[str]]] = {
    "linux": _with_java(
        {
            150: (
                f"{_PY}:remote_repo_contents_cache_test",
                f"{_PY}:runfiles_test",
            ),
            146: (
                f"{_PY}:remote_repo_contents_cache_test",
                f"{_PY}:runfiles_test",
            ),
            162: (f"{_PY}:remote_repo_contents_cache_rewinding_test",),
            155: (f"{_LIB}/sandbox:SpawnRunnerTests",),
            163: (f"{_SHELL}/bazel:path_mapping_test",),
            149: (f"{_SHELL}/integration:starlark_configurations_test",),
            177: (
                f"{_SHELL}/integration:platform_based_flags_test",
                f"{_SHELL}/integration:flags_scoping_integration_tests",
            ),
            169: (
                f"{_PY}:remote_repo_contents_cache_test",
                f"{_PY}:remote_repo_contents_cache_rewinding_test",
            ),
            168: (
                f"{_SHELL}/bazel/remote:build_without_the_bytes_test",
                f"{_SHELL}/integration:build_event_stream_test",
                f"{_SHELL}/integration:test_test",
            ),
        }
    )
    # These targets have the tag no_windows.
    | {
        182: (f"{_SHELL}/bazel:bazel_coverage_sh_test",),
        183: (f"{_LIB}/buildeventservice:BazelBuildEventServiceModuleTest",),
    },
    "windows": _with_java(
        {
            150: (
                f"{_PY}:remote_repo_contents_cache_test",
                f"{_PY}:runfiles_test",
            ),
            146: (
                f"{_PY}:bazel_windows_symlinks_test",
                f"{_PY}:remote_repo_contents_cache_test",
                f"{_PY}:runfiles_test",
            ),
            169: (f"{_PY}:remote_repo_contents_cache_test",),
        }
    )
    # On other systems, these targets have none of their tests.
    | {
        171: (
            f"{_LIB}/windows:windows-tests",
            "//src/test/native/windows:process_test",
        ),
    },
    # The jobs of this run. The two above were in earlier ones, and the dry run has most of their targets.
    # The target has the tag no_windows.
    "linux-client": {189: (f"{_SHELL}/integration:client_test",)},
    # On other systems, these targets have none of their tests.
    "windows-native": {
        171: (
            f"{_LIB}/windows:windows-tests",
            "//src/test/native/windows:process_test",
        ),
    },
    # Every PR with tests of its own in RemoteTests.
    "windows-remote": {pr: (_REMOTE,) for pr in (162, 164, 153, 173, 180, 181, 187, 188)}
    | {pr: (_REMOTE, f"{_PY}:remote_repo_contents_cache_test") for pr in (169, 175)},
    "windows-repository": {
        186: (f"{_REPOSITORY}:RepositoryTests", f"{_REPOSITORY}/starlark:StarlarkTests"),
        123: (
            f"{_REPOSITORY}:RepositoryTests",
            f"{_REPOSITORY}/cache:RepositoryCacheTests",
            f"{_LIB}/bazel:BazelRepositoryModuleTest",
            f"{_LIB}/runtime:RuntimeTests",
        ),
        126: (f"{_LIB}/bazel/bzlmod:BzlmodTests",),
        174: (f"{_REPOSITORY}/downloader:DownloaderTestSuite",),
    },
    # These start the built Bazel.
    "windows-repository-py": {
        123: (_REPO_CONTENTS_CACHE_PY, f"{_PY}:bazel_vendor_test"),
    },
}

_REMOTE_REPO_CONTENTS_CACHE = "RemoteRepoContentsCacheTest"


def _tests(test_class, *names):
    return tuple(f"{test_class}#{name}" for name in names)


# The tests that each PR adds or changes, by target: these have to be in the test.xml files and not
# skipped. A target also passes if it skips a test or doesn't have it. They count in every job that
# has the target in the PR's TESTS.
MUST_RUN: Dict[int, Dict[str, Sequence[str]]] = {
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
    146: {
        f"{_LIB}/exec:ExecTests": (
            *_tests(
                "RunfilesTreeUpdaterTest",
                "copies_changedTargetPath_isCopied",
                "copies_editThatKeepsSizeAndModificationTime_isCopied",
                "copies_failureNotCausedByFileInUse_isNotRetried",
                "copies_fileThatIsNowExpectedToBeEmpty_isReplaced",
                "copies_junctionToFileThatWasMissing_isReplaced",
                "copies_missingDirectoryOrUnresolvedSymlink_isOnlyUpdatedOnce",
                "copies_missingFile_isCopiedForSpawnThatWaitedForUpdate",
                "copies_missingFile_isCopiedOnceItExistsInTheSameCommand",
                "copies_missingSourceDirectory_isOnlyUpdatedOnce",
                "copies_modifiedCopy_isReplaced",
                "copies_outdatedCopyInUse_isReplacedAfterRelease",
                "copies_outdatedCopyStillInUse_fails",
                "copies_unchangedCopyInUse_isKept",
                "copies_unchangedTree_isNotTouched",
                "copies_unchangedTree_isOnlyReadOnce",
                "switchFromCopiesToSymlinks",
                "switchFromCopiesToSymlinks_directoryInUse_isKept",
                "switchFromCopiesToSymlinks_fileInUse_isFinishedByNextUpdate",
                "switchFromSymlinksToCopies",
                "symlinks_unchangedTree_keepsSymlinks",
                "treeStamp_isDeletedByFailedUpdate",
                "treeStamp_isDeletedByUpdate",
            ),
            *_tests(
                "SymlinkTreeStrategyTest",
                "withOutputService",
                "withoutOutputService",
            ),
        ),
        f"{_LIB}/worker:WorkerTests": _tests(
            "WorkerModuleTest",
            "runfilesTreeInUse_destroysIdleWorkers",
        ),
        f"{_PY}:bazel_windows_symlinks_test": _tests(
            "BazelWindowsSymlinksTest",
            "testChangedRunfileOfWorkerIsOnlyInCache",
            "testCopiedRunfileAfterChangeOfBuildRunfileLinks",
            "testEditOfCopiedRunfile",
            "testEditOfCopiedRunfileInUseByIdleWorker",
            "testRunfilesAfterChangeOfWindowsEnableSymlinks",
        ),
    },
    162: {
        f"{_LIB}/actions:ActionsTests": _tests(
            "ActionOutputDirectoryHelperTest",
            "invalidateTreeArtifactDirectoryCreation_invalidatesSubdirectories",
        ),
        f"{_LIB}/dynamic:DynamicSpawnStrategyTest": _tests(
            "DynamicSpawnStrategyTest",
            "localBranchFails_remoteBranchIsDoneBeforeFailureIsReported",
            "remoteBranchFails_localBranchIsDoneBeforeFailureIsReported",
        ),
        f"{_LIB}/remote:BuildWithoutTheBytesIntegrationTest": _tests(
            "BuildWithoutTheBytesIntegrationTest",
            "actionRewinding_rewoundActionFailsWithPartialOutput",
        ),
        f"{_LIB}/remote:RemoteTests": (
            *_tests(
                "RemoteActionInputFetcherTest",
                "rewoundActionOutput_deletedTreeWithSubdirectory_redownloaded",
                "rewoundActionOutput_localDeletedAndConsumedThroughSymlinkArtifact_redownloaded",
                "rewoundActionOutput_localDeletedAndNotInCache_lost",
            ),
            *_tests(
                "RemoteRewoundActionSynchronizerTest",
                "prepareOutputsForDeletion_cancelsTaskRegisteredWhileRewound",
            ),
        ),
        f"{_LIB}/skyframe:RewoundActionOutputsTest": _tests(
            "RewoundActionOutputsTest",
            "actionFailsWithoutRewinding_partialOutputKept",
            "rewoundActionFails_partialOutputCannotBeDeleted_stopsBuildWithKeepGoing",
            "rewoundActionFails_partialOutputDeleted",
            "rewoundActionFails_partialOutputDeletedAfterUploadHasEnded",
            "rewoundActionFails_partialTreeDeleted",
            "rewoundActionInterrupted_partialOutputCannotBeDeleted_buildInterrupted",
            "rewoundActionLosesInput_partialOutputDeletedBeforeInputIsRecreated",
        ),
    },
    164: {
        f"{_LIB}/remote:RemoteTests": _tests(
            "RemoteSpawnCacheTest",
            "pathMappedActionWithLostCacheHitIsNotRetainedForRewinding",
            "rewindingAwaitsReuseOfOutputsByOtherPathMappedAction",
            "rewoundPathMappedActionDoesNotReuseItsOwnDeletedOutputs",
            "uploadedPathMappedActionIsNotRetainedForRewinding",
        ),
    },
    153: {
        f"{_LIB}/analysis/starlark:UnresolvedSymlinkActionTest": _tests(
            "UnresolvedSymlinkActionTest",
            "testEmulatedSymlink_sameLinkBeforeAndAfterTargetIsCreated",
        ),
        f"{_LIB}/remote:RemoteTests": (
            *_tests(
                "RemoteExecutionServiceTest",
                "downloadOutputs_emulatedSymlinksToExistingFile_linkOnlyIfDeclared",
            ),
            *_tests(
                "RemoteSpawnCacheTest",
                "pathMappedActionWithRelativeSymlinkIsDeduplicatedWithEmulatedSymlinks",
                "pathMappedActionWithSymlinkToExistingFileIsDeduplicatedWithEmulatedSymlinks",
                "pathMappedActionWithSymlinksInTreeOutputIsDeduplicatedWithEmulatedSymlinks",
            ),
        ),
    },
    147: {
        f"{_LIB}/actions:ActionsTests": _tests(
            "ActionCacheCheckerTest",
            "updateActionCache_discoversInputs_separatesSchedulingDepDiscoveredInputs",
        ),
        f"{_LIB}/actions/cache:ActionCacheTests": _tests(
            "CompactPersistentActionCacheTest",
            "testSchedulingDepDiscoveredInputPathsRoundTrip",
        ),
        f"{_LIB}/rules/cpp:CcCommonTest": _tests(
            "CcCommonTest",
            "getDiscoveredSchedulingDepsFromIncludeScanning_filtersNonSchedulingLeaves",
            "validateInclusions_returnsDeclaredHeadersIncludingSystemIncludeDirs",
        ),
        f"{_LIB}/skyframe:LateDiscoveredInputsTest": _tests(
            "LateDiscoveredInputsTest",
            "inputsDiscoveredAfterExecution_actionOutputFilesClosed",
        ),
        f"{_LIB}/skyframe:TimestampBuilderTest": _tests(
            "TimestampBuilderTest",
            "discoveredInputLost_rewindsCorrectly",
            "discoveredSchedulingDependencies_notRequestedIndividually",
            "schedulingDependenciesFromActionCache_notRequestedIndividually",
            "schedulingDependenciesFromActionCache_removedFromSchedulingDeps_addsDirectEdge",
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
        f"{_LIB}/exec:ExecTests": _tests(
            "StandaloneTestStrategyTest",
            "xmlGeneratingSpawnDoesNotInheritTestResourceDeclarations",
            "xmlGeneratingSpawnWithLegacyMnemonicDoesNotInheritTestResourceDeclarations",
        ),
    },
    163: {
        f"{_LIB}/exec:ExecTests": _tests(
            "SpawnStrategyResolverTest",
            "pathMappedNoRemoteSpawn_onlyRemote_errorNamesLocalStrategy",
            "pathMappedNoSandboxSpawn_errorDoesNotSuggestSandboxedStrategy",
            "pathMappedNoSandboxSpawn_onlySandboxed_errorNamesLocalStrategy",
            "pathMappedSpawnWithoutWorkerSupport_onlyWorker_errorNamesLocalStrategy",
            "pathMappedSpawn_noAvailableStrategies_errorNamesLocalStrategy",
            "pathMappedSpawn_onlyLocal_errorNamesStrategyAndPathMappingFlags",
            "pathMappedSpawn_skipsLocal",
            "unmappedSpawn_errorDoesNotNamePathMappingFlag",
        ),
        f"{_SHELL}/bazel:path_mapping_test": _tests(
            "",
            "test_path_stripping_no_sandbox_fails",
        ),
    },
    149: {
        f"{_LIB}/analysis/starlark:StarlarkAttrTransitionProviderTest": _tests(
            "StarlarkAttrTransitionProviderTest",
            "analysisTestTransitionsDifferByPackageOfTheirSettings",
            "deserializedAttributeTransitionCanLookUpItsSettings",
            "transitionCannotReadPrivateAttributeByNativeName",
            "transitionsDifferByOrderOfDictTheyRead",
            "transitionsDifferOnlyByAttributesTheyRead",
        ),
        f"{_LIB}/analysis/starlark:StarlarkRuleTransitionProviderTest": _tests(
            "StarlarkRuleTransitionProviderTest",
            "modulesSharingTransitionFunction_setOptionToTheirOwnLabel",
            "modulesSharingTransitionFunction_setTheirOwnSetting",
            "transitionsDifferByOrderOfDictTheyRead",
            "transitionsDifferOnlyByAttributesTheyRead",
        ),
        "//src/test/java/net/starlark/java/eval:EvalTests": _tests(
            "FunctionTest",
            "getParameterFields_nullIfParameterEscapes",
            "getParameterFields_onlyDirectReads",
        ),
    },
    172: {
        f"{_LIB}/remote/merkletree:merkletree": _tests(
            "MerkleTreeComputerTest",
            "sourceDirectoriesWithSameContents_reportTheirOwnMissingInputs",
        ),
        f"{_LIB}/skyframe:ArtifactFunctionTest": _tests(
            "ArtifactFunctionTest",
            "sourceDirectoriesWithSameContents_haveEqualMetadata",
            "sourceDirectoryAndItsOnlySubdirectory_haveDifferentMetadata",
            "sourceDirectoryWithSymlinkToOutsideEmptyDirectory_hasMetadata",
        ),
        f"{_LIB}/skyframe:RecursiveFilesystemTraversalFunctionTest": _tests(
            "RecursiveFilesystemTraversalFunctionTest",
            "testTraversalOfSymlinkToDirectoryWithEmptyDirectoryNodes",
        ),
    },
    176: {
        f"{_LIB}/rules:rules_tests": _tests(
            "RepoRecordedInputTest",
            "testParse_rejectsInvalidRepoCacheFriendlyPaths",
        ),
    },
    177: {
        f"{_LIB}/analysis/config:BuildConfigurationFunctionTest": _tests(
            "BuildConfigurationFunctionTest",
            "aliasedHostPlatformInLegacyHeuristic_hashesOnlyOtherExecPlatforms",
            "defaultHostPlatformInLegacyHeuristic_keepsBareExecOutputDirectory",
        ),
    },
    126: {
        f"{_LIB}/bazel/bzlmod:BzlmodTests": _tests(
            "ModuleFileFunctionTest",
            "testSingleVersionOverridePatches_absentPatch",
            "testSingleVersionOverridePatches_requestsModuleFileOnce",
        ),
    },
    178: {
        f"{_LIB}/vfs:VfsTests": _tests(
            "JavaIoFileSystemTest",
            "testCreateDirectory_unexpectedErrorKeepsItsReason",
        ),
    },
    171: {
        f"{_LIB}/windows:windows-tests": _tests(
            "WindowsProcessesTest",
            "testErrorOfReadIsKeptWhileOtherThreadAsksForAvailableBytes",
            "testErrorOfWriteIsKeptWhileOtherThreadWaits",
            "testGetExitCodeClearsErrorOfEarlierCall",
        ),
        "//src/test/native/windows:process_test": _tests("ProcessTest", "TerminateDuringWaitFor"),
    },
    179: {
        f"{_LIB}/worker:WorkerTests": _tests(
            "ErrorMessageTest",
            "testErrorMessageWithMissingLogFile",
            "testErrorMessageWithUnreadableLogFile",
        ),
    },
    184: {
        f"{_LIB}/worker:WorkerTests": _tests(
            "WorkerModuleTest",
            "buildStarting_manyLeftovers_areNotDeletedByCaller",
        ),
    },
    169: {
        f"{_LIB}/remote:RemoteTests": (
            *_tests("RemoteActionInputFetcherTest", "prefetchFiles_keptRepoFileWithWrongContents_downloadedAgain"),
            *_tests(
                "RemoteExternalOverlayFileSystemTest",
                "injectRemoteRepo_afterCommandWithoutCache_keepsDownloadedFilesInUse",
                "injectRemoteRepo_afterFailedPrefetchAndFetch_keepsDownloadedFilesInUse",
                "injectRemoteRepo_afterInterruptedPrefetch_keepsDownloadedFilesInUse",
                "injectRemoteRepo_otherContentsInNextCommand_deletesDownloadedFiles",
                "injectRemoteRepo_sameContentsAfterFetch_deletesFetchedFiles",
                "injectRemoteRepo_sameContentsAfterMaterialization_deletesAddedFiles",
                "injectRemoteRepo_sameContentsAfterReplacementWithSymlink_deletesSymlink",
                "injectRemoteRepo_sameContentsInNextCommand_deletesAddedFiles",
                "injectRemoteRepo_sameContentsInNextCommand_keepsAddedFileInUse",
                "injectRemoteRepo_sameContentsInNextCommand_keepsDownloadedFilesInUse",
            ),
        ),
    },
    168: {
        f"{_LIB}/analysis:TopLevelArtifactHelperTest": _tests(
            "TopLevelArtifactHelperTest",
            "contextForTestedTarget_addsDefaultOutputGroup",
            "contextForTestedTarget_defaultOutputGroupRequested_unchanged",
        ),
        f"{_LIB}/buildtool:OutputArtifactConflictTest": _tests(
            "OutputArtifactConflictTest",
            "testedTargetHasConflictInDefaultOutputs_otherOutputGroupRequested_targetFails",
        ),
        f"{_SHELL}/bazel/remote:build_without_the_bytes_test": _tests(
            "",
            "test_alias_of_test_with_output_groups_no_skymeld",
            "test_alias_of_test_with_output_groups_skymeld",
        ),
        f"{_SHELL}/integration:test_test": _tests(
            "",
            "test_default_output_group_built_for_tested_targets_only_no_skymeld",
            "test_default_output_group_built_for_tested_targets_only_skymeld",
            "test_default_output_group_not_built_for_untested_targets_by_kind_of_test",
            "test_default_output_group_of_aspect_not_built_for_tested_target",
            "test_output_groups_with_build_tests_only",
            "test_reported_output_groups_of_tested_and_untested_targets",
            "test_validation_failure_of_untested_target_with_output_groups",
        ),
    },
    174: {
        f"{_LIB}/bazel/repository/downloader:DownloaderTestSuite": (
            *_tests("HttpConnectorTest", "badHost_failsWithoutWaiting"),
            *_tests(
                "HttpDownloaderTest",
                "downloadAndRead_missingFilesDoNotTriggerDnsBackoff",
                "downloadAndRead_retriesEveryUrlAfterAnUnknownHost",
                "downloadAndRead_unknownHostHonorsConfiguredRetryLimits",
                "downloadAndRead_unknownMirrorOfMissingFile_failsWithoutWaiting",
                "download_unknownHostFallsBackWithoutWaiting",
                "download_unknownHostWithRetryableFailure_waitsOnlyOnce",
                "download_unknownHostWithoutWait_keepsDownloadManagerRetries",
                "download_unknownMirrorOfMissingFile_retriesMirror",
            ),
        ),
    },
    182: {
        f"{_SHELL}/bazel:bazel_coverage_sh_test": _tests("", "test_bep_has_combined_report_only_if_it_was_built"),
    },
    183: {
        f"{_LIB}/buildeventservice:BazelBuildEventServiceModuleTest": _tests(
            "BazelBuildEventServiceModuleTest",
            "testBeforeSecondCommand_profileUploadedBeforeItIsOverwritten",
        ),
    },
    173: {
        f"{_LIB}/exec:ExecTests": _tests(
            "SpawnRunnerTest",
            "prefetchInputsAndWait_localError_doesNotRetryBuild",
            "prefetchInputsAndWait_missingBlobOfUnknownInput_retriesBuild",
        ),
        f"{_LIB}/remote:RemoteTests": (
            *_tests("GrpcCacheClientTest", "compressedDownloadFailsWhenDataIsNotCompressed"),
            *_tests(
                "RemoteActionInputFetcherTest",
                "prefetchFiles_corruptedBlob_reportsLostInputs",
                "prefetchFiles_corruptedBlobs_warnsOnce",
                "prefetchFiles_expiredDeadlines_warnsOnce",
                "prefetchFiles_localDiskFull_keepsError",
                "prefetchFiles_permissionDenied_keepsError",
                "prefetchFiles_unavailableCache_reportsLostInputsAndCauseOnce",
                "prefetchFiles_unreachableHttpCache_reportsLostInputs",
            ),
        ),
        f"{_LIB}/remote:RemoteCircuitBreakerRecoveryIntegrationTest": _tests(
            "RemoteCircuitBreakerRecoveryIntegrationTest",
            "transientFailure_withRetries_downloadsInput",
            "unavailableCache_recreatesInputAndReportsCause",
        ),
        f"{_LIB}/remote/common:common": _tests("BulkTransferExceptionTest", "shouldLimitTheNumberOfMessages"),
        f"{_LIB}/remote/http:http": _tests("HttpCacheClientTest", "downloadWithWrongContentEncoding_isCorrupt"),
    },
    180: {
        f"{_LIB}/remote:RemoteTests": _tests(
            "ReferenceCountedChannelTest",
            "getServerCapabilities_interruptedWhileAnotherThreadAsks_throwsInterruptedException",
            "getServerCapabilities_interrupted_throwsInterruptedException",
        ),
    },
    181: {
        f"{_LIB}/remote:RemoteTests": _tests(
            "GoogleChannelConnectionFactoryTest",
            "capabilitiesArrive_channelIsOpenUntilRelease",
            "capabilitiesFail_shutsDownChannel",
            "releaseBeforeCapabilitiesArrive_shutsDownChannel",
        ),
        f"{_LIB}/remote/grpc:grpc": (
            *_tests(
                "DynamicConnectionPoolTest",
                "closePool_whileConnectionIsCreated_noNewConnectionAllowed",
                "closePool_whileConnectionTerminates_createDoesNotBlock",
            ),
            *_tests(
                "SharedConnectionFactoryTest",
                "closeFactory_beforeSubscriptionToReservedConnection_notCreated",
                "closeFactory_closeConnectionsWithFatalError",
                "closeFactory_whileNewConnectionIsDelivered_disposesCreation",
            ),
        ),
    },
    187: {
        f"{_LIB}/remote:RemoteTests": _tests(
            "GrpcCacheClientTest",
            "downloadBlob_callEndsAfterBlob_isNotCancelled",
            "downloadBlob_compressedFrameNotEnded_waits",
            "downloadBlob_emptyMessageAfterBlob_isIgnored",
            "downloadBlob_errorBeforeLastByte_fails",
            "downloadBlob_interrupted_cancelsCall",
            "downloadBlob_serverDoesNotEndCall_cancelsCallAndSucceeds",
            "downloadBlob_serverDoesNotEndCalls_freesConnection",
            "downloadBlob_tooManyBytes_fails",
            "downloadBlob_withoutVerification_waitsForEndOfCall",
            "downloadBlob_wrongOrIncompleteContent_waitsForEndOfCallAndFails",
        ),
    },
    186: {
        f"{_REPOSITORY}:RepositoryTests": _tests(
            "RepositoryDelegatorTest",
            "download_oneThread_extensionsDownloadAtTheSameTime",
            "download_oneThread_failureDoesNotAffectOtherRepos",
            "download_oneThread_interruptStopsDownloadsAndAllowsRefetch",
            "download_oneThread_limitsDownloads",
            "download_oneThread_reposDownloadAtTheSameTime",
        ),
        f"{_REPOSITORY}/starlark:StarlarkTests": _tests(
            "StarlarkBaseExternalContextTest",
            "downloadAndExtract_freesHostThreadWhileDownloading",
            "download_asyncWait_freesHostThreadWhileDownloading",
            "download_freesHostThreadWhileDownloading",
        ),
    },
    175: {
        _REMOTE: _tests(
            "RemoteExternalOverlayFileSystemTest",
            "ensureSubtreeMaterialized_concurrentCallers_materializedOnce",
            "ensureSubtreeMaterialized_failed_startsOver",
            "ensureSubtreeMaterialized_fileDeletedAfterCommand_restored",
            "ensureSubtreeMaterialized_oneCallerInterrupted_finishedForTheOther",
            "ensureSubtreeMaterialized_onlyOncePerCommandAndInjection",
            "ensureSubtreeMaterialized_sameContentsAtOtherPaths_materializedSeparately",
            "injectRemoteRepo_waitsForSubtreeMaterialization",
        ),
    },
    188: {_REMOTE: _tests("RemoteModuleTest", "shutdownCommand_doesNotDiscardInMemoryRepos")},
    189: {
        f"{_SHELL}/integration:client_test": _tests(
            "",
            "test_limits_malloc_arenas_of_server",
            "test_malloc_arena_limit_is_only_for_server",
        ),
    },
    # Only tests that don't skip themselves on Windows, where read-only entries aren't supported.
    123: {
        f"{_REPOSITORY}:RepositoryTests": _tests(
            "RepositoryDelegatorTest",
            "fetch_addsAnEntryIfAnotherServerAddsOneJustBeforeTheMove",
            "fetch_ofABuildKeepsTheEntryThatAQueryOfAnotherServerAdded",
            "fetch_uploadsTheContentsThatTheEntryOfAnotherServerShares",
            "fetch_usesTheEntryThatAnotherServerAddedDuringTheFetch",
            "forcedFetch_addsAnEntryEvenIfAnotherServerAddedOneDuringTheFetch",
            "repoLinkedToAnotherDirectory_postsRepoContentsMovedEvent",
        ),
        f"{_REPOSITORY}/cache:RepositoryCacheTests": _tests(
            "LocalRepoContentsCacheTest",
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
            "freeSpace_leavesNothingOfAnEntryThatOnlyAQueryUsed",
            "freeSpace_ordersEntriesByTheirLastUseInAnyCommand",
            "freeSpace_skipsAHashDirectoryItCannotRead",
            "gc_deletesEmptyEntryDirectoriesWithoutLeasedEntries",
            "gc_deletesEntriesFilesWithoutALockFile",
            "gc_deletesEntriesOnlyQueriesUsedAfterADay",
            "gc_deletesLeasesOfDeadServers",
            "gc_deletesOldContentsWithoutRecordedInputs",
            "gc_deletesQueryOnlyFilesWithoutAnEntry",
            "gc_deletesTheOldTrashExceptForWhatItCannotDelete",
            "gc_deletesTheTrashOfAnInterruptedGcFirst",
            "gc_keepsAnEntryInUseInsteadOfAnIdenticalOneItDeletes",
            "gc_keepsAnEntryInsteadOfANewerIdenticalOneWithoutContents",
            "gc_keepsAnEntryItCannotMoveWhileAnotherServerDeletesTheTrash",
            "gc_keepsDirectoriesItDidNotCreate",
            "gc_keepsEntriesABuildFetchedForMaxAge",
            "gc_keepsEntriesALaterQueryUsedWithinADay",
            "gc_keepsEntriesLeasedByAnotherServer",
            "gc_keepsEntriesLeasedWhileItReleasedTheLock",
            "gc_keepsEntriesOfAQueryARunningCommandUses",
            "gc_keepsEntriesOfAQueryThatABuildOfAnotherServerUsed",
            "gc_keepsEntriesOfAQueryThatABuildOfTheSameServerUsed",
            "gc_keepsEntriesOfAQueryThatABuildUsedIfNoFileCanBeDeleted",
            "gc_keepsEntriesOfAQueryWhoseUseCouldNotBeRecorded",
            "gc_keepsEntriesOfAServerThatAnswersDailyQueriesFromMemory",
            "gc_keepsEntriesOfTheRunningCommand",
            "gc_keepsMarkerStagedWhileDeletingTheTrash",
            "gc_keepsMarkersStagedByRunningCommands",
            "gc_keepsOldLayoutEntriesWithoutMaxAge",
            "gc_keepsSharedContentsLinkedSinceItStartedToCountLinks",
            "gc_keepsTheEntryABuildUsedInsteadOfANewerIdenticalOneOfAQuery",
            "gc_keepsTheLeaseOfTheRunningCommandLocked",
            "startCommand_doesNotLeaseAnEntryARepoNoLongerLinks",
            "startCommand_ignoresTheCacheOfAnEarlierPathThatBecameInaccessible",
            "startCommand_leasesEntriesLinkedInEarlierCommands",
            "startCommand_leasesLinkedEntriesAfterThePathChangedAndBack",
            "startCommand_leasesLinkedEntriesInTheCacheOfAnEarlierPath",
            "startCommand_marksLinkedEntriesAsUsedAfterTheMachineWasSuspended",
            "startCommand_recordsAQueryAgainAfterThatFailed",
            "startCommand_refreshesAnEntryAgainAfterThatFailed",
            "useIdenticalEntry_keepsTheFetchedRepoIfNoEntryIsUsable",
            "useIdenticalEntry_keepsTheFetchedRepoIfTheEntryIsCollectedBeforeTheLease",
            "useIdenticalEntry_linksAndLeasesTheEntry",
            "useLinkedEntry_inAQuery_leavesTheEntryToRefreshEntriesUsedBy",
            "useLinkedEntry_leasesAnEntryInAnotherCache",
            "useLinkedEntry_leasesTheEntryARepoLinks",
            "useLinkedEntry_rejectsAnEntryThatWasCollected",
            "useLinkedEntry_rejectsOldLayoutEntries",
            "useLinkedEntry_usesAnEntryInAnotherCacheThatCannotBeLocked",
        ),
        f"{_LIB}/bazel:BazelRepositoryModuleTest": _tests(
            "BazelRepositoryModuleTest",
            "disabledRepoContentsCache_leasesTheEntriesLinkedInEarlierCommands",
            "disabledRepoContentsCache_marksTheEntriesUsedByAnalysis",
            "fullDisk_repoContentsCacheStillFreesSpace",
        ),
        f"{_LIB}/runtime:RuntimeTests": _tests(
            "BlazeCommandDispatcherTest",
            "idleTasks_droppedIfTheOptionsAreInvalid",
            "idleTasks_keptIfAModuleAbortsTheCommand",
            "idleTasks_keptIfPackageLoadingIsInterrupted",
            "idleTasks_keptIfTheCommandFailsOnceTheModulesAreSetUp",
            "idleTasks_keptIfTheMainRepoMappingIsInterrupted",
        ),
        _REPO_CONTENTS_CACHE_PY: _tests(
            "RepoContentsCacheTest",
            "testBuildWithoutIncrementalStateUsesTheEntriesOfAQuery",
            "testConcurrentFetchesInTwoServersAddOneEntry",
            "testGc_minFreeSpace",
            "testGc_minFreeSpace_afterTheRepoOfAStarlarkFlagWasNotFetched",
            "testQueryMarksTheEntriesThatNoBuildUses",
            "testQueryRefreshesOnlyTheEntriesOfReposThatABuildUses",
            "testVendorCachedRepo_readOnly",
            "testWorkerRestartedAfterItsRepoWasDeleted",
            "testWorkerRestartedAfterItsRepoWasFetchedAgain",
        ),
    },
}

# These skip themselves on the system of the job.
SKIPPED: Dict[str, Sequence[str]] = {}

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


_RESOURCE_MANAGER = "src/main/java/com/google/devtools/build/lib/actions/ResourceManager.java"

# The tests of the other PRs have failed without their change in a run of their own.
CASES = [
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
