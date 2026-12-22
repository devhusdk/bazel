r"""Runs the reproduction of the issue draft with an output user root of C:\café.

Usage: reproduce.py OLD_BAZEL NEW_BAZEL

With the launcher of master, the program must fail with --classpath_limit=0, with the new one it must not.
The result of the last release that has the argument file is only printed.
"""

import os
import pathlib
import shutil
import subprocess
import sys

sys.stdout.reconfigure(encoding="utf-8")
ROOT = "--output_user_root=C:\\caf\u00e9"
JAVA = """\
public class Hello {
  public static void main(String[] args) {
    System.out.println("Hello");
  }
}
"""
BUILD = """\
load("@rules_java//java:java_binary.bzl", "java_binary")

java_binary(
    name = "Hello",
    srcs = ["Hello.java"],
    main_class = "Hello",
)
"""


def run(title, bazel, rules_java, env):
    """Returns whether Hello was printed without and with --classpath_limit=0."""
    workspace = pathlib.Path("C:/proof/repro") / title.replace(" ", "-")
    workspace.mkdir(parents=True)
    (workspace / "MODULE.bazel").write_text(f'bazel_dep(name = "rules_java", version = "{rules_java}")\n')
    (workspace / "BUILD").write_text(BUILD)
    (workspace / "Hello.java").write_text(JAVA)
    print(f"#### {title}, rules_java {rules_java}\n")
    said_hello = []
    for args in (
        ["info", "release"],
        ["run", "//:Hello"],
        ["run", "//:Hello", "--", "--classpath_limit=0"],
        ["shutdown"],
    ):
        result = subprocess.run(
            [bazel, ROOT, *args], cwd=workspace, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        stdout = result.stdout.decode("utf-8", "replace")
        stderr = result.stderr.decode("utf-8", "replace").splitlines()
        print("```")
        print("> bazel", ROOT, *args)
        print(f"exit code {result.returncode}, stdout:\n{stdout}stderr, last lines:")
        print("\n".join(stderr[-12:]))
        print("```", flush=True)
        if args[0] == "run":
            said_hello.append(result.returncode == 0 and "Hello" in stdout.split())
    return said_hello


old = run("old launcher", sys.argv[1], "10.0.0", dict(os.environ))
new = run("new launcher", sys.argv[2], "10.0.0", dict(os.environ))
run("release 9.4.0", shutil.which("bazel"), "9.9.0", dict(os.environ, USE_BAZEL_VERSION="9.4.0"))
print(f"Hello without and with --classpath_limit=0: old {old}, expected [True, False]; new {new}, expected [True, True]")
sys.exit(0 if old == [True, False] and new == [True, True] else 1)
