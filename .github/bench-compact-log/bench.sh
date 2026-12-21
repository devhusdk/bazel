#!/usr/bin/env bash
# Usage: bench.sh <bazel A> <bazel B> <runs> <workspace> <out dir>
# Times a build whose actions are all disk cache hits with --execution_log_compact_file, while
# busy loops keep every CPU saturated, as on a loaded CI runner. Interleaves A and B. The cache
# hits have tree outputs, which the log walks on the filesystem, and a source directory input.
set -euo pipefail
a=$1 b=$2 runs=$3 ws=$4 out=$5
mkdir -p "$out"
trap 'touch "$out/stop"' EXIT
root=$out/root
dc=$out/dc
here=$(cd "$(dirname "$0")" && if [[ $OSTYPE == msys || $OSTYPE == cygwin ]]; then pwd -W; else pwd; fi)
py=$(command -v python3 || command -v python)
ncpu=$("$py" -c 'import os; print(os.cpu_count())')
flags=(--disk_cache="$dc" --jobs=2000 --noshow_progress)
cd "$ws"
# A source directory of 20,000 files, as toolchains and SDKs in external repositories have.
"$py" -c '
import os
for d in range(200):
    os.makedirs("big/d%d" % d, exist_ok=True)
    for f in range(100):
        with open("big/d%d/f%d" % (d, f), "w") as out:
            out.write(("%d %d " % (d, f)) * 128)
'
# Populate the disk cache.
"$a" --output_user_root="$root" --output_base="$root/A" build "${flags[@]}" //:all > "$out/populate.log" 2>&1
run() {
  local v=$1 i=$2 bz start end
  bz=$a; [[ $v == B ]] && bz=$b
  "$bz" --output_user_root="$root" --output_base="$root/$v" clean
  rm -f "$out/stop"
  for _ in $(seq 1 $((2 * ncpu))); do "$py" "$here/burn.py" "$out/stop" & done
  start=$(date +%s%N)
  "$bz" --output_user_root="$root" --output_base="$root/$v" build "${flags[@]}" \
    --execution_log_compact_file="$out/$v-$i.zst" --profile="$out/$v-$i.json.gz" \
    //:all > "$out/$v-$i.log" 2>&1
  end=$(date +%s%N)
  touch "$out/stop"
  wait
  echo "$v $i $(( (end - start) / 1000000 ))" >> "$out/wall.txt"
}
for i in $(seq 1 "$runs"); do
  for v in A B; do run "$v" "$i"; done
done
for v in A B; do bz=$a; [[ $v == B ]] && bz=$b; "$bz" --output_user_root="$root" --output_base="$root/$v" shutdown || true; done
"$py" "$here/summary.py" "$out" | tee "$out/summary.txt"
