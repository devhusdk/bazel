#!/usr/bin/env bash
# measure.sh LABEL BAZEL TARGET...: analyses the targets in the current workspace with a new server
# and appends a table row to $GITHUB_STEP_SUMMARY. Leaves $OUT/LABEL.actions and $OUT/LABEL.rules.
# Every label uses the same output base, so the action keys of two labels can be compared.
# FLAGS holds extra build flags. ACTIONS=0 skips the action list.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
label=$1 bazel=$2
shift 2
startup=(--nosystem_rc --nohome_rc --output_user_root="$RUNNER_TEMP/root" --host_jvm_args=-Xmx11g)
read -ra extra <<< "${FLAGS:-}"
flags=(--keep_going --lockfile_mode=off "${extra[@]}")
code=0
"$bazel" "${startup[@]}" build --nobuild "${flags[@]}" --build_event_json_file="$OUT/$label.bep" "$@" \
  > "$OUT/$label.log" 2>&1 || code=$?
grep -E '^(ERROR|FATAL)|configured' "$OUT/$label.log" | cut -c1-300 | tail -20 || true
# 1 is a target that failed analysis. The count is still comparable if both binaries report the same errors.
[[ $code == 0 || $code == 1 ]]
"$bazel" "${startup[@]}" config --output=json --dump_all > "$OUT/$label.configs.json"
python3 "$here/count.py" "$label" "$OUT/$label.bep" "$OUT/$label.configs.json" | tee -a "$GITHUB_STEP_SUMMARY"
"$bazel" "${startup[@]}" dump --rules > "$OUT/$label.rules"
echo "$label, most configured rules"
sort -k2 -rn "$OUT/$label.rules" | head -15 || true
if [[ ${ACTIONS:-1} == 1 ]]; then
  code=0
  "$bazel" "${startup[@]}" aquery "${flags[@]}" --output=text --noinclude_commandline --noinclude_artifacts \
    "deps(set($*))" 2> "$OUT/$label.aquery.log" | python3 "$here/actions.py" > "$OUT/$label.actions" || code=$?
  [[ $code == 0 || $code == 1 ]] || { tail -20 "$OUT/$label.aquery.log"; exit 1; }
fi
"$bazel" "${startup[@]}" shutdown
