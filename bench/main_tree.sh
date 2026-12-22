#!/usr/bin/env bash
# Generates the "main" workload: the shape of @deep, but in the main repository.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir main
echo 'filegroup(name = "hdrs", srcs = glob(["include/**/*.h"]), visibility = ["//visibility:public"])' >main/BUILD.bazel
mkdir -p main/include/d{1..8}/d{1..8}/d{1..8}/d{1..8}
find main/include -mindepth 1 -type d | while read -r dir; do
  touch "$dir"/header_{1..4}.h
done
