"""Creates and updates runfiles trees while a program from another tree uses the shared copy. in_use.py WORK_DIR BAZEL

Reports each case separately and fails if one of them does.
"""
import ctypes
import os
import pathlib
import shutil
import stat
import subprocess
import sys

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

[genrule(
    name = "copy_" + name,
    srcs = [name + "_src.exe"],
    outs = [name + ".exe"],
    cmd_bat = "copy $< $@",
) for name in ["running", "open"]]

[tool(name = "running_" + tree, data = [":running.exe"]) for tree in ["user", "updated"]]

[tool(name = "open_" + tree, data = [":open.exe"]) for tree in ["user", "updated", "dropped", "new"]]
''')
for name in ("running", "open"):
    shutil.copyfile(r"C:\Windows\System32\cmd.exe", ws / f"{name}_src.exe")


def run(*args):
    command = [bazel, "--nohome_rc", "--nosystem_rc", f"--output_user_root={work / 'our'}", *args]
    return subprocess.run(command, cwd=ws, stdout=subprocess.PIPE, text=True)


def build(*targets):
    return run("build", "--enable_runfiles", *targets).returncode


bin_dir = pathlib.Path(run("info", "bazel-bin").stdout.strip())
failed = []


def entry(name, tree):
    return bin_dir / f"{name}_{tree}.bat.runfiles" / "_main" / f"{name}.exe"


def check(case, name, tree):
    '''Builds the tree and checks that it has the current contents, in another file than the one in use.'''
    code = build(f"//:{name}_{tree}")
    path = entry(name, tree)
    if code:
        problem = f"the build exits with {code}"
    elif path.read_bytes() != (ws / f"{name}_src.exe").read_bytes():
        problem = "the tree has other contents"
    elif os.path.samefile(path, entry(name, "user")):
        problem = "the tree has a link to the file in use"
    else:
        problem = None
    print(f"{'FAILED' if problem else 'ok'}: {case}{': ' + problem if problem else ''}", flush=True)
    if problem:
        failed.append(case)


def change(name):
    with open(ws / f"{name}_src.exe", "ab") as file:
        file.write(b"new")


if build("//:running_user", "//:running_updated", "//:open_user", "//:open_updated", "//:open_dropped"):
    sys.exit("the first build failed")
for name in ("running", "open"):
    if not os.path.samefile(entry(name, "user"), entry(name, "updated")):
        sys.exit("the trees don't share a copy")

with subprocess.Popen(
    [entry("running", "user"), "/d", "/q", "/k"], stdin=subprocess.PIPE, stdout=subprocess.DEVNULL
) as process:
    change("running")
    check("update a tree while the .exe of another tree is running", "running", "updated")
    if process.poll() is not None:
        sys.exit("the program has ended too early")
    process.communicate(b"exit\r\n")

# Deleting a link changes the ChangeTime of the copy, so Bazel has to read it before the next use.
os.chmod(entry("open", "dropped"), stat.S_IWRITE)
os.remove(entry("open", "dropped"))
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.CreateFileW.restype = ctypes.c_void_p
kernel32.CreateFileW.argtypes = [
    ctypes.c_wchar_p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p,
    ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p,
]
kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
GENERIC_READ, NOT_SHARED, OPEN_EXISTING = 0x80000000, 0, 3
handle = kernel32.CreateFileW(str(entry("open", "user")), GENERIC_READ, NOT_SHARED, None, OPEN_EXISTING, 0, None)
if handle == ctypes.c_void_p(-1).value:
    raise ctypes.WinError(ctypes.get_last_error())
try:
    check("create a tree while the shared copy is open with share mode 0", "open", "new")
    change("open")
    check("update a tree while the shared copy is open with share mode 0", "open", "updated")
finally:
    kernel32.CloseHandle(handle)
    run("shutdown")
if failed:
    sys.exit("FAILED: " + "; ".join(failed))
