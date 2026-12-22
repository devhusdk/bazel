#!/usr/bin/env python3
"""make_variant.py BAZEL OUT JDK [NODE_ENTRY_JAVA]: copies a released Bazel, with one class recompiled.

NODE_ENTRY_JAVA replaces IncrementalInMemoryNodeEntry. Without it, only the packaging changes, so
that both variants start from binaries made in the same way.
"""
import hashlib, os, subprocess, sys, tempfile, zipfile

bazel, out, jdk = sys.argv[1:4]
source = sys.argv[4] if len(sys.argv) > 4 else None
with tempfile.TemporaryDirectory(dir=os.path.dirname(os.path.abspath(out))) as tmp, zipfile.ZipFile(bazel) as z:
    jar = z.extract("A-server.jar", tmp)
    if source:
        subprocess.run([f"{jdk}/bin/javac", "-proc:none", "-nowarn", "--release", "25", "-d", f"{tmp}/classes",
                        "-cp", jar, "-implicit:none", source], check=True)
        names = subprocess.run(["find", ".", "-name", "*.class"], cwd=f"{tmp}/classes", check=True,
                               capture_output=True, text=True).stdout.split()
        assert names and all("IncrementalInMemoryNodeEntry" in n for n in names), names
        print("replaced:", *names)
        subprocess.run([f"{jdk}/bin/jar", "uf", jar, "-C", f"{tmp}/classes", "."], check=True)
    key = hashlib.md5(open(jar, "rb").read()).hexdigest()
    start = min(i.header_offset for i in z.infolist())
    with open(bazel, "rb") as f, open(out, "wb") as o:
        o.write(f.read(start))
    with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED, compresslevel=1) as o:
        for i in z.infolist():
            data = open(jar, "rb").read() if i.filename == "A-server.jar" else z.read(i)
            if i.filename == "install_base_key":
                data = key.encode()
            o.writestr(i, data)
os.chmod(out, 0o755)
