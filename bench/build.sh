#!/usr/bin/env bash
# Usage: build.sh OUT_DIR
# Builds $CHANGE as bazel-fixed into OUT_DIR.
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
git checkout -q -f --detach "$CHANGE"
build fixed
