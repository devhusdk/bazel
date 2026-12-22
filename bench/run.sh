#!/usr/bin/env bash
# Usage: run.sh BAZEL VARIANT WORKLOAD OUT_DIR|-
# "-" only fetches the external repositories of //:WORKLOAD. With OUT_DIR, loads //:WORKLOAD in a
# fresh server, then again without a change and, for the workload in the main repository, after
# adding a file. Appends lines with workload, variant, metric and value to OUT_DIR/results.tsv.
set -euo pipefail
bazel=$1 variant=$2 workload=$3 out=$4
cd "$(dirname "$0")/.."
startup=(--ignore_all_rc_files "--output_user_root=$RUNNER_TEMP/root-$variant")
load=("$bazel" "${startup[@]}" build --nobuild --noshow_progress "//:$workload")

if [[ $out == - ]]; then
  "${load[@]}"
  "$bazel" "${startup[@]}" shutdown
  exit 0
fi

pid=$("$bazel" "${startup[@]}" info server_pid)

record() {
  printf '%s\t%s\t%s\t%s\n' "$workload" "$variant" "$1" "$2" >>"$out/results.tsv"
}

cpu_ms() {
  # utime and stime of the server, in ticks of 10 ms.
  sed 's/.*) //' "/proc/$pid/stat" | awk '{print ($12 + $13) * 10}'
}

measure_load() {
  local cpu start end
  cpu=$(cpu_ms)
  start=$(date +%s%N)
  "${load[@]}"
  end=$(date +%s%N)
  record "$1, wall time (ms)" $(((end - start) / 1000000))
  record "$1, CPU time (ms)" $(($(cpu_ms) - cpu))
}

measure_heap() {
  # The class histogram counts live objects after a full GC, to the byte.
  local histogram="$out/$workload-$variant-$2.histogram" heap
  if ! "$JAVA_HOME_21_X64/bin/jcmd" "$pid" GC.class_histogram >"$histogram"; then
    # The times are still worth having.
    echo "::error::no class histogram for $variant, $workload"
    return
  fi
  heap=$(awk '$1 == "Total" {print $3}' "$histogram")
  [[ -n $heap ]]
  record "$1, live heap (bytes)" "$heap"
}

measure_load "1 clean"
record "1 clean, Skyframe nodes" \
  "$("$bazel" "${startup[@]}" dump --skyframe=count | awk -F'\t' '{n += $NF} END {print n}')"
measure_heap "1 clean" clean

for _ in 1 2 3 4 5; do measure_load "2 no change"; done
if [[ $workload == main ]]; then
  added=()
  trap 'rm -f "${added[@]}"' EXIT
  for i in 1 2 3 4 5; do
    added+=("main/include/d$i/d1/added.h")
    touch "${added[-1]}"
    measure_load "3 file added"
  done
fi
measure_heap "4 after the loads above" incremental
"$bazel" "${startup[@]}" shutdown
