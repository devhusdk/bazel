#!/usr/bin/env bash
# Tests one commit in the checkout in the current directory:
#
#     arm.sh SHA [--without FILE]... TARGET... [-- VERDICT_ARGS...]
#
# --without puts FILE back to its content before the commit; the tests of the commit stay.
set -euo pipefail
proof=$(cd "$(dirname "$0")" && pwd)
sha=$1
shift
git checkout -q -f --detach "$sha"
while [[ "$1" == --without ]]; do
  git restore --source="$sha^" -- "$2"
  shift 2
done
# Maven Central often answers "429 Too Many Requests".
printf '%s\n' \
  'rewrite (repo1.maven.org)/maven2/(.*) https://maven-central.storage-download.googleapis.com/maven2/$2' \
  'rewrite (repo1.maven.org)/(.*) https://$1/$2' >> bazel_downloader.cfg
# macOS lists an IPv6 default route for each tunnel interface (utun0, ...), also without IPv6.
# The shell tests then make Bazel prefer IPv6, and downloads fail with "No route to host".
if [[ "$RUNNER_OS" == macOS ]]; then
  netstat -rn -f inet6 | grep '^default' || true
  sed -i.bak "s/grep -q '^default'/grep '^default' | grep -qv utun/" src/test/shell/testenv.sh
  rm src/test/shell/testenv.sh.bak
  grep -qF 'grep -qv utun' src/test/shell/testenv.sh
fi
targets=()
while (($#)) && [[ "$1" != -- ]]; do
  targets+=("$1")
  shift
done
if (($#)); then shift; fi
events=$(mktemp "$RUNNER_TEMP/events.XXXXXX")
code=0
root=()
if [[ "$RUNNER_OS" == Windows ]]; then
  root=(--output_user_root=C:/b)
  cat "$proof/windows.bazelrc" >> .bazelrc
fi
# macOS has Bash 3.2, where an empty array counts as unset.
bazel ${root[@]+"${root[@]}"} test --test_output=errors --keep_going --build_tests_only --verbose_failures \
  --build_event_json_file="$events" "${targets[@]}" || code=$?
python3 "$proof/bazel-verdict.py" "$events" "$code" "${targets[@]}" "$@"
