"""Runs the reproduction of the issue draft on Windows with the released Bazel in USE_BAZEL_VERSION.

Exits 1 unless the second build runs the action again and its output still has the old contents.
"""

import os
import pathlib
import subprocess
import sys
import tempfile

sys.stdout.reconfigure(encoding="utf-8")
DEFS = r'''def _tool_impl(ctx):
    tool = ctx.actions.declare_file(ctx.label.name + ".bat")
    ctx.actions.write(
        output = tool,
        content = "@type \"%~f0.runfiles\\_main\\data\"",
        is_executable = True,
    )
    return DefaultInfo(
        executable = tool,
        runfiles = ctx.runfiles(files = [ctx.file.data]),
    )

tool = rule(
    implementation = _tool_impl,
    attrs = {"data": attr.label(allow_single_file = True)},
    executable = True,
)
'''
BUILD = '''load(":defs.bzl", "tool")

tool(
    name = "tool",
    data = "data",
)

genrule(
    name = "gen",
    outs = ["out.txt"],
    cmd_bat = "call $(location :tool) > $@",
    tools = [":tool"],
)
'''
workspace = pathlib.Path(tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"]))
(workspace / "MODULE.bazel").write_text("")
(workspace / "defs.bzl").write_text(DEFS)
(workspace / "BUILD").write_text(BUILD)
# "set flags=..." in the issue.
env = dict(os.environ, flags="--enable_runfiles --nobuild_runfile_links --spawn_strategy=local")


def run(command):
    """Runs a command line of the issue with cmd.exe and returns its stdout and stderr."""
    result = subprocess.run(
        command, shell=True, cwd=workspace, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    stdout = result.stdout.decode("utf-8", "replace")
    stderr = result.stderr.decode("utf-8", "replace")
    print(f"> {command}\n{stdout}{stderr}", flush=True)
    if result.returncode != 0:
        sys.exit(f"exit code {result.returncode}")
    return stdout, stderr


print("```")
run("bazel info release")
outputs = []
for contents in "one", "two":
    run(f"echo {contents}> data")
    build_log = run("bazel --nowindows_enable_symlinks build %flags% //:gen")[1]
    outputs.append(run(r"type bazel-bin\out.txt")[0].strip())
run("bazel shutdown")
ran_again = "1 local" in build_log
reproduced = outputs == ["one", "one"] and ran_again
print("```")
print(f"{'GREEN' if reproduced else 'RED'}: out.txt was {outputs}, expected ['one', 'one']; "
      f"the second build ran the action again: {ran_again}")
sys.exit(0 if reproduced else 1)
