#!/usr/bin/env bash
# Usage: run.sh BAZEL VARIANT WORKLOAD OUT_DIR|-
# Loads //:WORKLOAD in a fresh server after the external repositories have been fetched, then
# records the load time, the CPU time of the server, the Skyframe node count and the bytes of live
# objects.
set -euo pipefail
bazel=$1 variant=$2 workload=$3 out=$4
cd "$(dirname "$0")/.."
startup=(--ignore_all_rc_files "--output_user_root=$RUNNER_TEMP/root-$variant")
flags=(--nobuild --noshow_progress)

if [[ $out == - ]]; then
  "$bazel" "${startup[@]}" build "${flags[@]}" "//:$workload"
  "$bazel" "${startup[@]}" shutdown
  exit 0
fi

pid=$("$bazel" "${startup[@]}" info server_pid)
cpu_ms() {
  # utime and stime, in ticks of 10 ms.
  sed 's/.*) //' "/proc/$pid/stat" | awk '{print ($12 + $13) * 10}'
}
cpu_start=$(cpu_ms)
start=$(date +%s%N)
"$bazel" "${startup[@]}" build "${flags[@]}" "//:$workload"
end=$(date +%s%N)
cpu=$(($(cpu_ms) - cpu_start))
nodes=$("$bazel" "${startup[@]}" dump --skyframe=count | awk -F'\t' '{n += $NF} END {print n}')
# The class histogram counts live objects after a full GC, to the byte.
"$JAVA_HOME_21_X64/bin/jcmd" "$pid" GC.class_histogram >"$out/$workload-$variant.histogram"
heap=$(awk '$1 == "Total" {print $3}' "$out/$workload-$variant.histogram")
[[ -n $heap ]]
"$bazel" "${startup[@]}" shutdown
printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$workload" "$variant" "$(((end - start) / 1000000))" "$cpu" "$nodes" "$heap" >>"$out/results.tsv"
