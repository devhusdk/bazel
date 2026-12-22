#!/usr/bin/env bash
# Tests the Bazel checkout in the current directory. Fails unless exactly the given test methods fail.
#
# Usage: test.sh TITLE "TARGET ..." [EXPECTED_METHOD ...]
set -euo pipefail

title=$1
read -ra targets <<< "$2"
shift 2
startup=()
if [[ $RUNNER_OS == Windows ]]; then
  startup=(--output_user_root=C:/b)
fi

echo "### $title" >> "$GITHUB_STEP_SUMMARY"
# Not bazel-testlogs: py_test has a transition, so on Windows its results are in the directory of another
# configuration.
output_path=$(bazel "${startup[@]}" info output_path)
# The results of the previous step.
rm -rf "$output_path"/*/testlogs
code=0
bazel "${startup[@]}" test --keep_going --build_tests_only --verbose_failures --test_output=errors \
  "${targets[@]}" 2>&1 | tee "$RUNNER_TEMP/test.log" || code=$?
# 3 is failed tests, which failures.py lists.
if [[ $code != 0 && $code != 3 ]]; then
  echo "RED: bazel test exited with $code, so not everything was built" | tee -a "$GITHUB_STEP_SUMMARY"
  exit 1
fi
{
  echo '```'
  # With the time that each target took.
  grep -E '^//src/test/.*(PASSED|FAILED|TIMEOUT|FLAKY)' "$RUNNER_TEMP/test.log" || true
} | tee -a "$GITHUB_STEP_SUMMARY"
# windows.bazelrc raises the limit, but the tests have to pass with timeout = "long", which is 900 seconds.
passed=$(sed -nE 's|^(//src/test/[^ ]+) .*PASSED in ([0-9]+)(\.[0-9]+)?s.*|\1 \2|p' "$RUNNER_TEMP/test.log")
slow=$(awk '$2 >= 900' <<< "$passed")
result=0
if [[ $code == 0 && -z $passed ]]; then
  echo "RED: found no time of a passed test" | tee -a "$GITHUB_STEP_SUMMARY"
  result=1
fi
if [[ -n $slow ]]; then
  echo "RED: took 900 seconds or more: $slow" | tee -a "$GITHUB_STEP_SUMMARY"
  result=1
fi
if [[ $code == 3 && $# == 0 ]]; then
  echo "RED: bazel test exited with 3, so a test failed" | tee -a "$GITHUB_STEP_SUMMARY"
  result=1
fi
python "$(dirname "$0")/failures.py" "$output_path" "$@" | tee -a "$GITHUB_STEP_SUMMARY" || result=$?
echo '```' >> "$GITHUB_STEP_SUMMARY"
exit "$result"
