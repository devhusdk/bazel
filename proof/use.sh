#!/usr/bin/env bash
# Usage: use.sh with-fix|without-fix. Run it in the Bazel checkout, at the start of every step.
# Puts src/main in that state, whatever an earlier step left behind. The tests are always the new ones.
set -euo pipefail
case "$1" in
  with-fix) commit=$HEAD_SHA ;;
  without-fix) commit=$BASE_SHA ;;
  *) exit 2 ;;
esac
git cat-file -e "$commit^{commit}" 2>/dev/null || git fetch -q --no-tags --depth=1 origin "$commit"
git restore --source="$commit" -- src/main
git diff --exit-code --stat "$commit" -- src/main
git diff --exit-code --stat "$HEAD_SHA" -- src/test
echo "src/main is that of $commit ($1)"
