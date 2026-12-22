"""Starts java.exe from copies of a JDK that are staged with links in different ways.

Usage: jdk_links.py JDK_DIR WORK_DIR ...

Prints a table for every WORK_DIR, also to the step summary: whether the JVM starts, and what the C
runtime reports for lib/modules. libjimage opens that file only if stat() gives it a plausible size.
"""

import ctypes
import os
import pathlib
import shutil
import subprocess
import sys


class Stat64i32(ctypes.Structure):
    """What stat() is in C++ code that is built with default settings, such as libjimage."""

    _fields_ = [
        ("st_dev", ctypes.c_uint),
        ("st_ino", ctypes.c_ushort),
        ("st_mode", ctypes.c_ushort),
        ("st_nlink", ctypes.c_short),
        ("st_uid", ctypes.c_short),
        ("st_gid", ctypes.c_short),
        ("st_rdev", ctypes.c_uint),
        ("st_size", ctypes.c_int),
        ("st_atime", ctypes.c_int64),
        ("st_mtime", ctypes.c_int64),
        ("st_ctime", ctypes.c_int64),
    ]


crt = ctypes.CDLL("ucrtbase", use_errno=True)


def crt_stat(path):
    result = Stat64i32()
    code = crt._stat64i32(os.fsencode(path), ctypes.byref(result))
    return f"{result.st_size}, mode {result.st_mode:o}" if code == 0 else f"errno {ctypes.get_errno()}"


def crt_open(path):
    """Opens the file as libjimage does and returns the first bytes."""
    fd = crt._open(os.fsencode(path), os.O_BINARY | os.O_NOINHERIT | os.O_RDONLY)
    if fd < 0:
        return f"errno {ctypes.get_errno()}"
    data = ctypes.create_string_buffer(4)
    count = crt._read(fd, data, 4)
    crt._close(fd)
    return data.raw[:count].hex()


def stage(jdk, tree, link):
    """Creates TREE with the directories of JDK, and link(relative path, source, file) per file."""
    for directory, _, names in os.walk(jdk):
        relative = pathlib.Path(directory).relative_to(jdk)
        (tree / relative).mkdir(parents=True, exist_ok=True)
        for name in names:
            link(relative / name, jdk / relative / name, tree / relative / name)


def hard(_, source, file):
    os.link(source, file)


def symbolic(_, source, file):
    os.symlink(source, file)


def only_modules(link, other):
    return lambda name, *args: (link if name.as_posix() == "lib/modules" else other)(name, *args)


def main():
    jdk = pathlib.Path(sys.argv[1]).resolve()
    lines = [
        f"### {jdk.name}, Windows {'.'.join(map(str, sys.getwindowsversion()[:3]))}",
        "",
        "| Files | java -version | stat() of lib/modules | open() |",
        "|---|---|---|---|",
    ]
    for argument in sys.argv[2:]:
        work = pathlib.Path(argument)
        work.mkdir(parents=True)
        # Hard links need a JDK on the same drive.
        local = work / "jdk"
        shutil.copytree(jdk, local)
        junction = work / "junction"
        subprocess.run(["cmd", "/c", "mklink", "/J", str(junction), str(local)], check=True)
        variants = {
            "copies": None,
            "hard links": hard,
            "symlinks": symbolic,
            "symlinks with a \\\\?\\ target": lambda _, source, file: os.symlink(f"\\\\?\\{source}", file),
            "symlinks through a junction": lambda name, _, file: os.symlink(junction / name, file),
            "symlinks, lib/modules a hard link": only_modules(hard, symbolic),
            "hard links, lib/modules a symlink": only_modules(symbolic, hard),
        }
        for index, (title, link) in enumerate(variants.items()):
            tree = work / str(index)
            if link:
                stage(local, tree, link)
            else:
                shutil.copytree(local, tree)
            result = subprocess.run(
                [tree / "bin" / "java.exe", "-version"], capture_output=True, text=True, errors="replace"
            )
            output = " / ".join((result.stdout + result.stderr).split("\n")[:2])
            modules = tree / "lib" / "modules"
            lines.append(
                f"| {work.drive} {title} | {result.returncode}: {output} "
                f"| {crt_stat(modules)} | {crt_open(modules)} |"
            )
    text = "\n".join(lines) + "\n"
    print(text)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(text)


if __name__ == "__main__":
    main()
