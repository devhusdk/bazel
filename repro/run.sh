#!/usr/bin/env bash
# Usage: run.sh release|change BAZEL
# Runs the example of the issue. A release must never send more than 4 requests at once, and the
# change must send more.
set -euo pipefail
dir=$(mktemp -d)
cp "$GITHUB_WORKSPACE"/repro/{server.py,MODULE.bazel,BUILD,ext.bzl} "$dir"
cd "$dir"
python3 server.py > server.log &
trap 'kill %1' EXIT
sleep 2
"$2" version | grep 'Build label' || true
"$2" shutdown
"$2" info release
start=$EPOCHREALTIME
"$2" fetch --repository_cache= --repo_contents_cache= --loading_phase_threads=4 --http_max_parallel_downloads=64 @hub//:all
python3 -c "print('seconds: %.1f' % ($EPOCHREALTIME - $start))"
"$2" shutdown
most=$(tail -n1 server.log | grep -o '[0-9]*$')
echo "requests at once: $most"
if [[ $1 == release ]]; then ((most == 4)); else ((most > 4)); fi
