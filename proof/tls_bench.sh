#!/usr/bin/env bash
# Compares the released Bazel with and without netty's native TLS library, downloading the same
# outputs from a remote cache behind TLS on this machine. Both binaries are repacked the same way.
set -euo pipefail
ROUNDS=${ROUNDS:-5}
SMALL_COUNT=${SMALL_COUNT:-4000} SMALL_BYTES=${SMALL_BYTES:-131072}
LARGE_COUNT=${LARGE_COUNT:-16} LARGE_BYTES=${LARGE_BYTES:-134217728}
VERSION=10.0.0-dx11
ROOT=$HOME/tls
mkdir -p "$ROOT"/{bin,jar,cache,ws,certs}
cd "$ROOT"

fetch() { curl -fsSL --retry 3 -o "$2" "$1"; }
fetch "https://github.com/devhusdk/bazel/releases/download/$VERSION/bazel-$VERSION-$BAZEL" bin/orig
fetch "https://github.com/devhusdk/bazel/releases/download/$VERSION/bazel-$VERSION-$BAZEL.sha256" bin/orig.sha256
echo "$(cut -d' ' -f1 bin/orig.sha256)  bin/orig" | sha256sum -c -
fetch "https://github.com/buchgr/bazel-remote/releases/download/v2.6.4/bazel-remote-2.6.4-$REMOTE" bin/bazel-remote
echo "$REMOTE_SHA  bin/bazel-remote" | sha256sum -c -
fetch "https://repo1.maven.org/maven2/io/netty/netty-tcnative-boringssl-static/2.0.84.Final/netty-tcnative-boringssl-static-2.0.84.Final-$NETTY.jar" jar/tcnative.jar
echo "$JAR_SHA  jar/tcnative.jar" | sha256sum -c -
chmod +x bin/bazel-remote

has_lib() { unzip -p "$1" A-server.jar > jar/check.jar; unzip -l jar/check.jar | grep "$LIB" > /dev/null; }
if has_lib bin/orig; then echo "released $BAZEL: has $LIB"; else echo "released $BAZEL: lacks $LIB"; fi

(cd jar && unzip -qo tcnative.jar "META-INF/native/$LIB")
# zip adds .zip to an archive name without a dot, hence .bin.
for arm in java native; do
  mkdir -p "jar/$arm"
  unzip -p bin/orig A-server.jar > "jar/$arm/A-server.jar"
  zip -qd "jar/$arm/A-server.jar" "META-INF/native/$LIB" || true
  if [ "$arm" = native ]; then (cd jar && zip -q native/A-server.jar "META-INF/native/$LIB"); fi
  cp bin/orig "bin/$arm.bin"
  chmod +x "bin/$arm.bin"
  (cd "jar/$arm" && zip -q "$ROOT/bin/$arm.bin" A-server.jar)
  zip -qA "bin/$arm.bin"
done
has_lib bin/native.bin || { echo "native variant lacks $LIB"; exit 1; }
if has_lib bin/java.bin; then echo "java variant has $LIB"; exit 1; fi

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost \
  -addext subjectAltName=DNS:localhost -keyout certs/server.pem -out certs/ca.pem 2>/dev/null
bin/bazel-remote --dir "$ROOT/cache" --max_size 20 --storage_mode uncompressed \
  --grpc_address localhost:9092 --http_address localhost:9080 \
  --tls_cert_file certs/ca.pem --tls_key_file certs/server.pem --access_log_level none \
  > remote.log 2>&1 &
REMOTE_PID=$!
trap 'kill $REMOTE_PID; tail -5 "$ROOT/remote.log"' EXIT

timeout 60 bash -c 'until (exec 3<>/dev/tcp/localhost/9092) 2>/dev/null; do sleep 1; done'

cd ws
touch MODULE.bazel
cat > defs.bzl <<'B'
def _blobs(ctx):
    outs = []
    for i in range(ctx.attr.count):
        out = ctx.actions.declare_file("%s/%d" % (ctx.label.name, i))
        ctx.actions.run_shell(
            outputs = [out],
            command = "head -c %d /dev/urandom > %s" % (ctx.attr.size, out.path),
        )
        outs.append(out)
    return DefaultInfo(files = depset(outs))

blobs = rule(_blobs, attrs = {"count": attr.int(), "size": attr.int()})
B
cat > BUILD.bazel <<B
load(":defs.bzl", "blobs")
blobs(name = "small", count = $SMALL_COUNT, size = $SMALL_BYTES)
blobs(name = "large", count = $LARGE_COUNT, size = $LARGE_BYTES)
B
cat > bazelrc <<B
common --remote_cache=grpcs://localhost:9092 --tls_certificate=$ROOT/certs/ca.pem
common --remote_cache_compression --remote_max_connections=256 --jobs=256
common --remote_download_all --spawn_strategy=local --show_result=0 --noshow_progress
common --repository_cache=$ROOT/repos --experimental_convenience_symlinks=ignore
B

b() { local arm=$1; shift; "$ROOT/bin/$arm.bin" --output_user_root="$ROOT/out-$arm" --nohome_rc --nosystem_rc --bazelrc="$ROOT/ws/bazelrc" "$@"; }
ticks() { awk '{print $14 + $15}' "/proc/$1/stat"; }
HZ=$(getconf CLK_TCK)

b native build //:small //:large
b native shutdown

# A line is: round, arm, server state, target, wall seconds, CPU seconds of the Bazel server and
# of the cache server.
measure() {
  local round=$1 arm=$2 state=$3 target=$4 pid c0 c1 r0 r1 t0 t1
  pid=$(b "$arm" info server_pid 2>/dev/null)
  c0=$(ticks "$pid") r0=$(ticks "$REMOTE_PID") t0=$(date +%s%N)
  b "$arm" build "//:$target" 2> "$ROOT/build.log" || { cat "$ROOT/build.log"; exit 1; }
  t1=$(date +%s%N) c1=$(ticks "$pid") r1=$(ticks "$REMOTE_PID")
  local count; count=$([ "$target" = small ] && echo "$SMALL_COUNT" || echo "$LARGE_COUNT")
  grep -q "$count remote cache hit" "$ROOT/build.log" || { cat "$ROOT/build.log"; echo "not all from the cache"; exit 1; }
  awk -v OFS='\t' -v a="$round" -v b="$arm" -v c="$state" -v d="$target" -v w=$((t1 - t0)) \
    -v x=$((c1 - c0)) -v y=$((r1 - r0)) -v hz="$HZ" \
    'BEGIN {print a, b, c, d, w / 1e9, x / hz, y / hz}' | tee -a "$ROOT/results.tsv"
  local loaded=java
  if grep -q netty_tcnative "/proc/$pid/maps"; then loaded=native; fi
  [ "$loaded" = "$arm" ] || { echo "$arm variant runs with $loaded TLS"; exit 1; }
}

: > "$ROOT/results.tsv"
for round in $(seq 0 "$ROUNDS"); do
  order="java native"; [ $((round % 2)) = 0 ] || order="native java"
  for arm in $order; do
    b "$arm" clean 2>/dev/null
    b "$arm" shutdown
    b "$arm" build --nobuild //:small //:large 2>/dev/null
    for state in cold warm; do
      measure "$round" "$arm" "$state" small
      measure "$round" "$arm" "$state" large
      b "$arm" clean 2>/dev/null
    done
    b "$arm" shutdown
  done
done

python3 - "$ROOT/results.tsv" "$SMALL_COUNT $SMALL_BYTES" "$LARGE_COUNT $LARGE_BYTES" <<'P' | tee -a "$GITHUB_STEP_SUMMARY"
import collections, statistics, sys
size = {n: eval(a.replace(" ", "*")) / 1e9 for n, a in zip(("small", "large"), sys.argv[2:])}
rows = collections.defaultdict(list)
for line in open(sys.argv[1]):
    r, arm, state, target, *values = line.split()
    if r != "0":
        rows[state, target, arm].append([float(v) for v in values])
print("Medians (min-max), round 0 left out. The memory map of each server shows whether the native library is loaded.\n")
print("| server | files | GB | TLS | n | wall s | Bazel CPU s | cache server CPU s |")
print("|---|---|---|---|---|---|---|---|")
for (state, target, arm), v in sorted(rows.items()):
    cells = ["%.2f (%.2f-%.2f)" % (statistics.median(c), min(c), max(c)) for c in zip(*v)]
    print("|", " | ".join([state, target, "%.2f" % size[target], arm, str(len(v))] + cells), "|")
P
