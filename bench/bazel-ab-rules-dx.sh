#!/usr/bin/env bash
# Compare two Bazel binaries on rules_dx, each with (A, B) and without (C, D) in-memory sandbox
# stashes. Run 1 to 4 have the orders A B C D, D C B A, C D A B and B A D C, then they repeat.
#
#   bazel-ab-rules-dx.sh <bazel A> <bazel B> [build target...]
#   bazel-ab-rules-dx.sh summarize <results.tsv>...
#
# A profile of every timed build is kept beside results.tsv.
#
# Pass the binaries themselves, not bazelisk. The build targets default to //cli/...; pass //... for
# the whole repository if the disk has room. RULES_DX_REV picks the commit (default origin/main).
#
# Each binary has its own checkout, whose MODULE.bazel.lock its binary writes first, unmeasured: a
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
# AB_MIN_DISK_GB (free disk that a run waits for), and AB_RUNS (first and last run, default "1 4").
set -euo pipefail

# The ratios compare arms of one round, so rounds from different machines can be put together.
# The profiles are read from the directory of each results.tsv.
summarize() { # results.tsv...
  python3 -I - "$@" <<'PY'
import collections, gzip, json, math, pathlib, statistics, sys

# Two-sided 95% quantiles of Student's t for 1 to 30 degrees of freedom.
T95 = [
    12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
    2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
    2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042,
]


def union_us(spans):
    """Length covered by (thread, start, end) spans, so a span inside another counts once."""
    total, thread, covered = 0, None, 0
    for tid, start, end in sorted(spans):
        if tid != thread:
            thread, covered = tid, start
        total += max(0, end - max(start, covered))
        covered = max(covered, end)
    return total


def profile_seconds(path):
    """Seconds summed over all threads, so they can exceed the wall time."""
    with gzip.open(path) as f:
        events = json.load(f)["traceEvents"]
    sandbox = []
    sums = dict.fromkeys(("delete", "process", "gc", "action"), 0)
    for e in events:
        if e.get("ph") != "X":
            continue
        category, name, duration = e.get("cat"), e["name"], e.get("dur", 0)
        # The work around the sandboxed process: setup, copying outputs, and delete, which stashes.
        if name.startswith("sandbox."):
            sandbox.append((e["tid"], e["ts"], e["ts"] + duration))
        if name == "sandbox.delete":
            sums["delete"] += duration
        elif category == "Sandbox execution process wall time":
            sums["process"] += duration
        elif category == "gc notification":
            sums["gc"] += duration
        elif category == "action processing":
            sums["action"] += duration
    return {
        "profile.sandbox_overhead_s": union_us(sandbox) / 1e6,
        "profile.sandbox_delete_s": sums["delete"] / 1e6,
        "profile.sandbox_process_s": sums["process"] / 1e6,
        "profile.gc_s": sums["gc"] / 1e6,
        "profile.action_s": sums["action"] / 1e6,
    }


samples = collections.defaultdict(lambda: collections.defaultdict(list))
for path in map(pathlib.Path, sys.argv[1:]):
    for line in path.read_text().splitlines():
        run, side, metric, value = line.split("\t")
        samples[metric][side, int(run)].append(float(value.rstrip("MB")))
        # Only a build that finished has a complete profile.
        if metric == "build.wall_s":
            for name, seconds in profile_seconds(path.parent / f"{run}-{side}-build.profile.gz").items():
                samples[name][side, int(run)].append(seconds)
values = {m: {key: statistics.median(v) for key, v in by_arm.items()} for m, by_arm in samples.items()}

print("A dx9, B dx10, C dx9 without in-memory stashes, D dx10 without in-memory stashes\n")
print(f"{'median':28}" + "".join(f"{side:>14}" for side in "ABCD"))
for metric, by_arm in values.items():
    arms = ([v for (side, _), v in by_arm.items() if side == arm] for arm in "ABCD")
    print(f"{metric:28}" + "".join(f"{statistics.median(v):14g}" if v else f"{'none':>14}" for v in arms))


def show(title, ratio, needed):
    print(f"\n{title}\n{'':28}{'mean':>7}  {'95% interval':16}ratio per round")
    for metric, by_arm in values.items():
        each = {}
        for run in sorted({run for _, run in by_arm}):
            arms = [by_arm.get((side, run)) for side in needed]
            if all(arms):  # A ratio needs every arm, and none of them 0.
                each[run] = ratio(*arms)
        if not each:
            continue
        logs = [math.log(r) for r in each.values()]
        mean, interval = statistics.fmean(logs), "-"
        if len(logs) > 1:
            half = T95[len(logs) - 2] * statistics.stdev(logs) / math.sqrt(len(logs))
            interval = f"{math.exp(mean - half):.3f} to {math.exp(mean + half):.3f}"
        rounds = " ".join(f"{run}:{r:.3f}" for run, r in each.items())
        print(f"{metric:28}{math.exp(mean):7.3f}  {interval:16}{rounds}")


show("B/A: dx10 against dx9", lambda a, b: b / a, "AB")
show("D/C: dx10 against dx9, both without in-memory stashes", lambda c, d: d / c, "CD")
show("C/A: dx9 without against with in-memory stashes", lambda a, c: c / a, "AC")
show("D/B: dx10 without against with in-memory stashes", lambda b, d: d / b, "BD")
show("(B/A)/(D/C): the part of the gap that needs in-memory stashes", lambda a, b, c, d: b / a / (d / c), "ABCD")
PY
}

if [[ ${1-} == summarize ]] && (($# > 1)); then
  shift
  summarize "$@"
  exit
fi
if (($# < 2)); then
  sed -n '5,6s/^# \{0,1\}//p' "$0" >&2
  exit 2
fi
declare -A bin=([A]=$(realpath -e "$1") [B]=$(realpath -e "$2"))
bin[C]=${bin[A]}
bin[D]=${bin[B]}
# The arms of one binary share its checkout.
declare -A checkout=([A]=A [B]=B [C]=A [D]=B)
declare -A flags=([A]=--experimental_inmemory_sandbox_stashes [C]=--noexperimental_inmemory_sandbox_stashes)
flags[B]=${flags[A]}
flags[D]=${flags[C]}
shift 2
targets=("$@")
((${#targets[@]})) || targets=(//cli/...)

repo=${AB_REPO:-$HOME/code/rules_dx}
min_disk=${AB_MIN_DISK_GB:-30}
read -r first_run last_run <<<"${AB_RUNS:-1 4}"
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
  (cd "$work/${checkout[$side]}/rules_dx" && exec "${bin[$side]}" --nohome_rc --nosystem_rc --output_base="$ob" "$@")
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
#
# The profile is not slimmed: that merges short events, such as those of the sandbox.
build() { # log, build arguments...
  local log=$1 start end
  shift
  : >"$log" # stop here on a full disk; below it would look like a failed target
  start=$(date +%s%N)
  status=0
  bz build --lockfile_mode=error --keep_going --disk_cache= --remote_cache= --bes_backend= --sandbox_base= \
    --color=no --curses=no "${flags[$side]}" --profile="${log%.log}.profile.gz" --noslim_profile "$@" >"$log" 2>&1 || status=$?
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

orders=("A B C D" "D C B A" "C D A B" "B A D C")
for ((run = first_run; run <= last_run; run++)); do
  read -ra order <<<"${orders[(run - 1) % 4]}"
  for side in "${order[@]}"; do one_run "$run"; done
done

summarize "$results/results.tsv" | tee "$results/summary.txt"
echo "results: $results"
