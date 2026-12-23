#!/usr/bin/env bash
# Usage: test.sh upstream|dx11 REPOSITORY COMMIT
# Runs the unit tests of COMMIT, then again with one rule undone at a time: then exactly the tests for
# that rule have to fail. Goes on after a failure, and is red at the end if there was one.
set -euo pipefail
branch=$1 repository=$2 commit=$3
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=1 "https://github.com/$repository" "$commit"
git checkout -q -f --detach "$commit"
manager=src/main/java/com/google/devtools/build/lib/actions/ResourceManager.java
target=//src/test/java/com/google/devtools/build/lib/actions:ActionsTests
result=0

# Usage: check NAME CHANGED_LINES SED_SCRIPT [TEST_THAT_MUST_FAIL...]
check() {
  local name=$1 lines=$2 script=$3 code=0 must_fail=()
  shift 3
  git checkout -q -f "$commit" -- "$manager"
  sed -i "$script" "$manager"
  echo "== $branch: $name"
  echo "**$branch: $name**" >> "$GITHUB_STEP_SUMMARY"
  git diff "$commit" -- "$manager"
  if [[ $(git diff --numstat "$commit" -- "$manager" | cut -f1) != "${lines/#0/}" ]]; then
    echo "::error::$name: the sed script did not change $lines lines"
    result=1
    return
  fi
  if (($#)); then must_fail=(--must-fail "$target" "${@/#/ResourceManagerTest#}"); fi
  bazel test --keep_going --test_output=errors --verbose_failures \
    --build_event_json_file="$RUNNER_TEMP/$name.json" "$target" || code=$?
  python3 "$GITHUB_WORKSPACE/proof/bazel-verdict.py" "$RUNNER_TEMP/$name.json" "$code" "$target" \
    "${must_fail[@]}" || result=1
}

missing=(
  wideRequestMissingExtraResource_doesNotHoldBackCpus
  wideRequestMissingTestSlot_doesNotHoldBackCpus
  wideRequestMissingWorker_doesNotHoldBackCpus
)
hold=(
  wideRequestInStreamOfNarrowRequests_getsItsTurn
  wideRequestBehindOlderNarrowRequests_countsOnlyYoungerOnes
  interruptedWideRequest_noLongerHoldsBackNarrowRequests
  interruptedWideRequest_isInterruptedEvenIfOtherWorkerFailsToStart
  olderRequestShortOfMemory_goesFirstOnceMemoryIsFree
  "${missing[@]}"
)
older=(olderRequestShortOfMemory_goesFirstOnceMemoryIsFree)
count=(wideRequestBehindOlderNarrowRequests_countsOnlyYoungerOnes)
if [[ $branch == dx11 ]]; then
  hold+=(completingRequests_areNotCountedAsPasses completingRequest_isNotHeldBack)
  older+=(completingRequest_isNotHeldBack)
  count+=(completingRequests_areNotCountedAsPasses)
fi
# From the worker to the extra resources, in takesNextMissingResource.
range='/^    WorkerKey workerKey = needed.getWorkerKey();$/,/^    if (!memoryLoadScheduling) {$/'

check fixed 0 ''
check never-hold 1 's/return passes >= MAX_PASSES && passes(/return false \&\& passes(/' "${hold[@]}"
check flag-ignored 1 's/^    if (!preventLocalStarvation) {$/    if (false) {/' wideRequestWithoutFlag_holdsNothingBack
# Finding 1: CPUs are held back although something else is missing too.
check hold-all-missing 3 "$range s/return false;/Preconditions.checkNotNull(taken);/" "${missing[@]}"
# What the request could already get is not reserved while it waits for CPUs.
check no-reservation 3 "$range s/return true;/Preconditions.checkNotNull(taken);/" "${missing[@]}"
# Finding 2: holding back does not look at the age (nor, on dx11, at the priority).
check hold-older-too 1 's/return passes >= MAX_PASSES && passes(request, passedRequest.getResourceRequest());/return passes >= MAX_PASSES \&\& request != passedRequest.getResourceRequest() \&\& takesNextMissingResource(request.getResourceSet(), passedRequest.getResourceRequest().getResourceSet());/' "${older[@]}"
# Only the count does not look at the age (nor, on dx11, at the priority). Holding back still does.
count_all='s/^            && passes(granted, waiting.getResourceRequest())) {$/            \&\& !areResourcesAvailable(waiting.getResourceRequest().getResourceSet()) \&\& takesNextMissingResource(granted.getResourceSet(), waiting.getResourceRequest().getResourceSet())) {/
s/^    } else if (passes(granted, passedRequest.getResourceRequest())) {$/    } else if (takesNextMissingResource(granted.getResourceSet(), passedRequest.getResourceRequest().getResourceSet())) {/'
check count-older-too 2 "$count_all" "${count[@]}"
# An interrupted request is still held for.
check no-cleanup-on-interrupt 1 's/^            if (passedRequest != null && passedRequest.getResourceLatch() == resourceLatch) {$/            if (false) {/' \
  interruptedWideRequest_noLongerHoldsBackNarrowRequests interruptedWideRequest_isInterruptedEvenIfOtherWorkerFailsToStart
# The failure of another request's worker replaces the interrupt.
check failure-replaces-interrupt 1 's/^                e.addSuppressed(problem);$/                throw problem;/' \
  interruptedWideRequest_isInterruptedEvenIfOtherWorkerFailsToStart
if [[ $branch == dx11 ]]; then
  # Finding 3: requests that complete a started action are like others.
  check completing-like-others 1 's/return request.getPriority() != ResourcePriority.LOCAL_COMPLETING$/return true/' \
    completingRequests_areNotCountedAsPasses completingRequest_isNotHeldBack
fi
git checkout -q -f "$commit" -- "$manager"
# The option and what passes it on.
bazel build //src/main/java/com/google/devtools/build/lib/buildtool || result=1
exit "$result"
