"""Helpers of the server memory benchmarks: a generated workspace, a Bazel server and its memory."""
import json, os, re, shutil, subprocess, threading, time
from pathlib import Path

MB = 1024 * 1024
ARENA = 64 * MB  # HEAP_MAX_SIZE of glibc on 64-bit.


def synthetic(ws, packages, per_package, output_bytes):
    """Each target depends on 4 of the previous package and on //common, and runs one action."""
    shutil.rmtree(ws, ignore_errors=True)
    (ws / "common").mkdir(parents=True)
    (ws / "MODULE.bazel").write_text("")
    (ws / "BUILD").write_text("")
    (ws / "rule.bzl").write_text(f'''
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    srcs = depset(ctx.files.srcs + ctx.files.deps + ctx.files.common)
    ctx.actions.run_shell(
        outputs = [out],
        inputs = srcs,
        command = "(cat $2 | cksum; head -c {output_bytes} /dev/urandom | base64) > $1",
        arguments = [out.path, ctx.files.srcs[0].path],
    )
    return DefaultInfo(files = depset([out]))

node = rule(implementation = _impl, attrs = {{
    "srcs": attr.label_list(allow_files = True),
    "deps": attr.label_list(),
    "common": attr.label_list(default = ["//common"]),
}})
''')
    (ws / "common/BUILD").write_text(
        'filegroup(name = "common", srcs = glob(["*.txt"]), visibility = ["//visibility:public"])\n')
    for i in range(5):
        (ws / f"common/{i}.txt").write_text(str(i))
    for p in range(packages):
        d = ws / f"p{p}"
        d.mkdir()
        (d / "src.txt").write_text(str(p))
        build = ['load("//:rule.bzl", "node")', 'package(default_visibility = ["//visibility:public"])']
        for t in range(per_package):
            deps = [f"//p{p-1}:t{(t * 7 + k) % per_package}" for k in range(4)] if p % 20 else []
            build.append(f'node(name = "t{t}", srcs = ["src.txt"], deps = {json.dumps(deps)})')
        (d / "BUILD").write_text("\n".join(build) + "\n")


def mappings(pid):
    result, current = [], None
    for line in open(f"/proc/{pid}/smaps"):
        m = re.match(r"([0-9a-f]+)-([0-9a-f]+) (\S+) \S+ \S+ (\d+)\s*(.*)", line)
        if m:
            current = dict(start=int(m[1], 16), end=int(m[2], 16), perms=m[3], inode=int(m[4]), name=m[5], kb=0)
            result.append(current)
        elif line.startswith(("Rss:", "Swap:")):
            current["kb"] += int(line.split()[1])
    return result


def arena_memory(pid):
    """RSS + swap in MB: of malloc's heaps, and of the whole process."""
    maps = mappings(pid)
    heaps = count = 0
    for i, m in enumerate(maps):
        if m["name"] == "[heap]":
            heaps += m["kb"]
        elif m["start"] % ARENA == 0 and m["inode"] == 0 and not m["name"] and m["perms"] == "rw-p":
            size, rest = m["end"] - m["start"], maps[i + 1] if i + 1 < len(maps) else None
            # malloc reserves 64 MB, aligned, and makes the start of it writable.
            if size == ARENA or (size < ARENA and rest and rest["perms"] == "---p"
                                 and rest["start"] == m["end"] and rest["end"] >= m["start"] + ARENA):
                heaps += m["kb"]
                count += 1
    return dict(malloc_mb=heaps / 1024, malloc_heaps=count, total_mb=sum(m["kb"] for m in maps) / 1024)


class Server:
    def __init__(self, bazel, ws, output_base, env=(), jvm=(), jdk=os.environ.get("JDK")):
        self.ws, self.jdk, self.output_base = ws, jdk, output_base
        self.env = {k: v for k, v in os.environ.items() if k not in ("MALLOC_ARENA_MAX", "GLIBC_TUNABLES")}
        self.env.update(env)
        self.cmd = [str(bazel), "--nosystem_rc", "--nohome_rc", f"--output_base={output_base}",
                    *(f"--host_jvm_args={a}" for a in jvm)]
        self.peak = 0
        self.pid = int(self.run("info", "server_pid").stdout)
        self.stop = threading.Event()
        self.sampler = threading.Thread(target=self._sample, daemon=True)
        self.sampler.start()

    def _sample(self):
        while not self.stop.wait(0.5):
            try:
                status = open(f"/proc/{self.pid}/status").read()
            except OSError:
                return
            kb = sum(int(x) for x in re.findall(r"^(?:VmRSS|VmSwap):\s+(\d+)", status, re.M))
            self.peak = max(self.peak, kb / 1024)

    def run(self, *args, check=True):
        r = subprocess.run([*self.cmd, *args], cwd=self.ws, env=self.env, text=True, capture_output=True)
        if check and r.returncode:
            raise RuntimeError(f"{args}: exit code {r.returncode}\n{r.stdout[-2000:]}\n{r.stderr[-6000:]}")
        return r

    def timed(self, *args):
        start = time.monotonic()
        self.last = self.run(*args)
        return time.monotonic() - start

    def jcmd(self, *args):
        r = subprocess.run([f"{self.jdk}/bin/jcmd", str(self.pid), *args], text=True, capture_output=True)
        return r.stdout + r.stderr

    def close(self):
        self.stop.set()
        self.sampler.join()
        self.run("shutdown")


def median(values):
    s = sorted(values)
    n = len(s)
    return (s[(n - 1) // 2] + s[n // 2]) / 2


def remove(path):
    if Path(path).exists():
        subprocess.run(["chmod", "-R", "u+w", str(path)], check=False)
        shutil.rmtree(path, ignore_errors=True)
