"""Helpers of the benchmarks: a Bazel server that is timed and whose memory is read."""
import os, re, shutil, subprocess, threading, time
from pathlib import Path


def remove(path):
    if Path(path).exists():
        subprocess.run(["chmod", "-R", "u+w", str(path)], check=False)
        shutil.rmtree(path)


def median(values):
    s = sorted(values)
    return (s[(len(s) - 1) // 2] + s[len(s) // 2]) / 2


def spread(values, digits):
    return f"{median(values):.{digits}f} ({min(values):.{digits}f} to {max(values):.{digits}f})"


def server_memory(pid):
    """RSS + swap in MB."""
    text = open(f"/proc/{pid}/smaps_rollup").read()
    return sum(int(x) for x in re.findall(r"^(?:Rss|Swap):\s+(\d+)", text, re.M)) / 1024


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
