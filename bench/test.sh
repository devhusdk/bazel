#!/usr/bin/env bash
# Usage: test.sh COMMIT
# Runs the tests of COMMIT, then again with one part of the change undone at a time: then exactly the
# tests for that part have to fail. Goes on after a failure, and is red at the end if there was one.
set -euo pipefail
commit=$1
gcov -version
git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git fetch -q --depth=1 "https://github.com/TrapsterDK/bazel" "$commit"
git checkout -q -f --detach "$commit"
lib=src/main/java/com/google/devtools/build/lib
java=//src/test/java/com/google/devtools/build/lib/analysis/test:TestActionBuilderTest
unit=//src/test/java/com/google/devtools/build/lib/bazel/google:CoverageCommandUnitTest
shell=//src/test/shell/bazel:bazel_coverage_sh_test
cc=//src/test/shell/bazel:bazel_coverage_cc_released_test_gcc
result=0

# Usage: check NAME FILE SED_SCRIPT [VERDICT_ARGUMENT...]
check() {
  local name=$1 file=$2 script=$3 code=0
  shift 3
  git checkout -q -f "$commit" -- src
  echo "== $name"
  echo "**$name**" >> "$GITHUB_STEP_SUMMARY"
  if [[ -n $script ]]; then
    sed -i "$script" "$file"
    git diff "$commit" -- src
    if [[ $(git diff --numstat "$commit" -- src | cut -f1,2) != $'1\t1' ]]; then
      echo "::error::$name: the sed script did not change exactly one line"
      result=1
      return
    fi
  fi
  bazel test --keep_going --test_output=errors --verbose_failures \
    --build_event_json_file="$RUNNER_TEMP/$name.json" "$java" "$unit" "$shell" "$cc" || code=$?
  python3 "$GITHUB_WORKSPACE/proof/bazel-verdict.py" "$RUNNER_TEMP/$name.json" "$code" \
    "$java" "$unit" "$shell" "$cc" "$@" || result=1
}

check fixed '' ''
check tag-ignored "$lib/analysis/test/TestActionBuilder.java" \
  's/&& !TargetUtils.isNoCoverageTestRule(ruleContext.getRule());/\&\& (true || TargetUtils.isNoCoverageTestRule(ruleContext.getRule()));/' \
  --must-fail "$java" \
  TestActionBuilderTest#testNoCoverageTag_collectsNoCoverage \
  TestActionBuilderTest#testNoCoverageTag_sameActionAsWithoutCoverage \
  --must-fail "$shell" \
  test_no_coverage_tag_runs_test_without_coverage \
  test_no_coverage_tag_shares_result_with_run_without_coverage \
  test_no_coverage_tag_on_all_tests \
  --must-fail "$cc" test_no_coverage_tag
check key-from-configuration "$lib/analysis/test/TestRunnerAction.java" \
  's/fp.addBoolean(isCoverageMode());/fp.addBoolean(configuration.isCodeCoverageEnabled());/' \
  --must-fail "$java" TestActionBuilderTest#testNoCoverageTag_sameActionAsWithoutCoverage \
  --must-fail "$shell" test_no_coverage_tag_shares_result_with_run_without_coverage
check missing-report-is-error "$lib/bazel/coverage/CoverageReportActionBuilder.java" \
  's/Event.warn("Cannot generate/Event.error("Cannot generate/' \
  --must-fail "$shell" test_no_coverage_tag_on_all_tests
exit "$result"
