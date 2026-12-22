#!/usr/bin/env bash
# build.sh BASE NEW OUT_DIR: builds the Bazel binaries of two commits as OUT_DIR/bazel-{dx10,dx11}.
set -euo pipefail
base=$1 new=$2 out=$3
# The options of dx-release.yml. Both get the same label, so that only the sources differ.
flags=(-c opt --stamp --embed_label=10.0.0-bench)
mkdir -p "$out"
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel" || exit 1
git fetch -q --depth=1 "https://github.com/$GITHUB_REPOSITORY" "$base" "$new"

build() {
  git checkout -q --detach "$2"
  git log -1 --format="$1: %H %s"
  # Downloads fail now and then.
  for attempt in 1 2 3 4 5; do
    if bazel build "${flags[@]}" --nobuild //src:bazel; then break; fi
    sleep $((60 * attempt))
  done
  bazel build "${flags[@]}" //src:bazel
  cp bazel-bin/src/bazel "$out/bazel-$1"
}

build dx10 "$base"
build dx11 "$new"
