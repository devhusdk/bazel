#!/usr/bin/env bash
# Builds //src:bazel, trains an AOT cache with it, builds it again with the cache, and compares the
# two in the checkout in the current directory.
set -euo pipefail
proof=$(cd "$(dirname "$0")" && pwd)
plain=$RUNNER_TEMP/bazel-plain
aot=$RUNNER_TEMP/bazel-aot
root=$HOME/bazel-compare
printf '%s\n' \
  'rewrite (repo1.maven.org)/maven2/(.*) https://maven-central.storage-download.googleapis.com/maven2/$2' \
  'rewrite (repo1.maven.org)/(.*) https://$1/$2' >> bazel_downloader.cfg

bazel build -c opt //src:bazel
cp bazel-bin/src/bazel "$plain"

# The training compiles something, so it has the execution phase too.
train=("$plain" --output_user_root="$root" --host_jvm_args=-XX:AOTCacheOutput="$PWD/src/server.aot")
"${train[@]}" build //src/main/java/com/google/devtools/build/lib/vfs
"${train[@]}" build --nobuild //src/main/java/com/google/devtools/build/lib/bazel:BazelServer
pid=$("${train[@]}" info server_pid)
"${train[@]}" shutdown
# The server writes the cache before it exits.
timeout 600 bash -c 'while kill -0 "$1" 2> /dev/null; do sleep 1; done' - "$pid"
ls -l src/server.aot

bazel build -c opt --//src:server_aot_cache=//src:server.aot //src:bazel
cp bazel-bin/src/bazel "$aot"
bazel shutdown
python3 -I "$proof/compare.py" "$plain" "$aot" "$root"
