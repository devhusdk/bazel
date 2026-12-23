#!/usr/bin/env bash
# Builds Bazel with the fix, with each half of it alone, and without it, and counts how often a server
# is lost after a fast garbage collection. Uses the checkout of test.sh.
set -euo pipefail
cd "$RUNNER_TEMP/bazel"
commit=$(git rev-parse HEAD)
lib=src/main/java/com/google/devtools/build/lib
collector=$lib/remote/disk/DiskCacheGarbageCollector.java
manager=$lib/server/IdleTaskManager.java
result=0

# Usage: measure NAME EXPECTED FILE_TO_REVERT...
measure() {
  local name=$1 expected=$2 lost out
  shift 2
  git checkout -q -f "$commit" -- src
  if (($#)); then git checkout -q "$commit^" -- "$@"; fi
  bazel build //src:bazel-dev
  cp -f bazel-bin/src/bazel-dev "$RUNNER_TEMP/bazel-$name"
  out=$(bash "$GITHUB_WORKSPACE/proof/repro.sh" "$RUNNER_TEMP/bazel-$name" 60)
  echo "$name: $out" | tee -a "$GITHUB_STEP_SUMMARY"
  echo >> "$GITHUB_STEP_SUMMARY"
  lost=$(sed -n 's/.*server_lost=\([0-9]*\).*/\1/p' <<<"$out")
  if [[ $expected == lost && $lost -eq 0 || $expected == kept && $lost -ne 0 ]]; then
    echo "::error::$name: expected the server to be $expected"
    result=1
  fi
}

measure fixed kept
measure only-the-rate kept "$manager"
measure only-the-idle-task kept "$collector"
measure without-the-fix lost "$collector" "$manager"
exit "$result"
