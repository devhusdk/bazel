#!/usr/bin/env python3
"""shutdown_stress.py [--before BAZEL] --after BAZEL WORK_DIR RESULTS_DIR SCENARIO...

Runs each SCENARIO with the Bazel without the fixes, if there is one, and with the Bazel that has them:

left-behind: a workspace status command leaves a process behind; how long does `bazel shutdown` take?
big-sandbox: the sandboxes of a finished build hold many files; how long does the shutdown take, and
             are the files deleted without another server?
crash:       kill the server while a process that it started runs. Then a client or `exec-server` starts a
             new server; is the process gone, and does the new server start?

A shutdown that lasts more than 4 s is recorded every 5 s: whether the server itself still runs, the
processes in its group, and a thread dump of it (SIGQUIT, into jvm.out).
"""
import argparse
import contextlib
import os
import shutil
import signal
import subprocess
import sys
import time

parser = argparse.ArgumentParser()
parser.add_argument("--before", type=os.path.abspath)
parser.add_argument("--after", type=os.path.abspath, required=True)
parser.add_argument("work", type=os.path.abspath)
parser.add_argument("results", type=os.path.abspath)
parser.add_argument("scenarios", nargs="+", choices=["left-behind", "big-sandbox", "crash"])
options = parser.parse_args()
WORK, RESULTS = options.work, options.results
FILES_PER_SANDBOX = int(os.environ.get("FILES_PER_SANDBOX", "75000"))
WS = f"{WORK}/ws"
# Only there does the client look for the processes that a server left behind.
DARWIN = sys.platform == "darwin"
rows = []
errors = []

FILES = {
    "MODULE.bazel": "",
    "status.sh": "#!/bin/sh\nnohup sleep 300 >/dev/null 2>&1 </dev/null &\necho STABLE_X y\n",
    "defs.bzl": """
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(
        outputs = [out],
        command = "mkdir d; i=0; while [ $i -lt FILES_PER_SANDBOX ]; do echo > d/$i; i=$((i+1)); done; touch " + out.path,
    )
    return DefaultInfo(files = depset([out]))
big = rule(_impl)
""",
    "BUILD.bazel": """
load(":defs.bzl", "big")
genrule(name = "stamped", outs = ["stamped.txt"], cmd = "cat bazel-out/stable-status.txt > $@", stamp = 1)
[big(name = "big%d" % i) for i in range(8)]
filegroup(name = "big", srcs = [":big%d" % i for i in range(8)])
""",
}


def command(bazel, base, *args):
    return [bazel, "--nosystem_rc", "--nohome_rc", "--noworkspace_rc", f"--output_user_root={WORK}/root",
            f"--output_base={base}", *args]


def ps(*args):
    return subprocess.run(["ps", *args], capture_output=True, text=True).stdout


def alive(pid):
    state = ps("-o", "stat=", "-p", str(pid)).strip()
    return bool(state) and not state.startswith("Z")


def group(pid):
    lines = ps("-axo", "pid=,ppid=,pgid=,stat=,etime=,command=").splitlines()
    return [l.strip()[:200] for l in lines if l.split()[2] == str(pid)]


def send_signal(pid, number):
    # The process can exit between the look at it and the signal.
    with contextlib.suppress(ProcessLookupError):
        os.kill(pid, number)


def server_pid(base):
    with open(f"{base}/server/server.pid.txt") as f:
        return int(f.read())


def shutdown(label, bazel, base):
    out = f"{RESULTS}/{label}"
    os.makedirs(out)
    pid = server_pid(base)
    before = group(pid)
    print(f"== {label}: server {pid}, {len(before)} processes in its group", flush=True)
    server_gone = None
    record = 4
    with open(f"{out}/client.txt", "w") as f:
        start = time.monotonic()
        client = subprocess.Popen(command(bazel, base, "shutdown"), cwd=WS, stdout=f, stderr=f)
        while client.poll() is None:
            time.sleep(0.1)
            seconds = time.monotonic() - start
            running = alive(pid)
            if not running and server_gone is None:
                server_gone = seconds
            if seconds > record:
                record += 5
                print(f"  after {seconds:.0f} s: server process {'runs' if running else 'has exited'}; its group:")
                print("".join(f"    {l}\n" for l in group(pid)), end="", flush=True)
                if running:
                    send_signal(pid, signal.SIGQUIT)
    seconds = time.monotonic() - start
    if server_gone is None:
        server_gone = seconds
    for name in ("java.log", "server/jvm.out"):
        shutil.copyfile(f"{base}/{name}", f"{out}/{os.path.basename(name)}")
    with open(f"{out}/client.txt") as f:
        client_output = f.read()
    print("".join(f"  client: {l}\n" for l in client_output.splitlines()), end="")
    waited = "Waited 60 seconds" in client_output
    print(f"  client {seconds:.1f} s, server gone after {server_gone:.1f} s, exit code {client.returncode}", flush=True)
    rows.append((label, seconds, server_gone, waited))
    for line in group(pid):
        send_signal(int(line.split()[0]), signal.SIGKILL)
    return waited


def build_stamped(bazel, base):
    subprocess.run(command(bazel, base, "build", f"--workspace_status_command={WS}/status.sh", "//:stamped"),
                   cwd=WS, check=True)


def left_behind(name, bazel):
    label = f"left-behind-{name}"
    build_stamped(bazel, f"{WORK}/{label}")
    waited = shutdown(label, bazel, f"{WORK}/{label}")
    if waited != (DARWIN and name == "before"):
        errors.append(f"{label}: the client {'waited' if waited else 'did not wait'} 60 s")


def count_files(directory):
    return sum(len(dirs) + len(files) for _, dirs, files in os.walk(directory))


def big_sandbox(name, bazel):
    label = f"big-sandbox-{name}"
    base = f"{WORK}/{label}"
    subprocess.run(command(bazel, base, "build", "--curses=no", "--show_progress_rate_limit=60", "//:big"),
                   cwd=WS, check=True)
    shutdown(label, bazel, base)
    # No other server runs with this output base, so only a process that outlives the server can delete
    # the files. Wait for as long as their number changes.
    trash = f"{base}/sandbox/_moved_trash_dir"
    start = time.monotonic()
    left, previous = count_files(trash), None
    while left and left != previous:
        time.sleep(15)
        left, previous = count_files(trash), left
    left = count_files(f"{base}/sandbox") - os.path.isdir(trash)
    print(f"  {time.monotonic() - start:.0f} s after the shutdown: {left} files left", flush=True)
    if name == "after" and left:
        errors.append(f"{label}: {left} files are left after the shutdown")


def crash(name, bazel):
    for restart in "client", "exec-server":
        label = f"crash-{restart}-{name}"
        base = f"{WORK}/{label}"
        build_stamped(bazel, base)
        # exec-server requires this option.
        install_base = subprocess.run(command(bazel, base, "info", "install_base"), cwd=WS, check=True,
                                      stdout=subprocess.PIPE, text=True).stdout.strip()
        old = server_pid(base)
        send_signal(old, signal.SIGKILL)
        while alive(old):
            time.sleep(0.1)
        left = group(old)
        print(f"== {label}: server {old} killed, {len(left)} processes left in its group", flush=True)
        if not left:
            raise SystemExit(f"{label}: the server left no process behind")

        output = f"{RESULTS}/{label}.txt"
        start = time.monotonic()
        with open(output, "w") as f:
            args = ["info", "server_pid"] if restart == "client" else [f"--install_base={install_base}", "exec-server"]
            process = subprocess.Popen(command(bazel, base, *args), cwd=WS, stdout=f, stderr=f, start_new_session=True)
        # Without the fix, exec-server refuses to start. Otherwise it becomes the server.
        info = f"{base}/server/server_info.rawproto"
        started = os.stat(info).st_mtime_ns
        serves = False
        while not serves and process.poll() is None and time.monotonic() - start < 120:
            time.sleep(0.1)
            with contextlib.suppress(FileNotFoundError):
                serves = os.stat(info).st_mtime_ns != started
        if restart == "client":
            serves = process.wait() == 0
        killed = not group(old)
        with open(output) as f:
            print("".join(f"  {l}" for l in f))
        print(f"  after {time.monotonic() - start:.1f} s: new server {'serves' if serves else 'did not start'}, "
              f"old processes {'killed' if killed else 'still run'}", flush=True)
        expected = (True, DARWIN) if name == "after" or restart == "client" else (not DARWIN, False)
        if (serves, killed) != expected:
            errors.append(f"{label}: serves={serves}, killed={killed}, expected {expected}")
        if serves:
            # This script doesn't wait for exec-server before the client returns, so it becomes a zombie.
            shutdown(label, bazel, base)
        process.wait()
        for line in group(old):
            send_signal(int(line.split()[0]), signal.SIGKILL)


os.makedirs(WS)
os.makedirs(RESULTS)
for path, text in FILES.items():
    with open(f"{WS}/{path}", "w") as f:
        f.write(text.replace("FILES_PER_SANDBOX", str(FILES_PER_SANDBOX)))
os.chmod(f"{WS}/status.sh", 0o755)

SCENARIOS = {"left-behind": left_behind, "big-sandbox": big_sandbox, "crash": crash}
for scenario in options.scenarios:
    for name, bazel in ("before", options.before), ("after", options.after):
        if bazel:
            SCENARIOS[scenario](name, bazel)
print("\n| shutdown | client, s | server gone after, s | waited 60 s |\n| --- | ---: | ---: | --- |")
for label, seconds, gone, waited in rows:
    print(f"| {label} | {seconds:.1f} | {gone:.1f} | {waited} |")
if errors:
    sys.exit("\n".join(errors))
