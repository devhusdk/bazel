"""Prints what Windows lets a process do to the files of a JDK that a running JVM uses."""

import os
import shutil
import subprocess
import tempfile

root = tempfile.mkdtemp()
jdk = os.path.join(root, "external", "jdk")
shutil.copytree(os.environ["JAVA_HOME_17_X64"], jdk)
source = os.path.join(root, "Wait.java")
with open(source, "w") as f:
    f.write(
        "public class Wait { public static void main(String[] a) throws Exception {"
        ' System.out.println("up"); System.in.read(); } }'
    )
jvm = subprocess.Popen(
    [os.path.join(jdk, "bin", "java.exe"), source],
    cwd=root,
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
)
assert jvm.stdout.readline().strip() == b"up"


def attempt(what, action):
    try:
        action()
        print("RESULT", what, "-> works", flush=True)
    except OSError as e:
        print("RESULT", what, "->", e, flush=True)


# Read-only operations on the tree come first, as a deletion changes it.
moved = os.path.join(root, "moved")
dll = os.path.join(jdk, "bin", "java.dll")
attempt("rename the JDK's directory", lambda: os.rename(jdk, moved))
if os.path.exists(moved):
    os.rename(moved, jdk)
attempt("rename java.dll", lambda: os.rename(dll, os.path.join(root, "java.dll")))
if not os.path.exists(dll):
    os.rename(os.path.join(root, "java.dll"), dll)
attempt("delete java.dll", lambda: os.remove(dll))
jvm.communicate(b"\n")
attempt("rename the JDK's directory after the JVM has ended", lambda: os.rename(jdk, moved))
shutil.rmtree(root, ignore_errors=True)
