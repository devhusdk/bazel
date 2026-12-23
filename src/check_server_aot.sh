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

# Checks that a Linux Bazel binary built with //src:server_aot_cache uses the
# cache after a fresh install, and that its server starts without the cache when
# the cache doesn't fit.
#
# Usage: src/check_server_aot.sh <bazel>

set -euo pipefail

bazel=$(realpath "$1")
tmp=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/check_server_aot.XXXXXXXX")
startup=(--ignore_all_rc_files --output_user_root="${tmp}/root")

function cleanup() {
  "${bazel}" "${startup[@]}" shutdown > /dev/null 2>&1 || true
  chmod -R u+w "${tmp}"
  rm -rf "${tmp}"
}
trap cleanup EXIT

mkdir "${tmp}/ws"
cd "${tmp}/ws"
touch MODULE.bazel

# Starts a new server with the given startup options and checks whether it has
# mapped the cache.
function check() {
  local expected=$1 pid actual=unused
  shift
  "${bazel}" "${startup[@]}" shutdown
  pid=$("${bazel}" "${startup[@]}" "$@" info server_pid 2> "${tmp}/err") \
    || { cat "${tmp}/err" >&2; return 1; }
  if grep -q '/server\.aot$' "/proc/${pid}/maps"; then actual=used; fi
  echo "cache ${actual} with: ${*:-default options}"
  [[ "${actual}" == "${expected}" ]] || {
    echo "expected the cache to be ${expected}" >&2
    cat "$("${bazel}" "${startup[@]}" "$@" info output_base)/server/jvm.out" >&2
    return 1
  }
}

check used
check used --host_jvm_args=-XX:+UseParallelGC
# As on a CPU with fewer features than the one of the training: the JVM must drop
# the machine code in the cache and still start.
case "$(uname -m)" in
  x86_64) check used --host_jvm_args=-XX:UseAVX=0 ;;
  aarch64) check used --host_jvm_args=-XX:UseSVE=0 ;;
esac
check unused --host_jvm_args=-XX:+UseZGC
check unused --host_jvm_args=-Xshare:off
check unused --host_jvm_args=-XX:AOTCacheOutput="${tmp}/new.aot"

# An mtime that the client accepts, but not the one the cache was created with.
install_base=$("${bazel}" "${startup[@]}" info install_base)
touch -d 2099-01-01T00:00:00Z "${install_base}/A-server.jar"
check unused
