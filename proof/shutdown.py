#!/usr/bin/env python3
"""Times how long a Bazel server takes to stop, restart or cancel, and shows what it does meanwhile.

shutdown.py BAZEL WORK_DIR RESULTS_DIR SCENARIO...

A command that lasts more than 5 s gets a thread dump of the server (SIGQUIT, into jvm.out) every
3 s. Sizes come from the environment, so that the script can be tried with a small graph.
"""
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time

BAZEL, WORK, RESULTS = (os.path.abspath(p) for p in sys.argv[1:4])
PACKAGES = int(os.environ.get("PACKAGES", "500"))
TARGETS = int(os.environ.get("TARGETS", "400"))
PRESSURE = os.environ.get("PRESSURE", "1") == "1"
MAC = sys.platform == "darwin"
WS = f"{WORK}/ws"
BASE = f"{WORK}/output_base"
DUMPED = re.compile(r'^"(main|grpc-|idle-server|skyframe|Shutdown|SIG|ForkJoin|DestroyJava|sandbox|async)')

# The JVM flags of the rules_dx servers that were slow.
JVM = ["-XX:MaxHeapFreeRatio=30", "-XX:MinHeapFreeRatio=10", "-XX:+UnlockExperimentalVMOptions",
       "-XX:G1ExpandByPercentOfAvailable=5", "-XX:TrimNativeHeapInterval=10000",
       "-XX:+UseStringDeduplication", "-XX:MaxRAMPercentage=50"]
rows = []


def write(path, text, mode=0o644):
    os.makedirs(os.path.dirname(f"{WS}/{path}"), exist_ok=True)
    with open(f"{WS}/{path}", "w") as f:
        f.write(text)
    os.chmod(f"{WS}/{path}", mode)


def make_workspace():
    write("MODULE.bazel", 'repo = use_repo_rule("//:repo.bzl", "repo")\n'
          + "".join(f'repo(name = "tiny{i}")\n' for i in range(5)))
    write("BUILD.bazel", 'exports_files(["worker.py"])\n')
    write("repo.bzl", """
def _impl(rctx):
    rctx.file("BUILD.bazel", "filegroup(name = 'ok', visibility = ['//visibility:public'])")
    return rctx.repo_metadata(reproducible = True)
repo = repository_rule(_impl)
""")
    write("big.bzl", """
Info = provider(fields = ["names"])
def _node(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(outputs = [out], inputs = ctx.files.srcs, command = "touch " + out.path)
    return [DefaultInfo(files = depset([out])), Info(names = ["%s-%d" % (ctx.label, i) for i in range(40)])]
node = rule(_node, attrs = {"srcs": attr.label_list(allow_files = True), "deps": attr.label_list()})
def nodes(n):
    for i in range(n):
        node(name = "n%d" % i, srcs = ["s%d" % i], deps = [":n%d" % (i - 1)] if i else [])
""")
    for p in range(PACKAGES):
        write(f"big/p{p}/BUILD.bazel", f'load("//:big.bzl", "nodes")\nnodes({TARGETS})\n')
    write("work.bzl", """
def _work(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    args = ctx.actions.args()
    args.add(out)
    args.add(ctx.attr.seconds)
    args.use_param_file("@%s", use_always = True)
    args.set_param_file_format("multiline")
    ctx.actions.run(outputs = [out], inputs = ctx.files.srcs, executable = ctx.executable._worker, arguments = [args],
        mnemonic = "Work%d" % (ctx.attr.kind), use_default_shell_env = True,
        execution_requirements = {"supports-workers": "1", "requires-worker-protocol": "json"})
    return DefaultInfo(files = depset([out]))
work = rule(_work, attrs = {"seconds": attr.int(), "kind": attr.int(), "srcs": attr.label_list(allow_files = True),
    "_worker": attr.label(default = "//:worker.py", executable = True, cfg = "exec", allow_single_file = True)})
def _boxed(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(outputs = [out], inputs = ctx.files.srcs, command = "touch " + out.path)
    return DefaultInfo(files = depset([out]))
boxed = rule(_boxed, attrs = {"srcs": attr.label_list(allow_files = True)})
""")
    write("worker.py", """#!/usr/bin/env python3
import json, sys, time
for line in sys.stdin:
    request = json.loads(line)
    out, seconds = open(request["arguments"][0][1:]).read().split()
    time.sleep(int(seconds))
    open(out, "w").close()
    print(json.dumps({"exitCode": 0, "output": "", "requestId": request.get("requestId", 0)}), flush=True)
""", 0o755)
    write("work/BUILD.bazel", """load("//:work.bzl", "boxed", "work")
[work(name = "quick%d" % i, kind = i % 24, seconds = 0) for i in range(48)]
[work(name = "slow%d" % i, kind = i % 24, seconds = 600) for i in range(24)]
[boxed(name = "boxed%d" % i, srcs = glob(["in/**"])) for i in range(64)]
""")
    for i in range(3000):
        write(f"work/in/{i % 100}/f{i}", "")


def server_pid():
    try:
        with open(f"{BASE}/server/server.pid.txt") as f:
            pid = int(f.read())
        os.kill(pid, 0)
        return pid
    except (OSError, ValueError):
        return None


def total_ram():
    return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES")


def rss(pid):
    out = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True).stdout
    return int(out or 0) * 1024


def memory():
    pid = server_pid()
    swap = subprocess.run(["sysctl", "-n", "vm.swapusage"] if MAC else ["grep", "-E", "MemAvail|SwapFree", "/proc/meminfo"],
                          capture_output=True, text=True).stdout
    print(f"    server rss {rss(pid) >> 20 if pid else 0} MB; {' '.join(swap.split())}", flush=True)


class Hog:
    """A process that keeps most of the memory in use, as the compilers of a build do."""

    def __init__(self):
        self.size = int(total_ram() - 0.35 * rss(server_pid()) - (1 << 30))
        code = ("import os, sys, time\n"
                "blocks = []\n"
                f"for _ in range({self.size >> 26}):\n"
                "    blocks.append(bytearray(os.urandom(1 << 20) * 64))\n"
                "    for i in range(0, 1 << 26, 4096): blocks[-1][i:i + 8] = os.urandom(8)\n"
                "print('ready', flush=True)\n"
                "zero = bytes((1 << 26) // 4096)\n"
                "while True:\n"
                "    for b in blocks: b[1::4096] = zero\n"
                "    time.sleep(0.2)\n")
        self.process = subprocess.Popen([sys.executable, "-c", code], stdout=subprocess.PIPE, text=True)
        ready = threading.Thread(target=self.process.stdout.readline, daemon=True)
        ready.start()
        ready.join(120)
        time.sleep(15)
        print(f"    memory hog of {self.size >> 20} MB, ready: {not ready.is_alive()}, "
              f"alive: {self.process.poll() is None}", flush=True)
        memory()

    def stop(self):
        self.process.kill()
        self.process.wait()


def save(label):
    """Keeps the server's logs, and prints the lines that explain the time."""
    out = f"{RESULTS}/{label}"
    os.makedirs(out, exist_ok=True)
    for name in ("java.log", "server/jvm.out"):
        try:
            shutil.copyfile(f"{BASE}/{name}", f"{out}/{os.path.basename(name)}")
        except OSError as e:
            print(f"    {name}: {e}")
    return out


def print_dumps(path, skip):
    with open(path, errors="replace") as f:
        text = f.read()[skip:]
    dumps = text.split("Full thread dump")[1:]
    print(f"    {len(dumps)} thread dumps")
    seen = set()
    for number, dump in enumerate(dumps):
        for block in dump.split("\n\n"):
            lines = block.strip().splitlines()
            if not lines or not DUMPED.match(lines[0]):
                continue
            stack = [l.strip() for l in lines[2:] if l.strip().startswith(("at ", "- waiting to lock"))]
            if not any("devtools" in l for l in stack) or tuple(stack[:12]) in seen:
                continue
            seen.add(tuple(stack[:12]))
            print(f"      dump {number}: {lines[0][:60]}")
            for l in stack[:14]:
                print("        " + l[:150])


def bazel(label, args, startup=(), interrupt_when=None, show=False):
    """Runs the client. Returns the seconds it took, from the interrupt if there is one."""
    command = [BAZEL, "--nosystem_rc", "--nohome_rc", "--noworkspace_rc", f"--output_user_root={WORK}/root",
               f"--output_base={BASE}", *[f"--host_jvm_args={f}" for f in JVM],
               f"--host_jvm_args=-Xlog:gc,safepoint:file={BASE}-gc.log", *startup, *args]
    jvm_out = f"{BASE}/server/jvm.out"
    skip = os.path.getsize(jvm_out) if os.path.exists(jvm_out) else 0
    pid = server_pid()
    log = f"{RESULTS}/{label}.client.txt"
    with open(log, "w") as f:
        process = subprocess.Popen(command, cwd=WS, stdout=f, stderr=subprocess.STDOUT, start_new_session=True)
    start = time.monotonic()
    if interrupt_when:
        interrupt_when()
        start = time.monotonic()
        process.send_signal(signal.SIGINT)
    next_dump = 5
    while True:
        try:
            process.wait(0.05)
            break
        except subprocess.TimeoutExpired:
            pass
        seconds = time.monotonic() - start
        if show and seconds > next_dump:
            next_dump += 3
            if pid and server_pid() == pid:
                os.kill(pid, signal.SIGQUIT)
        if seconds > 900:
            os.killpg(process.pid, signal.SIGKILL)
            raise SystemExit(f"{label}: the client did not end")
    seconds = time.monotonic() - start
    with open(log, errors="replace") as f:
        output = f.read()
    print(f"  {label}: {seconds:.1f} s, exit code {process.returncode}", flush=True)
    for line in output.splitlines():
        if re.search(r"Killed|non-responsive|Waiting for server|ERROR|FATAL|Running Bazel server needs|Could not", line):
            print("    client: " + line[:200])
    if process.returncode not in ((0, 8) if interrupt_when else (0,)):
        print(output[-3000:])
        raise SystemExit(f"{label} failed")
    if show:
        rows.append((label, seconds))
        killed = "Killed non-responsive" in output
        if pid and server_pid() in (pid, None):
            out = save(label)
            with open(f"{out}/java.log", errors="replace") as f:
                for line in f.read().splitlines()[-400:]:
                    if re.search(r"deletion marking|idle task|command .* on thread|async tree|Idle GC|shut", line, re.I):
                        print("    java.log: " + line.replace("com.google.devtools.build.", "")[:190])
            if seconds > 5:
                print_dumps(f"{out}/jvm.out", skip)
        if killed:
            print("    THE SERVER WAS KILLED")
    return seconds


INJECT = ["--experimental_remote_repo_contents_cache"]
CACHE = [f"--disk_cache={WORK}/disk_cache"]
TINY = [f"@tiny{i}//:ok" for i in range(5)]


def stop_everything():
    pid = server_pid()
    if pid:
        os.kill(pid, signal.SIGKILL)
        time.sleep(1)
    subprocess.run(["chmod", "-R", "u+w", BASE], stderr=subprocess.DEVNULL)
    shutil.rmtree(BASE, ignore_errors=True)


def load(label, startup):
    stop_everything()
    if startup:
        # The first build uploads the repos, the second one takes them from the cache.
        bazel(f"{label}-seed", ["build", *CACHE, *TINY], startup)
        bazel(f"{label}-expunge", ["clean", "--expunge"], startup)
    bazel(f"{label}-load", ["build", "--nobuild", *CACHE, "//big/...", *TINY], startup)
    memory()


def shutdown(label, startup, pressure):
    print(f"== {label}", flush=True)
    load(label, startup)
    time.sleep(15)  # The garbage collection that starts after 10 idle seconds
    hog = Hog() if pressure and PRESSURE else None
    bazel(label, ["shutdown"], startup, show=True)
    if hog:
        hog.stop()
    gc_log(label)


def gc_log(label):
    with open(f"{BASE}-gc.log") as f:
        text = f.read()
    shutil.copyfile(f"{BASE}-gc.log", f"{RESULTS}/{label}.gc.log")
    pauses = [(float(m[2]), m[1]) for m in re.finditer(r"(Pause .*?) ([\d.]+)ms", text)]
    print("    longest pauses:", *[f"{ms / 1000:.1f} s {what};" for ms, what in sorted(pauses, reverse=True)[:3]])


def idle_gc(label):
    print(f"== {label}", flush=True)
    load(label, INJECT)
    hog = Hog() if PRESSURE else None
    bazel(f"{label}-before", ["build", "--nobuild", *CACHE, "//big/p0/..."], INJECT, show=True)
    time.sleep(10.3)  # The garbage collection starts after 10 idle seconds.
    bazel(f"{label}-next-command", ["info", "server_pid"], INJECT, show=True)
    if hog:
        hog.stop()
    gc_log(label)


def workers(label):
    print(f"== {label}", flush=True)
    load(label, INJECT)
    work = ["build", *CACHE, "--noremote_accept_cached", "--worker_max_instances=1", "--jobs=24", "--local_resources=cpu=24"]
    targets = [f"//work:quick{i}" for i in range(48)] + [f"//work:boxed{i}" for i in range(64)]
    bazel(f"{label}-build", [*work, *targets], INJECT)
    bazel(f"{label}-new-startup-option", ["info", "server_pid"], [*INJECT, "--host_jvm_args=-Db10=1"], show=True)
    startup = [*INJECT, "--host_jvm_args=-Db10=1"]
    bazel(f"{label}-reload", ["build", "--nobuild", *CACHE, "//big/...", *TINY], startup)
    hog = []

    def running():
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            time.sleep(1)
            out = subprocess.run(["ps", "-e", "-o", "args"], capture_output=True, text=True).stdout
            if sum("worker.py" in l for l in out.splitlines()) >= 24:
                break
        time.sleep(5)
        if PRESSURE:
            hog.append(Hog())

    slow = [f"//work:slow{i}" for i in range(24)]
    bazel(f"{label}-cancel", [*work, *slow], startup, interrupt_when=running, show=True)
    bazel(f"{label}-shutdown", ["shutdown"], startup, show=True)
    for h in hog:
        h.stop()
    gc_log(label)


SCENARIOS = {
    "injected": lambda n: shutdown(f"injected-{n}", INJECT, True),
    "control": lambda n: shutdown(f"control-{n}", [], True),
    "free-memory": lambda n: shutdown(f"free-memory-{n}", INJECT, False),
    "idle-gc": lambda n: idle_gc(f"idle-gc-{n}"),
    "workers": lambda n: workers(f"workers-{n}"),
}

os.makedirs(RESULTS, exist_ok=True)
os.makedirs(WORK, exist_ok=True)
print(f"RAM {total_ram() >> 20} MB, {os.cpu_count()} CPUs, {PACKAGES} packages of {TARGETS} targets")
make_workspace()
failed = []
for n, scenario in enumerate(sys.argv[4:]):
    try:
        SCENARIOS[scenario](n)
    except SystemExit as e:
        print(f"  FAILED: {e}", flush=True)
        failed.append(scenario)
stop_everything()
print("\n| step | seconds |\n| --- | ---: |")
for label, seconds in rows:
    print(f"| {label} | {seconds:.1f} |")
sys.exit(1 if failed else 0)
