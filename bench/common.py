"""Helpers of the benchmarks: a Bazel server that is timed and whose memory is read."""
import os, re, shutil, subprocess, threading, time
from pathlib import Path

ARENA = 64 * 1024 * 1024  # HEAP_MAX_SIZE of glibc on 64-bit.


def remove(path):
    if Path(path).exists():
        subprocess.run(["chmod", "-R", "u+w", str(path)], check=False)
        shutil.rmtree(path)


def median(values):
    s = sorted(values)
    return (s[(len(s) - 1) // 2] + s[len(s) // 2]) / 2


def spread(values, digits):
    return f"{median(values):.{digits}f} ({min(values):.{digits}f} to {max(values):.{digits}f})"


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


def server_memory(pid):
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
    def __init__(self, bazel, ws, root, base, env=()):
        self.ws = ws
        self.env = {k: v for k, v in os.environ.items() if k not in ("MALLOC_ARENA_MAX", "GLIBC_TUNABLES")}
        self.env.update(env)
        self.cmd = [str(bazel), "--nosystem_rc", "--nohome_rc", f"--output_user_root={root}", f"--output_base={base}"]
        self.pid = int(self.run("info", "server_pid").stdout)
        self.peak, self.done = 0, threading.Event()
        self.sampler = threading.Thread(target=self._sample, daemon=True)
        self.sampler.start()

    def _sample(self):
        while not self.done.wait(0.5):
            try:
                status = open(f"/proc/{self.pid}/status").read()
            except OSError:
                return
            kb = sum(int(x) for x in re.findall(r"^(?:VmRSS|VmSwap):\s+(\d+)", status, re.M))
            self.peak = max(self.peak, kb / 1024)

    def arena_limit(self):
        environ = open(f"/proc/{self.pid}/environ").read().split("\0")
        return next((e.split("=", 1)[1] for e in environ if e.startswith("MALLOC_ARENA_MAX=")), None)

    def run(self, *args):
        r = subprocess.run([*self.cmd, *args], cwd=self.ws, env=self.env, text=True, capture_output=True)
        if r.returncode:
            raise RuntimeError(f"{args}: exit code {r.returncode}\n{r.stdout[-3000:]}\n{r.stderr[-8000:]}")
        return r

    def timed(self, *args):
        start = time.monotonic()
        self.last = self.run(*args)
        return time.monotonic() - start

    def close(self):
        self.done.set()
        self.sampler.join()
        self.run("shutdown")
