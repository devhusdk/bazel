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

# Reads the mtime of an entry again for each comparison, as before the sort fix.
unsort='/mtimes.computeIfAbsent($/{N;s/mtimes.computeIfAbsent(\n *file, LocalRepoContentsCache::getLastModifiedTimeOrZero)/mtimes.merge(file, getLastModifiedTimeOrZero(file), (a, b) -> b)/}'
sort_test=LocalRepoContentsCacheTest#gc_sortsEntriesThatOtherServersTouchMeanwhile
touch_test=LocalRepoContentsCacheTest#endCommand_marksLinkedEntriesAsUsedAfterALongCommand

red=0
arm() {
  "$proof/arm.sh" "$SHA" "$@" || red=1
}

case "$1: $FIX" in
  "with: leftover trash" | "with: query only" | "with: size limit" | "with: share")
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
      -- --must-fail "$cache_tests" LocalRepoContentsCacheTest#gc_deletesTheTrashOfAnInterruptedGcFirst \
      LocalRepoContentsCacheTest#gc_goesOnPastTrashItCannotDelete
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
    # The end of a command doesn't mark entries as used, the throttle for that uses the monotonic clock and
    # ignores that the clock was set back, and an entry that can't be moved counts as freed.
    arm --edit "$cache" '/public synchronized void endCommand/,/Lease ending/{/touchLinkedEntries();/d}' \
      --edit "$cache" 's/clock.currentTimeMillis()/clock.nanoTime() \/ 1_000_000/;s/now >= last && //' \
      --edit "$cache" 's/return moved ? entry.size() : 0;/return entry.size();/' "$cache_tests" \
      -- --must-fail "$cache_tests" "$touch_test" \
      LocalRepoContentsCacheTest#startCommand_marksLinkedEntriesAsUsedAfterTheMachineWasSuspended \
      LocalRepoContentsCacheTest#startCommand_marksLinkedEntriesAsUsedAfterTheClockWasSetBack \
      LocalRepoContentsCacheTest#freeSpace_doesNotCountAnEntryItCouldNotMoveAsFreed
    ;;
  "without: query only")
    arm --without "$cache" "$py_test" \
      -- --must-fail "$py_test" RepoContentsCacheTest#testGc_deletesReposThatOnlyQueriesUsedAfterADay \
      RepoContentsCacheTest#testFetchAfterQuery_entriesAreNoLongerQueryOnly
    arm --edit "$cache" 's/QUERY_ONLY_MAX_AGE = Duration.ofDays(1);/QUERY_ONLY_MAX_AGE = Duration.ofDays(1000);/' \
      "$cache_tests" \
      -- --must-fail "$cache_tests" LocalRepoContentsCacheTest#gc_deletesAnEntryThatOnlyQueriesUsedAfterADay
    # A newer use by a Bazel version that doesn't know the query-only file is ignored.
    arm --edit "$cache" 's/MTIME_TOLERANCE = Duration.ofSeconds(2);/MTIME_TOLERANCE = Duration.ofDays(1000);/' "$cache_tests" \
      -- --must-fail "$cache_tests" \
      LocalRepoContentsCacheTest#gc_keepsAnEntryOfAQueryThatAnotherBazelVersionUsedForMaxAge
    # `fetch --repo` and `fetch --all` don't count as use of a repo that the server already has.
    arm --edit "$lib/bazel/commands/RepositoryFetcher.java" '/new RequestedReposEvent/d' "$py_test" \
      -- --must-fail "$py_test" RepoContentsCacheTest#testFetchAfterQuery_entriesAreNoLongerQueryOnly
    arm --edit "$lib/bazel/BazelRepositoryModule.java" '/equals(SkyFunctions.BAZEL_FETCH_ALL)/d' "$py_test" \
      -- --must-fail "$py_test" RepoContentsCacheTest#testFetchAfterQuery_entriesAreNoLongerQueryOnly
    ;;
  "without: sort")
    arm --without "$cache" "$cache_tests" \
      -- --must-fail "$cache_tests" "$sort_test"
    ;;
  "without: size limit")
    arm --edit "$cache" "$unsort" "$cache_tests" -- --must-fail "$cache_tests" "$sort_test"
    ;;
  "without: share")
    arm --base "$SHA^^" --without "$cache" "$cache_tests" \
      -- --must-fail "$cache_tests" \
      LocalRepoContentsCacheTest#gc_readOnly_sharesTheLargestEntriesBeforeItIsInterrupted \
      LocalRepoContentsCacheTest#gc_readOnly_keepsTheContentsOfAnEntryForTwoHoursAfterItsLastUse \
      LocalRepoContentsCacheTest#gc_readOnly_keepsTheContentsOfAnEntryUsedSinceItWasHashed \
      "$touch_test"
    # The end of a command doesn't mark entries as used, and entries are sorted as before.
    arm --edit "$cache" '/public synchronized void endCommand/,/Lease ending/{/touchLinkedEntries();/d}' \
      --edit "$cache" "$unsort" "$cache_tests" \
      -- --must-fail "$cache_tests" "$touch_test" "$sort_test"
    ;;
  *)
    echo "unknown: $1: $FIX" >&2
    exit 1
    ;;
esac
exit $red
