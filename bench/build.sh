#!/usr/bin/env bash
# Usage: build.sh OUT_DIR
# Builds $BASE as bazel-old and $CHANGE as bazel-new into OUT_DIR.
set -euo pipefail
out=$1
mkdir -p "$out"
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=20 "https://github.com/$GITHUB_REPOSITORY" "$CHANGE"
[[ $(git merge-base "$BASE" "$CHANGE") == "$BASE" ]]
build() {
  git log -1 --format="$1: %H %s"
  local attempt
  for attempt in 1 2 3 4 5 6; do
    if bazel build --nobuild //src:bazel; then break; fi
    sleep $((60 * attempt))
  done
  bazel build //src:bazel
  cp bazel-bin/src/bazel "$out/bazel-$1"
}
git checkout -q --detach "$BASE"
build old
git checkout -q --detach "$CHANGE"
build new
# The change has to be in the second binary.
if cmp -s "$out/bazel-old" "$out/bazel-new"; then exit 1; fi
