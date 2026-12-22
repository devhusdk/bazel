"""Generates a header tree without BUILD files below the repository root."""

def _header_tree_impl(rctx):
    result = rctx.execute(["bash", "-c", """
set -eu
gen() {
  local dir=$1 level=$2
  mkdir -p "$dir"
  for f in $(seq 1 %d); do echo "// $dir/$f" > "$dir/header_$f.h"; done
  [ "$level" -lt %d ] || return 0
  for c in $(seq 1 %d); do gen "$dir/d$c" $((level + 1)); done
}
for c in $(seq 1 %d); do gen "include/d$c" 1; done
""" % (rctx.attr.files_per_dir, rctx.attr.depth, rctx.attr.fanout, rctx.attr.fanout)], timeout = 1800)
    if result.return_code:
        fail("generating the header tree failed: " + result.stderr)
    rctx.file("BUILD.bazel", """filegroup(name = "hdrs", srcs = glob(["include/**/*.h"]), visibility = ["//visibility:public"])\n""")

header_tree = repository_rule(
    implementation = _header_tree_impl,
    attrs = {
        "depth": attr.int(mandatory = True),
        "fanout": attr.int(mandatory = True),
        "files_per_dir": attr.int(mandatory = True),
    },
)
