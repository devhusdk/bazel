#!/usr/bin/env python3
"""make_variants.py BAZEL OUT_DIR JDK SOURCE...: makes OUT_DIR/bazel-base and OUT_DIR/bazel-new.

Both are copies of a released Bazel. In bazel-new the classes of the source files are replaced, which
is only right if the release has the same versions of these files as the base of the change.
"""
import copy
import hashlib
import os
import pathlib
import subprocess
import sys
import tempfile
import zipfile

bazel, out_dir, jdk = map(pathlib.Path, sys.argv[1:4])
exe = ".exe" if os.name == "nt" else ""
out_dir.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=out_dir) as tmp, zipfile.ZipFile(bazel) as z:
    tmp = pathlib.Path(tmp)
    jar = z.extract("A-server.jar", tmp)
    for variant in ("base", "new"):
        # The base is repackaged in the same way, so that only the classes differ.
        if variant == "new":
            subprocess.run([jdk / "bin" / f"javac{exe}", "-proc:none", "-nowarn", "-implicit:none", "--release", "25",
                            "-cp", jar, "-d", tmp / "classes", *sys.argv[4:]], check=True)
            print("replaced:", *sorted(p.name for p in (tmp / "classes").rglob("*.class")))
            subprocess.run([jdk / "bin" / f"jar{exe}", "uf", jar, "-C", tmp / "classes", "."], check=True)
        server = pathlib.Path(jar).read_bytes()
        out = out_dir / f"bazel-{variant}{exe}"
        with open(bazel, "rb") as f:
            out.write_bytes(f.read(min(i.header_offset for i in z.infolist())))
        with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED, compresslevel=1) as o:
            for i in z.infolist():
                data = z.read(i)
                if i.filename == "A-server.jar":
                    data = server
                elif i.filename == "install_base_key":
                    data = hashlib.md5(server).hexdigest().encode()
                # writestr() changes the entry it is given.
                o.writestr(copy.copy(i), data)
        out.chmod(0o755)
