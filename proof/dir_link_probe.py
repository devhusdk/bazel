"""Shows what works through each kind of Windows link to a directory that appears after the link."""

import os
import pathlib
import shutil
import subprocess
import sys

JAVA = """
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

class Probe {
  interface Check { Object run() throws Exception; }

  static void show(String name, Check check) {
    try {
      System.out.println("  java " + name + ": " + check.run());
    } catch (Throwable e) {
      System.out.println("  java " + name + ": FAILS " + e);
    }
  }

  public static void main(String[] args) {
    Path link = Path.of(args[0]);
    show("Files.readString", () -> Files.readString(link.resolve("a.txt")).trim());
    show("Files.readString nested", () -> Files.readString(link.resolve("sub/b.txt")).trim());
    show("Files.isDirectory", () -> Files.isDirectory(link));
    show("File.isDirectory", () -> new File(args[0]).isDirectory());
    show("File.list", () -> java.util.Arrays.toString(new File(args[0]).list()));
    show("Files.list", () -> { try (var s = Files.list(link)) { return s.count(); } });
  }
}
"""


def show(name, check):
    try:
        print(f"  {name}: {check()!r}", flush=True)
    except Exception as error:  # Any failure is a result here.
        print(f"  {name}: FAILS {type(error).__name__}: {error}", flush=True)


def run(*args, **kwargs):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kwargs)
    text = " | ".join(result.stdout.decode(errors="replace").split("\n")).replace("\r", "").strip(" |")
    if result.returncode:
        raise RuntimeError(f"exit code {result.returncode}: {text[-300:]}")
    return text[-300:]


def main():
    root = pathlib.Path(sys.argv[1])
    root.mkdir(parents=True)
    source = root / "Probe.java"
    source.write_text(JAVA)
    java = os.path.join(os.environ["JAVA_HOME_21_X64"], "bin", "java.exe")
    bash = r"C:\msys64\usr\bin\bash.exe"
    kinds = {
        # As WindowsFileSystem.createSymbolicLink makes it for a missing target without a type.
        "file symlink": lambda link, target: os.symlink(target, link, target_is_directory=False),
        "directory symlink": lambda link, target: os.symlink(target, link, target_is_directory=True),
        "junction": lambda link, target: run("cmd", "/c", "mklink", "/J", str(link), str(target)),
    }
    for number, (kind, make) in enumerate(kinds.items()):
        target = root / f"target{number}"
        link = root / f"link{number}"
        print(f"{kind}, made before the directory:", flush=True)
        make(link, target)
        (target / "sub").mkdir(parents=True)
        (target / "a.txt").write_text("hello\n")
        (target / "sub" / "b.txt").write_text("nested\n")
        shutil.copy(r"C:\Windows\System32\hostname.exe", target / "tool.exe")
        show("python open", lambda: open(link / "a.txt").read())
        show("python open nested", lambda: open(link / "sub" / "b.txt").read())
        show("python open \\\\?\\", lambda: open("\\\\?\\" + str(link / "a.txt")).read())
        show("python isdir", lambda: os.path.isdir(link))
        show("python isfile a.txt", lambda: os.path.isfile(link / "a.txt"))
        show("python listdir", lambda: os.listdir(link))
        show("python walk", lambda: sum(len(files) for _, _, files in os.walk(link)))
        show("python new file", lambda: open(link / "new.txt", "w").write("x"))
        show("python chdir", lambda: run(sys.executable, "-c", "import os; print(len(os.listdir()))", cwd=link))
        show("start tool.exe", lambda: bool(run(str(link / "tool.exe"))))
        show("cmd type", lambda: run("cmd", "/c", "type", str(link / "a.txt")))
        show("cmd dir", lambda: run("cmd", "/c", "dir", "/b", str(link)))
        show("cmd cd", lambda: bool(run("cmd", "/c", f"cd /d {link} && cd")))
        ps = ("powershell", "-NoProfile", "-Command")
        show("powershell Get-Content", lambda: run(*ps, f"$ErrorActionPreference='Stop'; Get-Content {link}\\a.txt"))
        show("powershell Get-ChildItem", lambda: run(*ps, f"$ErrorActionPreference='Stop'; (Get-ChildItem {link}).Count"))
        unix = str(link).replace("\\", "/")
        show("msys2 cat", lambda: run(bash, "-lc", f"cat {unix}/a.txt"))
        show("msys2 ls", lambda: run(bash, "-lc", f"ls {unix}/"))
        subprocess.run([java, str(source), str(link)], check=False)


main()
