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
# Usage: src/train_server_aot.sh <output>
#
# Runs in a rules_dx checkout that its setup-bazel action has prepared, on a
# Linux CI runner, with the Bazel to train as USE_BAZEL_VERSION. The workload
# matters: a cache trained on Bazel's own source tree gains almost nothing in a
# rules_dx build.
#
# The first build fills a local remote cache, the second one, with a new server
# and a new output base, is the training. Both stop at a limit, as a full
# uncached build takes hours. The cache contains strings of the training, such
# as file contents, so this must run on public sources and without secrets.

set -euo pipefail

output=$(realpath -m "$1")
fill_seconds=4800
train_seconds=1500
# A warm rules_dx CI build has about 14,000 to 27,000 lookups.
min_hits=1000

mine=$(dirname "$(realpath "$0")")
tmp=${RUNNER_TEMP:?}/train_server_aot
if [[ -n "${BUILDBUDDY_API_KEY-}" ]]; then
  echo "The training must run without secrets" >&2
  exit 1
fi
mkdir -p "${tmp}/bin" "${tmp}/cas"
until [[ -e "${RUNNER_TEMP}/dx-free-disk/status" ]]; do sleep 2; done

TRAIN_BAZEL=$(command -v bazel)
TRAIN_BASE=$("${TRAIN_BAZEL}" info output_base 2> /dev/null)
export TRAIN_BAZEL TRAIN_BASE
[[ "${TRAIN_BASE}" == /*/* && -d "${TRAIN_BASE}/server" ]]
cp "${mine}/train_server_aot_bazel.py" "${tmp}/bin/bazel"
chmod +x "${tmp}/bin/bazel"

# The cold build, the server and the remote cache need more memory than a warm
# CI build.
sudo fallocate -l 12G "${tmp}/swap"
sudo chmod 600 "${tmp}/swap"
sudo mkswap "${tmp}/swap" > /dev/null
sudo swapon "${tmp}/swap"
echo "common --local_resources=memory=3000" >> user.bazelrc

# Not //src/tools/remote:worker: it has no compression, which rules_dx turns on,
# and no TLS on Linux arm64.
case "$(uname -m)" in
  x86_64) arch=amd64 sum=6a6b64666c2238ec6b49b7b29f5e41e4149de09417a0028897c9bffe40376876 ;;
  aarch64) arch=arm64 sum=295e54fd58841211b00fb204cafc13affc6a13d8946a4520c0ecdce22626ef93 ;;
esac
remote=${tmp}/bazel-remote
curl -fsSL --retry 5 -o "${remote}" \
  "https://github.com/buchgr/bazel-remote/releases/download/v2.6.4/bazel-remote-2.6.4-linux-${arch}"
echo "${sum}  ${remote}" | sha256sum -c -
chmod +x "${remote}"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost \
  -addext subjectAltName=DNS:localhost \
  -keyout "${tmp}/tls.pem" -out "${tmp}/tls.crt" 2> /dev/null
GOMEMLIMIT=1500MiB "${remote}" --dir="${tmp}/cas" --max_size=60 --storage_mode=zstd \
  --grpc_address=127.0.0.1:19092 --http_address=127.0.0.1:19080 \
  --tls_cert_file="${tmp}/tls.crt" --tls_key_file="${tmp}/tls.pem" \
  --access_log_level=none --enable_endpoint_metrics > "${tmp}/remote.log" 2>&1 &
remote_pid=$!
trap 'kill "${remote_pid}" || true' EXIT

function remote_http() {
  curl -fsS --cacert "${tmp}/tls.crt" "https://localhost:19080/$1"
}

for _ in $(seq 60); do
  ! remote_http status > /dev/null 2>&1 || break
  sleep 1
done
remote_http status > /dev/null || { cat "${tmp}/remote.log" >&2; exit 1; }
export BB_ARGS="--remote_cache=grpcs://localhost:19092 --tls_certificate=${tmp}/tls.crt"
export SCOPE="--coverage --output=json //..."

# A stopped build prints no totals, so the hits are counted here.
function hits() {
  remote_http metrics | awk '/^bazel_remote_incoming_requests_total/ && /kind="ac"/ && /status="hit"/ {n += $2} END {print n + 0}'
}

# The server writes the cache in a child process before it exits, which takes
# longer than the client waits for a shutdown.
function stop_server() {
  local pid
  pid=$(cat "${TRAIN_BASE}/server/server.pid.txt" 2> /dev/null || true)
  timeout -s KILL 30 "${TRAIN_BAZEL}" shutdown > /dev/null 2>&1 || true
  for _ in $(seq 600); do
    [[ -n "${pid}" && -d "/proc/${pid}" ]] || return 0
    sleep 1
  done
  echo "Server ${pid} still runs after 600 s" >&2
  return 1
}

# What a rules_dx CI job runs.
function round() {
  export TRAIN_LIMIT=$1
  sudo rm -rf "${TRAIN_BASE:?}" "${RUNNER_TEMP:?}/dx-path"
  (
    trap - EXIT
    export PATH="${tmp}/bin:${PATH}"
    DX_BUILD_DX_FLAGS=--//config:cross_tests bash .github/actions/setup-bazel/build_dx.sh \
      > "${tmp}/setup.log" 2>&1 || { tail -40 "${tmp}/setup.log" >&2; exit 1; }
    # Red when the build is stopped at the limit.
    PATH="${RUNNER_TEMP}/dx-path:${PATH}" bash tools/ci/check.sh > "${tmp}/check.log" 2>&1 || true
  )
  tail -5 "${tmp}/check.log"
}

rm -f "${output}"
# The checked-in lock file is for the Bazel in .bazelversion, and check.sh allows
# no change to it.
"${TRAIN_BAZEL}" mod deps --lockfile_mode=update < /dev/null > /dev/null
stop_server
round "${fill_seconds}"
stop_server
before=$(hits)
echo "startup --host_jvm_args=-XX:AOTCacheOutput=${output}" >> user.bazelrc
round "${train_seconds}"
count=$(($(hits) - before))
stop_server
echo "The training had ${count} action cache hits"
if ((count < min_hits)); then
  echo "That is too few for a warm CI build" >&2
  exit 1
fi
ls -l "${output}"
# The next build of Bazel needs the room.
sudo rm -rf "${TRAIN_BASE:?}" "${tmp}/cas"
