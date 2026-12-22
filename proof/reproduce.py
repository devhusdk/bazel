r"""Runs the reproduction of the issue draft: a java_binary with a jar in a project below C:\café.

Usage: reproduce.py OLD_BAZEL NEW_BAZEL

With the launcher of master, the program must not find the jar with --classpath_limit=0, with the new one it must.
The output user root is C:\r. With a non-ASCII one, rules_cc fails if it finds Visual Studio: Bazel can't start its
get_env.bat there. So the same with C:\café as the output user root and without that search is only printed, and so
is the last release that has the argument file.
"""

import os
import pathlib
import shutil
import subprocess
import sys

sys.stdout.reconfigure(encoding="utf-8")
CAFE = "C:\\caf\u00e9"
JAVA = """\
public class Hello {
  public static void main(String[] args) {
    System.out.println("found: " + (Hello.class.getResource("/extra.txt") != null));
  }
}
"""
BUILD = """\
load("@rules_java//java:java_binary.bzl", "java_binary")
load("@rules_java//java:java_import.bzl", "java_import")

java_import(
    name = "extra",
    jars = ["extra.jar"],
)

java_binary(
    name = "Hello",
    srcs = ["Hello.java"],
    main_class = "Hello",
    runtime_deps = [":extra"],
)
"""


def run(title, bazel, rules_java, root="C:\\r", **env):
    """Returns whether the jar was found without and with --classpath_limit=0, None if the program didn't say."""
    workspace = pathlib.Path(CAFE, title.replace(" ", "-"))
    workspace.mkdir(parents=True)
    (workspace / "MODULE.bazel").write_text(f'bazel_dep(name = "rules_java", version = "{rules_java}")\n')
    (workspace / "BUILD").write_text(BUILD)
    (workspace / "Hello.java").write_text(JAVA)
    (workspace / "extra.txt").write_text("extra\n")
    jar = pathlib.Path(os.environ["JAVA_HOME"], "bin", "jar.exe")
    subprocess.run([jar, "cf", "extra.jar", "extra.txt"], cwd=workspace, check=True)
    print(f"#### {title}, rules_java {rules_java}, in {workspace}\n")
    found = []
    for args in (
        ["info", "release"],
        ["run", "//:Hello"],
        ["run", "//:Hello", "--", "--classpath_limit=0"],
        ["shutdown"],
    ):
        command = [bazel, f"--output_user_root={root}", *args]
        result = subprocess.run(
            command, cwd=workspace, env={**os.environ, **env}, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        stdout = result.stdout.decode("utf-8", "replace")
        stderr = result.stderr.decode("utf-8", "replace").splitlines()
        print("```")
        print("> bazel", *command[1:])
        print(f"exit code {result.returncode}, stdout:\n{stdout}stderr, last lines:")
        print("\n".join(stderr[-12:]))
        print("```", flush=True)
        if args[0] == "run":
            found.append({"found: true": True, "found: false": False}.get(stdout.strip()))
    return found


old = run("old launcher", sys.argv[1], "10.0.0")
new = run("new launcher", sys.argv[2], "10.0.0")
run("release 9.4.0", shutil.which("bazel"), "9.9.0", USE_BAZEL_VERSION="9.4.0")
for name, bazel in ("old", sys.argv[1]), ("new", sys.argv[2]):
    title = f"{name} launcher and output root"
    result = run(title, bazel, "10.0.0", root=CAFE + "\\r", BAZEL_DO_NOT_DETECT_CPP_TOOLCHAIN="1")
    print(f"{title} below {CAFE}, without Visual Studio (only printed): {result}")
print("Jar found without and with --classpath_limit=0:")
print(f"old {old}, expected [True, False]; new {new}, expected [True, True]")
sys.exit(0 if old == [True, False] and new == [True, True] else 1)
