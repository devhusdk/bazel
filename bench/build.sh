#!/usr/bin/env bash
# Usage: build.sh OUT_DIR
# Builds the Bazel binaries that config.env asks for, one after the other in one output base, so
# that only the first one takes long. OUT_DIR gets bazel-VARIANT for each.
set -euo pipefail
out=$1
source "$(dirname "$0")/config.env"
base=360174686bd18b524ac34b03db8fa9c3e8976eb7
mkdir -p "$out"

git init -q "$RUNNER_TEMP/bazel"
cd "$RUNNER_TEMP/bazel"
git config user.name TrapsterDK
git config user.email 56176095+TrapsterDK@users.noreply.github.com
# Every change adds an entry at the same place of this file.
echo 'DX_PATCHES.md merge=union' >.git/info/attributes
git fetch -q --depth=40 "https://github.com/$GITHUB_REPOSITORY" "$base" ${EXTRACT:+"$EXTRACT"} \
  ${COMPENSATE:+"$COMPENSATE"}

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

git checkout -q --detach "$base"
# Maven Central often answers "429 Too Many Requests", so ask its mirror first. .bazelrc uses this
# file, and no variant changes it, so the lines stay for the later checkouts.
cat >>bazel_downloader.cfg <<'EOF'

rewrite repo1.maven.org/maven2/(.*) https://maven-central.storage-download.googleapis.com/maven2/$1
rewrite (repo1.maven.org)/(.*) https://$1/$2
EOF
build base
if [[ -n $EXTRACT && -n $COMPENSATE ]]; then
  git checkout -q --detach "$EXTRACT"
  build extract
  git checkout -q --detach "$COMPENSATE"
  build compensate
  git merge -q --no-edit "$EXTRACT"
  build extract-compensate
fi
