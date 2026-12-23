#!/usr/bin/env bash
# Usage: test.sh REPO COMMIT
# Runs the tests of COMMIT, then again without its fix, and with one part of the fix undone at a time:
# then exactly the tests for that part have to fail. Red at the end if any of that was different.
set -euo pipefail
repo=$1 commit=$2
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=2 "https://github.com/$repo" "$commit"
git checkout -q -f --detach "$commit"
lib=src/main/java/com/google/devtools/build/lib
collector=$lib/remote/disk/DiskCacheGarbageCollector.java
manager=$lib/server/IdleTaskManager.java
disk=//src/test/java/com/google/devtools/build/lib/remote/disk:disk
server=//src/test/java/com/google/devtools/build/lib/server:ServerTests
fast=DiskCacheGarbageCollectorTest#displayString_moreThanTwoGiBPerSecond
short=DiskCacheGarbageCollectorTest#displayString_lessThanOneMillisecond
long=DiskCacheGarbageCollectorTest#displayString_moreThanOneMinute
unchecked=IdleTaskManagerTest#registeredTask_taskThrowsUncheckedException
result=0

# Usage: run NAME [VERDICT_ARGUMENT...]
run() {
  local name=$1 code=0
  shift
  echo "== $name"
  echo "**$name**" >> "$GITHUB_STEP_SUMMARY"
  git diff "$commit" -- src
  bazel test --keep_going --test_output=errors --verbose_failures \
    --build_event_json_file="$RUNNER_TEMP/$name.json" "$disk" "$server" || code=$?
  python3 "$GITHUB_WORKSPACE/proof/bazel-verdict.py" "$RUNNER_TEMP/$name.json" "$code" \
    "$disk" "$server" "$@" || result=1
  git checkout -q -f "$commit" -- src
}

# Usage: undo NAME FILE SED_SCRIPT [VERDICT_ARGUMENT...]
undo() {
  local name=$1 file=$2 script=$3
  shift 3
  sed -i "$script" "$file"
  if [[ $(git diff --numstat "$commit" -- src | cut -f1,2) != $'1\t1' ]]; then
    echo "::error::$name: the sed script did not change exactly one line"
    git checkout -q -f "$commit" -- src
    result=1
    return
  fi
  run "$name" "$@"
}

run fixed
git checkout -q "$commit^" -- "$collector" "$manager"
run without-the-fix --must-fail "$disk" "$fast" "$short" "$long" --must-fail "$server" "$unchecked"
undo int-rate "$collector" 's/long bytesPerSecond = Math/long bytesPerSecond = (int) Math/' \
  --must-fail "$disk" "$fast"
undo no-minimum "$collector" 's/Math.max(elapsedTime.toMillis(), 1)/elapsedTime.toMillis()/' \
  --must-fail "$disk" "$short"
undo no-minutes "$collector" 's/elapsedTime.toMillis()/elapsedTime.toMillisPart()/' \
  --must-fail "$disk" "$long"
undo uncaught "$manager" 's/catch (RuntimeException e)/catch (ArithmeticException e)/' \
  --must-fail "$server" "$unchecked"
exit "$result"
