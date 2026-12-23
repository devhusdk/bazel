#!/usr/bin/env bash
# Usage: repro.sh BAZEL ROUNDS
# Each round puts a sparse file of 100 to 999 GB in the disk cache, which a garbage collection deletes
# after the build, and checks that the next command reaches the same server.
set -euo pipefail
bazel=$1 rounds=$2
root=$(mktemp -d)
mkdir -p "$root/ws" "$root/cache/cas/00"
cd "$root/ws"
touch MODULE.bazel
echo 'genrule(name = "g", outs = ["g.txt"], cmd = "echo hi > $@")' > BUILD.bazel
bz() { "$bazel" --nohome_rc --nosystem_rc --output_base="$root/ob" "$@"; }
flags=(--disk_cache="$root/cache" --disk_cache_gc_max_size=1M --disk_cache_gc_idle_delay=0s)
lost=0 killed=0 deleted=0 overflow=0
for ((i = 0; i < rounds; i++)); do
  truncate -s "$((RANDOM % 900 + 100))G" "$root/cache/cas/00/$(sha256sum <<<"$i" | cut -d' ' -f1)"
  bz build "${flags[@]}" //:g > "$root/build.log" 2>&1 || { cat "$root/build.log" >&2; exit 1; }
  before=$(cat "$root/ob/server/server.pid.txt")
  log=$(readlink -f "$root/ob/java.log")
  sleep 1
  [[ -n $(ls -A "$root/cache/cas/00") ]] || deleted=$((deleted + 1))
  bz info server_pid > "$root/info.log" 2>&1 || { cat "$root/info.log" >&2; exit 1; }
  if [[ $before != "$(cat "$root/ob/server/server.pid.txt")" ]]; then
    lost=$((lost + 1))
    if grep -q 'StringUtilities.bytesCountToDisplayString' "$log"; then overflow=$((overflow + 1)); fi
  fi
  if grep -q 'Killed non-responsive' "$root/info.log"; then killed=$((killed + 1)); fi
done
echo "rounds=$rounds deleted=$deleted server_lost=$lost with_the_stack=$overflow killed_non_responsive=$killed"
bz shutdown > /dev/null 2>&1
chmod -R u+w "$root"
rm -rf "$root"
