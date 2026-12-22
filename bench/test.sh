#!/usr/bin/env bash
# Usage: test.sh with|without|all
# Runs the unit tests of $CHANGE. "without" never holds anything back: then exactly the three tests for
# that have to fail. "all" counts older requests too: then exactly the test for that has to fail.
set -euo pipefail
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=20 "https://github.com/$GITHUB_REPOSITORY" "$CHANGE"
git checkout -q -f --detach "$CHANGE"
manager=src/main/java/com/google/devtools/build/lib/actions/ResourceManager.java
target=//src/test/java/com/google/devtools/build/lib/actions:ActionsTests
must_fail=()
if [[ $1 == without ]]; then
  sed -i 's/return passes >= MAX_PASSES$/return false/' "$manager"
  [[ $(git diff --numstat -- "$manager") == "1"$'\t'"1"$'\t'"$manager" ]]
  must_fail=(
    --must-fail "$target"
    ResourceManagerTest#{wideRequestInStreamOfNarrowRequests_getsItsTurn,wideRequestBehindOlderNarrowRequests_countsOnlyYoungerOnes,interruptedWideRequest_noLongerHoldsBackNarrowRequests}
  )
elif [[ $1 == all ]]; then
  sed -i 's/return granted.getId() > waiting.getId() && /return /' "$manager"
  [[ $(git diff --numstat -- "$manager") == "1"$'\t'"1"$'\t'"$manager" ]]
  must_fail=(
    --must-fail "$target" ResourceManagerTest#wideRequestBehindOlderNarrowRequests_countsOnlyYoungerOnes
  )
fi
git diff HEAD
code=0
bazel test --keep_going --test_output=errors --verbose_failures \
  --build_event_json_file="$RUNNER_TEMP/$1.json" "$target" || code=$?
python3 "$GITHUB_WORKSPACE/proof/bazel-verdict.py" "$RUNNER_TEMP/$1.json" "$code" "$target" "${must_fail[@]}"
