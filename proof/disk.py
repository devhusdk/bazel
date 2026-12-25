"""Shows how much disk space 50 runfiles trees with one output of 100 MB take. disk.py WORK_DIR BAZEL [MAX_GB]

With MAX_GB, it also checks that the shared copy of an older output is deleted when the server is idle.
"""
import pathlib
import shutil
import subprocess
import sys
import time

work, bazel = pathlib.Path(sys.argv[1]).resolve(), shutil.which(sys.argv[2]) or sys.argv[2]
ws = work / "ws"
ws.mkdir(parents=True)
(ws / "MODULE.bazel").touch()
(ws / "defs.bzl").write_text('''def _tool_impl(ctx):
    tool = ctx.actions.declare_file(ctx.label.name + ".bat")
    ctx.actions.write(tool, "", is_executable = True)
    return DefaultInfo(executable = tool, runfiles = ctx.runfiles(ctx.files.data))

tool = rule(
    implementation = _tool_impl,
    attrs = {"data": attr.label_list(allow_files = True)},
    executable = True,
)
''')
(ws / "BUILD").write_text('''load(":defs.bzl", "tool")

genrule(
    name = "large",
    outs = ["large.bin"],
    cmd = "head -c 100000000 /dev/zero > $@",
    cmd_bat = "fsutil file createnew $@ 100000000",
)

[tool(name = "tool%d" % i, data = [":large"]) for i in range(50)]
''')


def run(*args):
    command = [bazel, "--nohome_rc", "--nosystem_rc", f"--output_user_root={work / 'our'}", *args]
    return subprocess.run(command, cwd=ws, check=True, stdout=subprocess.PIPE, text=True).stdout


print(run("info", "release").strip())
run("build", "//:large")
before = shutil.disk_usage(work).free
run("build", "--enable_runfiles", "//:all")
used = (before - shutil.disk_usage(work).free) / 1e9
print(f"50 runfiles trees with the same output of 0.1 GB take {used:.2f} GB")
if len(sys.argv) > 3:
    store = pathlib.Path(run("info", "output_path").strip()) / "_tmp" / "runfiles"
    sizes = lambda: sorted(file.stat().st_size for file in store.iterdir())
    problems = [] if used <= float(sys.argv[3]) else [f"more than {sys.argv[3]} GB"]
    print("Shared copies after the build:", sizes())
    build_file = ws / "BUILD"
    build_file.write_text(build_file.read_text().replace("100000000", "120000000"))
    run("build", "--enable_runfiles", "//:all")
    print("After a build with a changed output:", sizes())
    if 120000000 not in sizes():
        problems.append("no copy of the changed output")
    # The server deletes unused copies when it was idle for 5 minutes.
    time.sleep(6 * 60)
    print("After 6 idle minutes:", sizes())
    if sizes() != [120000000]:
        problems.append("the old copy is still there")
    run("shutdown")
    sys.exit("; ".join(problems) or 0)
run("shutdown")
