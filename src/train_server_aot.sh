#!/usr/bin/env bash
#
# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Creates the AOT cache of the Bazel server, see //src:server_aot_cache.
#
# Usage: src/train_server_aot.sh <bazel> <remote worker> <output>
#
# Runs one server of <bazel> through analysis, local actions, remote cache hits
# and queries in this source tree. The JVM writes the cache when it exits. The
# remote cache is //src/tools/remote:worker, so that no credentials are needed:
# the cache can contain strings from the machine it was created on.

set -euo pipefail

bazel=$(realpath "$1")
worker=$(realpath "$2")
output=$(realpath -m "$3")
cd "$(dirname "$0")/.."

tmp=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/train_server_aot.XXXXXXXX")
worker_pid=
startup=(--nosystem_rc --nohome_rc --output_user_root="${tmp}/root"
  --host_jvm_args=-XX:AOTCacheOutput="${output}")

function run() {
  "${bazel}" "${startup[@]}" "$@"
}

function cleanup() {
  # Not with a shutdown command: it could start a server that writes the cache
  # again.
  pkill -KILL -F "$(echo "${tmp}"/root/*/server/server.pid.txt)" 2> /dev/null || true
  [[ -z "${worker_pid}" ]] || kill "${worker_pid}" || true
  chmod -R u+w "${tmp}"
  rm -rf "${tmp}"
}
trap cleanup EXIT

mkdir -p "${tmp}/work" "${tmp}/cas"
"${worker}" --work_path="${tmp}/work" --cas_path="${tmp}/cas" --listen_port=0 \
  --grpc_port_file="${tmp}/port" > "${tmp}/worker.log" 2>&1 &
worker_pid=$!
for _ in $(seq 60); do
  [[ ! -s "${tmp}/port" ]] || break
  sleep 1
done
[[ -s "${tmp}/port" ]] || { cat "${tmp}/worker.log" >&2; exit 1; }

# The checked-in lockfile is the one of the Bazel in .bazelversion.
common=(--lockfile_mode=off --color=no --curses=no --show_progress_rate_limit=60)
cached=("${common[@]}" --remote_cache="grpc://localhost:$(< "${tmp}/port")"
  --build_event_json_file="${tmp}/bep.json" --profile="${tmp}/profile.gz")
targets=(
  //src/main/cpp/util:all
  //src/main/java/com/google/devtools/common/options
  //src/main/java/net/starlark/java/eval
)

rm -f "${output}"
run build "${common[@]}" --nobuild //src:bazel
run build "${cached[@]}" "${targets[@]}"
for download in toplevel minimal all; do
  run clean
  run build "${cached[@]}" --remote_download_outputs="${download}" "${targets[@]}"
done
run query "${common[@]}" 'deps(//src:bazel)' > /dev/null
run cquery "${common[@]}" 'deps(//src:bazel)' > /dev/null

# The server writes the cache in a child process before it exits, which takes
# longer than the client waits for a shutdown.
pid=$(run info "${common[@]}" server_pid)
timeout -s KILL 30 "${bazel}" "${startup[@]}" shutdown || true
for _ in $(seq 600); do
  kill -0 "${pid}" 2> /dev/null || break
  sleep 1
done
if kill -0 "${pid}" 2> /dev/null || [[ ! -s "${output}" ]]; then
  echo "The server did not write ${output}" >&2
  exit 1
fi
ls -l "${output}"
