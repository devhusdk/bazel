#!/usr/bin/env bash
# Tests the commit $SHA of the fix $FIX: `fix.sh with` or `fix.sh without`.
#
# "without" undoes the fix but keeps its tests. Where a test needs new code of the fix to compile, only the
# part that matters is undone. Every arm runs, also after one that is RED.
set -uo pipefail
proof=$(cd "$(dirname "$0")" && pwd)
lib=src/main/java/com/google/devtools/build/lib
cache=$lib/bazel/repository/cache/LocalRepoContentsCache.java
tests=//src/test/java/com/google/devtools/build/lib
cache_tests=$tests/bazel/repository/cache:RepositoryCacheTests
fetch_tests=$tests/bazel/repository:RepositoryTests
module_test=$tests/bazel:BazelRepositoryModuleTest
runtime_tests=$tests/runtime:RuntimeTests
py_test=//src/test/py/bazel:repo_contents_cache_test

red=0
arm() {
  "$proof/arm.sh" "$SHA" "$@" || red=1
}

case "$1: $FIX" in
  "with: leftover trash" | "with: query only" | "with: share")
    arm "$cache_tests" "$py_test"
    ;;
  "with: entry added during fetch")
    arm "$cache_tests" "$fetch_tests" "$py_test"
    ;;
  "with: free space")
    arm "$cache_tests" "$module_test" "$runtime_tests" "$py_test"
    ;;
  "with: sort")
    arm "$cache_tests"
    ;;

  "without: leftover trash")
    arm --without "$cache" "$cache_tests" \
      -- --must-fail "$cache_tests" LocalRepoContentsCacheTest#gc_deletesTheTrashOfAnInterruptedGcFirst
    ;;
  "without: entry added during fetch")
    arm --without "$lib/bazel/repository/RepositoryFetchFunction.java" "$fetch_tests" "$py_test" \
      -- --must-fail "$fetch_tests" RepositoryDelegatorTest#fetch_usesTheEntryThatAnotherServerAddedDuringTheFetch \
      --must-fail "$py_test" RepoContentsCacheTest#testConcurrentFetchesInTwoServersAddOneEntry
    ;;
  "without: free space")
    # The flag exists but does nothing.
    arm --without "$lib/bazel/BazelRepositoryModule.java" "$module_test" "$py_test" \
      -- --must-fail "$module_test" BazelRepositoryModuleTest#fullDisk_repoContentsCacheStillFreesSpace \
      --must-fail "$py_test" RepoContentsCacheTest#testGc_minFreeSpace \
      RepoContentsCacheTest#testGc_minFreeSpace_afterTheRepoOfAStarlarkFlagWasNotFetched
    # A command that fails early drops its idle tasks.
    arm --without "$lib/runtime/BlazeCommandDispatcher.java" "$runtime_tests" "$py_test" \
      -- --must-fail "$runtime_tests" BlazeCommandDispatcherTest#idleTasks_keptIfAModuleAbortsTheCommand \
      BlazeCommandDispatcherTest#idleTasks_keptIfTheCommandFailsOnceTheModulesAreSetUp \
      BlazeCommandDispatcherTest#idleTasks_keptIfPackageLoadingIsInterrupted \
      BlazeCommandDispatcherTest#idleTasks_keptIfTheMainRepoMappingIsInterrupted \
      --must-fail "$py_test" \
      RepoContentsCacheTest#testGc_minFreeSpace_afterTheRepoOfAStarlarkFlagWasNotFetched
    ;;
  "without: query only")
    arm --without "$cache" "$py_test" \
      -- --must-fail "$py_test" RepoContentsCacheTest#testGc_deletesReposThatOnlyQueriesUsedAfterADay
    arm --edit "$cache" 's/QUERY_ONLY_MAX_AGE = Duration.ofDays(1);/QUERY_ONLY_MAX_AGE = Duration.ofDays(1000);/' \
      "$cache_tests" \
      -- --must-fail "$cache_tests" LocalRepoContentsCacheTest#gc_deletesAnEntryThatOnlyQueriesUsedAfterADay
    ;;
  "without: sort")
    arm --without "$cache" "$cache_tests" \
      -- --must-fail "$cache_tests" LocalRepoContentsCacheTest#gc_sortsEntriesThatOtherServersTouchMeanwhile
    ;;
  "without: share")
    arm --base "$SHA^^" --without "$cache" "$cache_tests" \
      -- --must-fail "$cache_tests" \
      LocalRepoContentsCacheTest#gc_readOnly_sharesTheLargestEntriesBeforeItIsInterrupted \
      LocalRepoContentsCacheTest#gc_readOnly_keepsTheContentsOfAnEntryForTwoHoursAfterItsLastUse \
      LocalRepoContentsCacheTest#gc_readOnly_keepsTheContentsOfAnEntryUsedSinceItWasHashed
    ;;
  *)
    echo "unknown: $1: $FIX" >&2
    exit 1
    ;;
esac
exit $red
