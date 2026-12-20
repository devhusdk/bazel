#!/usr/bin/env bash
# Usage: bench.sh <bazel A> <bazel B> <bazel C> <runs> <workspace> <out dir>
# Interleaves A, B and C. "cold": fresh output base and empty repository cache. "warm": the same
# output base after `shutdown`. Records wall time and the "parse starlark options" phase.
set -euo pipefail
a=$1 b=$2 c=$3 runs=$4 ws=$5 out=$6
mkdir -p "$out"
root=$out/root
summary=$(cd "$(dirname "$0")" && if [[ $OSTYPE == msys || $OSTYPE == cygwin ]]; then pwd -W; else pwd; fi)/summary.py
cd "$ws"
"$a" --output_user_root="$root" --output_base="$root/warmup" build --nobuild //:t
"$a" --output_user_root="$root" --output_base="$root/warmup" shutdown
run() {
  local v=$1 mode=$2 i=$3 bz ob rc
  bz=$a; [[ $v == B ]] && bz=$b; [[ $v == C ]] && bz=$c
  ob=$root/$v-$i
  rc=$root/rc-$v-$i-$mode
  mkdir -p "$rc"
  local start end
  start=$(date +%s%N)
  "$bz" --output_user_root="$root" --output_base="$ob" build --nobuild \
    --repository_cache="$rc" --profile="$out/$v-$mode-$i.json.gz" //:t > "$out/$v-$mode-$i.log" 2>&1
  end=$(date +%s%N)
  echo "$v $mode $i $(( (end - start) / 1000000 ))" >> "$out/wall.txt"
  "$bz" --output_user_root="$root" --output_base="$ob" shutdown
}
for i in $(seq 1 "$runs"); do
  for v in A B C; do run "$v" cold "$i"; done
  for v in A B C; do run "$v" warm "$i"; done
done
py=$(command -v python3 || command -v python)
"$py" "$summary" "$out" | tee "$out/summary.txt"
