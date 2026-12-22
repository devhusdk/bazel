#!/usr/bin/env bash
# build.sh BASE NEW OUT_DIR: builds the Bazel binaries of two commits as OUT_DIR/bazel-{base,new}.
set -euo pipefail
base=$1 new=$2 out=$3
startup=() flags=(-c opt) exe=
if [[ "$RUNNER_OS" == Windows ]]; then
  # As in dx-release.yml.
  startup=(--output_user_root=C:/b) flags+=(--copt=-w --host_copt=-w) exe=.exe
fi
mkdir -p "$out"
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel" || exit 1
git fetch -q --depth=1 "https://github.com/$GITHUB_REPOSITORY" "$base" "$new"

build() {
  git log -1 --format="$1: %H %s"
  # Downloads fail now and then.
  for attempt in 1 2 3 4 5; do
    if bazel "${startup[@]}" build "${flags[@]}" --nobuild "//src:bazel$exe"; then break; fi
    sleep $((60 * attempt))
  done
  bazel "${startup[@]}" build "${flags[@]}" "//src:bazel$exe"
  cp "bazel-bin/src/bazel$exe" "$out/bazel-$1$exe"
}

git checkout -q --detach "$base"
build base
git checkout -q --detach "$new"
build new
