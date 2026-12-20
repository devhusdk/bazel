#!/usr/bin/env bash
# Usage: bench.sh <bazel A> <bazel B> <runs> <workspace> <out dir> <delay ms>
# Loads every package of six rule sets with `query`, with the repos served in memory by a local
# remote repo contents cache whose port has <delay ms> of added latency each way. Each run uses a
# fresh output base and an empty local repository cache. A and B are interleaved.
set -euo pipefail
a=$1 b=$2 runs=$3 ws=$4 out=$5 delay=$6
mkdir -p "$out"
root=$out/root
query='@rules_go//... + @rules_python//... + @rules_java//... + @rules_kotlin//... + @rules_swift//... + @bazel_lib//...'
startup=(--nohome_rc --experimental_remote_repo_contents_cache --output_user_root="$root")
cd "$ws"
q() {
  local bz=$1 ob=$2 tag=$3 start end; shift 3
  start=$(date +%s%N)
  "$bz" "${startup[@]}" --output_base="$ob" query --keep_going --remote_cache=grpc://127.0.0.1:9092 \
    --repository_cache="$ob-rc" "$@" "$query" > /dev/null || [[ $? == 3 ]]
  end=$(date +%s%N)
  echo "$tag $(( (end - start) / 1000000 ))" >> "$out/wall.txt"
  "$bz" "${startup[@]}" --output_base="$ob" shutdown
}
q "$a" "$root/seed-$delay" "seed $delay 0" 2> "$out/seed-$delay.log"
for i in $(seq 1 "$runs"); do
  for v in A B; do
    bz=$a; [[ $v == B ]] && bz=$b
    q "$bz" "$root/$v-$delay-$i" "$v $delay $i" --profile="$out/$v-$delay-$i.json.gz" \
      2> "$out/$v-$delay-$i.log"
  done
done
