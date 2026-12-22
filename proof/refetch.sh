#!/usr/bin/env bash
# Usage: refetch.sh BAZEL refetched|missed
# Adds a BUILD file to a directory of a fetched repository that a glob descended into. Bazel has to
# notice it, warn and fetch the repository again, which restores the glob's files. "missed" expects
# the bug instead: no warning, and the directory's files silently gone.
set -euo pipefail
bazel=$1 want=$2
cd "$(dirname "$0")/.."
startup=(--ignore_all_rc_files "--output_user_root=$RUNNER_TEMP/root-refetch")
headers() {
  "$bazel" "${startup[@]}" query --noshow_progress 'kind("source file", deps(//:small))' >"$RUNNER_TEMP/files"
  grep -c 'include/d1/' "$RUNNER_TEMP/files" || true
}

"$bazel" "${startup[@]}" build --nobuild --noshow_progress //:small
before=$(headers)
[[ $before -gt 0 ]]
repo=$(echo "$("$bazel" "${startup[@]}" info output_base)"/external/*small)
[[ -d $repo/include/d1 ]]
touch "$repo/include/d1/BUILD"
"$bazel" "${startup[@]}" build --nobuild --noshow_progress //:small 2>&1 | tee "$RUNNER_TEMP/log"
after=$(headers)
"$bazel" "${startup[@]}" shutdown

warned=no
if grep -q 'will be fetched again since the file .*include/d1/BUILD' "$RUNNER_TEMP/log"; then warned=yes; fi
got=other
if [[ $warned == yes && $after == "$before" ]]; then got=refetched; fi
if [[ $warned == no && $after == 0 ]]; then got=missed; fi
echo "headers in include/d1: $before before, $after after; warned: $warned; result: $got, expected: $want"
[[ $got == "$want" ]]
