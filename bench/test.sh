#!/usr/bin/env bash
# Usage: test.sh with|without|unlimited|held
# Runs the unit tests of $CHANGE. "without" undoes both fixes and "unlimited" the limit on waiting
# fetches, and "held" never frees a place: then exactly the tests for that have to fail.
set -euo pipefail
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=20 "https://github.com/$GITHUB_REPOSITORY" "$CHANGE"
git checkout -q -f --detach "$CHANGE"
java=src/main/java/com/google/devtools/build
manager=$java/lib/bazel/repository/downloader/DownloadManager.java
context=$java/lib/bazel/repository/starlark/StarlarkBaseExternalContext.java
tests=//src/test/java/com/google/devtools/build
repository=$tests/lib/bazel/repository:RepositoryTests
starlark=$tests/lib/bazel/repository/starlark:StarlarkTests
skyframe=$tests/skyframe:SkyframeTests
downloader=$tests/lib/bazel/repository/downloader:DownloaderTestSuite
must_fail=()
case $1 in
  with) ;;
  without)
    sed -i 's/if (downloadManager.tryAcquireYieldPermit(download)) {/if (false) {/' "$context"
    [[ $(git diff --numstat -- "$context") == "1"$'\t'"1"$'\t'"$context" ]]
    if [[ -e $java/skyframe/ComputeStateCache.java ]]; then
      git checkout -q "$BASE" -- $java/skyframe/ComputeStateCache.java
      race=ComputeStateCacheTest#dropEvictable_keepsWorkerStateDuringCleanup
    else
      sed -i 's/onEvaluationStarted(this::dropTemporaryState)/onEvaluationStarted(stateCache::invalidateAll)/' \
        $java/skyframe/ParallelEvaluator.java
      race=ParallelEvaluatorTest#workerSkyKeyComputeState_droppedStateStaysDuringCleanup
    fi
    if git diff --quiet HEAD -- $java/skyframe; then exit 1; fi
    must_fail=(
      --must-fail "$repository"
      RepositoryDelegatorTest#download_oneThread_{reposDownloadAtTheSameTime,failureDoesNotAffectOtherRepos,noKeepGoing_failureStopsOtherDownloads,interruptStopsDownloadsAndAllowsRefetch,extensionsDownloadAtTheSameTime,limitsDownloads}
      --must-fail "$starlark"
      StarlarkBaseExternalContextTest#{download,download_asyncWait,downloadAndExtract}_freesHostThreadWhileDownloading
      --must-fail "$skyframe" "$race"
    ) ;;
  unlimited)
    sed -i 's/if (!permits.tryAcquire()) {/if (false) {/' "$manager"
    [[ $(git diff --numstat -- "$manager") == "1"$'\t'"1"$'\t'"$manager" ]]
    must_fail=(
      --must-fail "$repository"
      RepositoryDelegatorTest#download_oneThread_{limitsDownloads,noBackgroundDownloads_holdsThread}
      --must-fail "$downloader" DownloadManagerTest#yieldPermit_isFreeAgainWhenDownloadEnds
    ) ;;
  held)
    sed -i '/download.addListener(permits::release, directExecutor());/d' "$manager"
    [[ $(git diff --numstat -- "$manager") == "0"$'\t'"1"$'\t'"$manager" ]]
    # Nothing uses it any more, and an unused import is no error.
    must_fail=(--must-fail "$downloader" DownloadManagerTest#yieldPermit_isFreeAgainWhenDownloadEnds) ;;
esac
git diff HEAD
targets=("$repository" "$starlark" "$skyframe" "$downloader")
code=0
bazel test --keep_going --test_output=errors --verbose_failures \
  --build_event_json_file="$RUNNER_TEMP/$1.json" "${targets[@]}" || code=$?
python3 "$GITHUB_WORKSPACE/proof/bazel-verdict.py" "$RUNNER_TEMP/$1.json" "$code" "${targets[@]}" "${must_fail[@]}"
