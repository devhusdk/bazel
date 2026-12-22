#!/usr/bin/env bash
# Compare two Bazel binaries on rules_dx, in alternating runs (A B, B A, A B).
#
#   bazel-ab-rules-dx.sh <bazel A> <bazel B> [build target...]
#   bazel-ab-rules-dx.sh summarize <results.tsv>...
#
# Pass the binaries themselves, not bazelisk. The build targets default to //cli/...; pass //... for
# the whole repository if the disk has room. RULES_DX_REV picks the commit (default origin/main).
#
# Each side has its own checkout, whose MODULE.bazel.lock its binary writes first, unmeasured: a
# binary ignores a lock of another version, and would evaluate every module extension again.
#
# Every run gets a fresh output base: `//... --nobuild`, heap after GC, node count, no-op time, then
# the build with the peak size of the sandbox directory, and heap, node count and no-op time again.
# Disk and remote caches are off, so both sides run every action. The repository caches are the
# user's shared ones, filled for both binaries by an unmeasured pass.
#
# It works in its own clones, and shuts down its servers and deletes the clones and the output bases
# when it exits. Results stay in ~/.cache/rules-dx-orchestration/ab/<time>/.
#
# For other machines: AB_REPO (a rules_dx clone), AB_RESULTS and AB_WORK (existing directories),
# AB_MIN_DISK_GB (free disk that a run waits for), and AB_RUNS (first and last run, default "1 3").
set -euo pipefail

# B/A compares the two sides of one run, so runs from different machines can be put together.
summarize() { # results.tsv...
  python3 -I - "$@" <<'PY'
import collections, statistics, sys

values = collections.defaultdict(lambda: collections.defaultdict(lambda: collections.defaultdict(list)))
for path in sys.argv[1:]:
    for line in open(path):
        run, side, metric, value = line.rstrip("\n").split("\t")
        values[metric][side][run].append(float(value.rstrip("MB")))
print(f"{'median':28}{'A':>14}{'B':>14}{'B/A':>8}   {'B/A per run':24} range A | range B")
for metric, sides in values.items():
    a, b = ({run: statistics.median(v) for run, v in sides[s].items()} for s in "AB")
    ratios = [b[run] / a[run] for run in sorted(a) if a[run] and run in b]
    ratio = f"{statistics.median(ratios):.3f}" if ratios else "-"
    each = " ".join(f"{r:.3f}" for r in ratios)
    middle = "".join(f"{statistics.median(s.values()):14g}" if s else f"{'none':>14}" for s in (a, b))
    flat = [[v for run in sides[s].values() for v in run] for s in "AB"]
    spread = " | ".join(f"{min(s):g}-{max(s):g}" if s else "none" for s in flat)
    print(f"{metric:28}{middle}{ratio:>8}   {each:24} {spread}")
PY
}

if [[ ${1-} == summarize ]] && (($# > 1)); then
  shift
  summarize "$@"
  exit
fi
if (($# < 2)); then
  sed -n '4,8s/^# \{0,1\}//p' "$0" >&2
  exit 2
fi
declare -A bin=([A]=$(realpath -e "$1") [B]=$(realpath -e "$2"))
shift 2
targets=("$@")
((${#targets[@]})) || targets=(//cli/...)

repo=${AB_REPO:-$HOME/code/rules_dx}
min_disk=${AB_MIN_DISK_GB:-30}
read -r first_run last_run <<<"${AB_RUNS:-1 3}"
rev=$(git -C "$repo" rev-parse --verify "${RULES_DX_REV:-origin/main}^{commit}")
results=${AB_RESULTS:-$HOME/.cache/rules-dx-orchestration/ab/$(date -u +%Y%m%dT%H%M%SZ)}
mkdir -p "$results"
# Not /tmp: it is a tmpfs, so the output bases would use up the memory being measured.
work=$(mktemp -d "${AB_WORK:-$HOME/.cache}/bazel-ab.XXXXXX")
side=
ob=
sampler=

# The home and system rc files stay out: they can set caches, and hold credentials.
bz() {
  (cd "$work/$side/rules_dx" && exec "${bin[$side]}" --nohome_rc --nosystem_rc --output_base="$ob" "$@")
}

drop_output_base() {
  [[ -n $ob ]] || return 0
  bz shutdown >/dev/null 2>&1 || true
  chmod -R u+w "$ob" 2>/dev/null || true
  rm -rf "$ob"
  ob=
}

cleanup() {
  [[ -z $sampler ]] || kill "$sampler" 2>/dev/null || true
  drop_output_base
  rm -rf "$work"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Wait up to 30 minutes for the disk, 6 GB of memory and a load under 60.
wait_for_machine() {
  local disk mem load
  for ((i = 0; i < 60; i++)); do
    disk=$(df --output=avail -BG "$work" | tail -1 | tr -dc 0-9)
    mem=$(awk '/^MemAvailable/ {print int($2 / 1048576)}' /proc/meminfo)
    load=$(cut -d. -f1 /proc/loadavg)
    if ((disk >= min_disk && mem >= 6 && load < 60)); then return 0; fi
    echo "waiting: ${disk} GB disk, ${mem} GB memory, load ${load}" >&2
    sleep 30
  done
  echo "the machine is too busy; giving up" >&2
  return 1
}

record() { # run, metric, value
  printf '%s\t%s\t%s\t%s\n' "$1" "$side" "$2" "$3" | tee -a "$results/results.tsv"
}

# Run a build and set `seconds` and `status`. Exit code 1 is a target that failed under --keep_going;
# it is recorded, so a difference between the sides shows. Any other failure stops the comparison.
build() { # log, build arguments...
  local log=$1 start end
  shift
  : >"$log" # stop here on a full disk; below it would look like a failed target
  start=$(date +%s%N)
  status=0
  bz build --lockfile_mode=error --keep_going --disk_cache= --remote_cache= --bes_backend= --sandbox_base= \
    --color=no --curses=no "$@" >"$log" 2>&1 || status=$?
  end=$(date +%s%N)
  seconds=$(awk -v ns=$((end - start)) 'BEGIN {printf "%.2f", ns / 1e9}')
  if ((status > 1)); then
    echo "build exited with $status, see $log" >&2
    tail -20 "$log" >&2
    return 1
  fi
}

# Heap, node count and no-op time of the state the previous build left.
measure_state() { # run, phase, build arguments...
  local run=$1 phase=$2 log=$results/$1-$side-$2
  shift 2
  record "$run" "$phase.heap_after_gc" "$(bz info used-heap-size-after-gc 2>/dev/null)"
  bz dump --skyframe=count >"$log-nodes.txt" 2>/dev/null
  record "$run" "$phase.nodes" \
    "$(bz dump --skyframe=summary 2>/dev/null | awk '/^Node count:/ {print $3}')"
  for i in 1 2 3; do
    build "$log-noop$i.log" "$@"
    record "$run" "$phase.noop_s" "$seconds"
  done
}

# Keep the largest size of the sandbox directory, in MiB, in a file.
sample_sandbox() { # file
  local peak=0 size
  echo 0 >"$1"
  while true; do
    # du reports the files deleted under it as errors; its total is still the best estimate.
    size=$({ du -s -BM "$ob/sandbox" 2>/dev/null || true; } | tr -dc '0-9\t' | cut -f1)
    if ((${size:-0} > peak)); then
      peak=$size
      echo "$peak" >"$1"
    fi
    sleep 1
  done
}

one_run() { # run
  local run=$1 log=$results/$1-$side
  wait_for_machine
  ob=$work/ob-$run-$side
  bz info release >/dev/null 2>&1 # start the server outside the timed commands

  build "$log-analysis.log" --nobuild //...
  record "$run" analysis.wall_s "$seconds"
  record "$run" analysis.exit "$status"
  measure_state "$run" analysis --nobuild //...

  sample_sandbox "$work/peak" &
  sampler=$!
  build "$log-build.log" "${targets[@]}"
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  sampler=
  record "$run" build.wall_s "$seconds"
  record "$run" build.exit "$status"
  record "$run" build.sandbox_peak_mib "$(cat "$work/peak")"
  measure_state "$run" build "${targets[@]}"
  drop_output_base
}

wait_for_machine

{
  echo "rules_dx $rev"
  echo "build targets: ${targets[*]}"
} | tee "$results/setup.txt"
for side in A B; do
  ob=$work/ob-warm-$side
  src=$work/$side/rules_dx
  git clone --quiet --shared --no-checkout "$repo" "$src"
  git -C "$src" checkout --quiet --detach "$rev"
  echo "$side: ${bin[$side]} ($(bz info release 2>/dev/null))" | tee -a "$results/setup.txt"
  bz mod deps --lockfile_mode=update >"$results/lock-$side.log" 2>&1 || {
    tail -20 "$results/lock-$side.log" >&2
    exit 1
  }
  cp "$src/MODULE.bazel.lock" "$results/lock-$side.json"
  build "$results/warm-$side.log" --nobuild //...
  drop_output_base
done

for ((run = first_run; run <= last_run; run++)); do
  order=(A B)
  ((run % 2)) || order=(B A)
  for side in "${order[@]}"; do one_run "$run"; done
done

summarize "$results/results.tsv" | tee "$results/summary.txt"
echo "results: $results"
