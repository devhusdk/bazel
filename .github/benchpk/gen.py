"""Writes a Bzlmod workspace with 36 flag aliases and many genrules that use exec tools."""
import os
import sys

root, packages, per_package = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
os.makedirs(os.path.join(root, "flags"), exist_ok=True)
aliases = 36
with open(os.path.join(root, "MODULE.bazel"), "w") as f:
    f.write('module(name = "bench")\n')
    for i in range(aliases):
        f.write(f'flag_alias(name = "bench_alias_{i}", starlark_flag = "//flags:f{i}")\n')
with open(os.path.join(root, "flags", "defs.bzl"), "w") as f:
    f.write("def _impl(ctx):\n    return []\n\n"
            "bool_setting = rule(implementation = _impl, build_setting = config.bool(flag = True))\n")
with open(os.path.join(root, "flags", "BUILD"), "w") as f:
    f.write('load(":defs.bzl", "bool_setting")\n\n')
    for i in range(aliases):
        f.write(f'bool_setting(name = "f{i}", build_setting_default = False, visibility = ["//visibility:public"])\n')
for p in range(packages):
    d = os.path.join(root, f"p{p}")
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "BUILD"), "w") as f:
        f.write('genrule(name = "tool", outs = ["tool.sh"], cmd = "echo true > $@", executable = True)\n')
        for t in range(per_package):
            srcs = f'[":g{t - 1}"]' if t else "[]"
            f.write(f'genrule(name = "g{t}", srcs = {srcs}, outs = ["g{t}.txt"], tools = [":tool"], cmd = "$(location :tool) > $@")\n')
