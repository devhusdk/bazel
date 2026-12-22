#!/usr/bin/env bash
# Put bazel-dx9 and bazel-dx10 into <directory>, from their public releases, so no token is needed.
#
#   binaries.sh <directory>
set -euo pipefail
dir=$1
mkdir -p "$dir"
cd "$dir"
for version in dx9 dx10; do
  name=bazel-10.0.0-$version-linux-x86_64
  for file in "$name" "$name.sha256"; do
    curl -fsSL --retry 3 -o "$file" "$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/releases/download/10.0.0-$version/$file"
  done
  sha256sum --check --strict "$name.sha256"
  mv "$name" "bazel-$version"
  chmod +x "bazel-$version"
done
