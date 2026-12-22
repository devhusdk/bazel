#!/usr/bin/env bash
# Fetches a repo, adds a damaged entry to its marker file and builds again with a new server.
# Usage: damaged_marker.sh BAZEL crash|refetch
set -euo pipefail

bazel=$1
expected=$2
work=$(mktemp -d)
log=$work/log
mkdir "$work/ws"
cd "$work/ws"
touch BUILD.bazel
cat > MODULE.bazel <<'EOF'
repo = use_repo_rule("//:repo.bzl", "repo")
repo(name = "r")
EOF
cat > repo.bzl <<'EOF'
def _repo_impl(ctx):
    print("RULE OF R RUNS")
    ctx.file("BUILD.bazel", "filegroup(name = 'f')")

repo = repository_rule(_repo_impl)
EOF

# Every build starts a new server, so that Bazel reads the marker file.
build() {
  code=0
  "$bazel" --output_base="$base" build --repo_contents_cache= @r//:f > "$log" 2>&1 || code=$?
  fetched=no
  if grep -q "RULE OF R RUNS" "$log"; then fetched=yes; fi
  # A crashed server is already gone.
  "$bazel" --output_base="$base" shutdown > /dev/null 2>&1 || true
}

check() {
  echo "$1: exit code $code, fetched: $fetched"
  if [[ "$code $fetched" != "$2" ]]; then
    cat "$log"
    echo "WRONG, expected: $2"
    exit 1
  fi
}

i=0
for entry in 'FILE:@@foo x' 'FILE:foo x'; do
  i=$((i + 1))
  base=$work/base$i
  build
  check "first build" "0 yes"
  # Without this, a new fetch below could have another cause than the damaged entry.
  build
  check "same marker file" "0 no"
  markers=("$base"/external/@*r.marker)
  [[ ${#markers[@]} == 1 && -f ${markers[0]} ]]
  printf '\n%s\n' "$entry" >> "${markers[0]}"
  build
  if [[ $expected == crash ]]; then
    check "marker file with '$entry'" "37 no"
    grep -m 5 -E 'crashed|Unrecoverable error|Caused by|RepoCacheFriendlyPath' "$log"
  else
    check "marker file with '$entry'" "0 yes"
  fi
done
