#!/usr/bin/env bash
# Put bazel-dx9, from its release, and bazel-dx10 into <directory>. The dx10 binary comes from the
# newest run of dx-release.yml whose commit has the tree $DX10_TREE, so a run of an older state of
# the branch is never measured by mistake.
#
#   binaries.sh <directory>
set -euo pipefail
dir=$1
repo=$GITHUB_REPOSITORY
mkdir -p "$dir/dx9" "$dir/dx10"

gh release download 10.0.0-dx9 -R "$repo" -D "$dir/dx9" -p 'bazel-10.0.0-dx9-linux-x86_64*'
(cd "$dir/dx9" && sha256sum --check --strict ./*.sha256)
mv "$dir/dx9/bazel-10.0.0-dx9-linux-x86_64" "$dir/bazel-dx9"

found=
while read -r run sha; do
  [[ $(gh api "repos/$repo/git/commits/$sha" -q .tree.sha) == "$DX10_TREE" ]] || continue
  if gh run download "$run" -R "$repo" -n bazel-linux-x86_64 -D "$dir/dx10"; then
    found=$run
    break
  fi
done < <(gh run list -R "$repo" -w dx-release.yml -b dx-10.0.0-dx10 -L 20 --json databaseId,headSha \
  -q '.[] | "\(.databaseId) \(.headSha)"')
if [[ -z $found ]]; then
  echo "no run of dx-release.yml has a Linux binary of the tree $DX10_TREE" >&2
  exit 1
fi
mv "$dir/dx10/bazel-10.0.0-dx10-linux-x86_64" "$dir/bazel-dx10"

chmod +x "$dir"/bazel-dx*
echo "dx10 from run $found"
sha256sum "$dir"/bazel-dx*
