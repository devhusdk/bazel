#!/bin/bash
# Benchmark for bazelbuild/bazel#33410 (Merkle tree build pool at maximum thread priority). Not for
# upstream. Mode 0 runs the pool at normal priority (-Ddx.bench.prio=0), mode 1 at maximum. Modes
# alternate round by round, each with its own output base and disk cache. Every round starts from a
# clean output base and a fresh server: the K*CONSUMERS consumers and K trees are disk cache hits
# that need Merkle trees of large tree artifacts, while BURNS CPU-bound local actions keep all cores
# busy. Usage: bench.sh BAZEL ROUNDS OUTDIR
set -u
BZ=$1; ROUNDS=$2; OUT=$3
HERE=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$OUT"
if [[ "${RUNNER_OS:-}" == Windows ]]; then ROOT=C:/b; PY=python; else ROOT=$HOME/b; PY=python3; fi
mkdir -p "$ROOT"
res=$OUT/results.txt; : > "$res"
NCPU=$(nproc 2>/dev/null || echo "$NUMBER_OF_PROCESSORS")

bz() { local m=$1; shift; "$BZ" --nohome_rc --nosystem_rc --output_base="$ROOT/o$m" \
  --host_jvm_args=-Ddx.bench.prio=$m "$@"; }
now() { date +%s%3N; }
prof() { $PY -I "$HERE/profsum.py" "$1" 2>/dev/null || echo "? ?"; }

W=$ROOT/ws; rm -rf "$W"; cp -r "$HERE/ws" "$W"; cd "$W"
printf 'K = %s\nFILES = %s\nCONSUMERS = %s\nBURNS = %s\nWORK = %s\n' \
  "${K:-40}" "${FILES:-2000}" "${CONSUMERS:-3}" "${BURNS:-$((4 * NCPU))}" "${WORK:-30000000}" > params.bzl
cat params.bzl | tee -a "$res"
O=(--spawn_strategy=local --action_env=PATH --jobs=64)

for m in 0 1; do echo "warm $m" > seed.txt
  bz $m build "${O[@]}" --disk_cache="$ROOT/dc$m" //:all > "$OUT/warm_$m.log" 2>&1
  echo "warm-up mode=$m rc=$? $(grep -a -m1 'processes:' "$OUT/warm_$m.log")" | tee -a "$res"; done

for r in $(seq "$ROUNDS"); do for m in 0 1; do
  bz $m clean > /dev/null 2>&1; bz $m shutdown > /dev/null 2>&1
  echo "round $m $r $RANDOM$RANDOM" > seed.txt
  p="$OUT/prio_${m}_$r.json.gz"
  s=$(now); bz $m build "${O[@]}" --disk_cache="$ROOT/dc$m" --noslim_profile --profile="$p" //:all \
    > "$OUT/log_$m" 2>&1; rc=$?; e=$(now)
  echo "prio mode=$m r=$r rc=$rc wallMs=$((e - s)) merkleMs,spawns=$(prof "$p") | $(grep -a -m1 'processes:' "$OUT/log_$m")" | tee -a "$res"
done; done
for m in 0 1; do bz $m shutdown > /dev/null 2>&1; done
echo "== prio on ${RUNNER_OS:-local} $NCPU cpus" | tee -a "$res"
