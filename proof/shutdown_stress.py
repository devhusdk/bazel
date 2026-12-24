#!/usr/bin/env python3
"""shutdown_stress.py BEFORE AFTER WORK_DIR RESULTS_DIR ROUNDS

left-behind: a workspace status command leaves a process behind; how long does `bazel shutdown` take?
big-sandbox: the sandboxes of a finished build hold many files; how long does the shutdown take, and
             are the files deleted without another server?
load:        ROUNDS times each, interrupts a build with busy workers and sandboxes, then shuts down.

A shutdown that lasts more than 4 s is recorded every 5 s: whether the server itself still runs, the
processes in its group, and a thread dump of it (SIGQUIT, into jvm.out).
"""
import os
import re
import shutil
import signal
import subprocess
import sys
import time

BEFORE, AFTER, WORK, RESULTS = (os.path.abspath(p) for p in sys.argv[1:5])
ROUNDS = int(sys.argv[5])
FILES_PER_SANDBOX = int(os.environ.get("FILES_PER_SANDBOX", "150000"))
WS = f"{WORK}/ws"
CPUS = os.cpu_count()
rows = []

FILES = {
    "MODULE.bazel": "",
    "status.sh": "#!/bin/sh\nnohup sleep 300 >/dev/null 2>&1 </dev/null &\necho STABLE_X y\n",
    "worker.py": """
import json, sys, time
def work(path):
    end = time.time() + 2
    while time.time() < end: sum(range(10000))
    open(path, "w").close()
if sys.argv[-1] != "--persistent_worker":
    work(open(sys.argv[-1][1:]).read().strip())
    sys.exit()
for line in sys.stdin:
    request = json.loads(line)
    work(request["arguments"][0])
    print(json.dumps({"exitCode": 0, "output": "", "requestId": request.get("requestId", 0)}), flush=True)
""",
    "defs.bzl": """
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    if ctx.attr.worker:
        args = ctx.actions.args()
        args.add(out)
        args.use_param_file("@%s", use_always = True)
        args.set_param_file_format("multiline")
        ctx.actions.run(
            executable = "/usr/bin/python3",
            arguments = [ctx.file._worker.path, args],
            tools = [ctx.file._worker],
            outputs = [out],
            mnemonic = "Work",
            execution_requirements = {"supports-workers": "1", "requires-worker-protocol": "json"},
        )
    else:
        # Many files in the sandbox, for the deletion at the end.
        ctx.actions.run_shell(
            outputs = [out],
            command = "mkdir d; i=0; while [ $i -lt %d ]; do echo > d/$i; i=$((i+1)); done; touch %s" % (ctx.attr.files, out.path),
        )
    return DefaultInfo(files = depset([out]))
item = rule(_impl, attrs = {
    "worker": attr.bool(),
    "files": attr.int(default = 4000),
    "_worker": attr.label(default = "//:worker.py", allow_single_file = True),
})
""",
    "BUILD.bazel": """
load(":defs.bzl", "item")
exports_files(["worker.py"])
genrule(name = "stamped", outs = ["stamped.txt"], cmd = "cat bazel-out/stable-status.txt > $@", stamp = 1)
[item(name = "w%d" % i, worker = True) for i in range(400)]
[item(name = "s%d" % i) for i in range(400)]
[item(name = "big%d" % i, files = FILES_PER_SANDBOX) for i in range(8)]
filegroup(name = "big", srcs = [":big%d" % i for i in range(8)])
filegroup(name = "all", srcs = [":w%d" % i for i in range(400)] + [":s%d" % i for i in range(400)])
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


def shutdown(label, bazel, base):
    out = f"{RESULTS}/{label}"
    os.makedirs(out)
    with open(f"{base}/server/server.pid.txt") as f:
        pid = int(f.read())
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
                    os.kill(pid, signal.SIGQUIT)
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
        os.kill(int(line.split()[0]), signal.SIGKILL)
    return waited


def left_behind(label, bazel):
    base = f"{WORK}/{label}"
    subprocess.run(command(bazel, base, "build", f"--workspace_status_command={WS}/status.sh", "//:stamped"),
                   cwd=WS, check=True)
    return shutdown(label, bazel, base)


def big_sandbox(label, bazel):
    base = f"{WORK}/{label}"
    subprocess.run(command(bazel, base, "build", "--curses=no", "--show_progress_rate_limit=60", "//:big"),
                   cwd=WS, check=True)
    shutdown(label, bazel, base)
    # No other server runs with this output base, so nothing else can delete the files.
    trash = f"{base}/sandbox/_moved_trash_dir"
    start = time.monotonic()
    while os.path.isdir(trash) and os.listdir(trash) and time.monotonic() - start < 900:
        time.sleep(1)
    left = [os.path.join(d, name) for d, dirs, files in os.walk(f"{base}/sandbox") for name in dirs + files]
    left = [path for path in left if path != trash]
    print(f"  {time.monotonic() - start:.0f} s after the shutdown: {len(left)} files left", flush=True)
    return not left


def load(label, bazel, base):
    log = f"{RESULTS}/{label}.build.txt"
    with open(log, "w") as f:
        build = subprocess.Popen(
            command(bazel, base, "build", f"--jobs={CPUS * 4}", f"--local_resources=cpu={CPUS * 4}",
                    f"--worker_max_instances={CPUS * 2}", "--strategy=Work=worker", "--curses=no",
                    "--show_progress_rate_limit=1", "//:all"),
            cwd=WS, stdout=f, stderr=f, start_new_session=True)
    # Interrupt in the middle of the work, at another point in each round.
    done = 40 + 10 * (len(rows) % 5)
    while build.poll() is None:
        with open(log) as f:
            progress = re.findall(r"\[(\d[\d,]*) / [\d,]+\]", f.read())
        if progress and int(progress[-1].replace(",", "")) >= done:
            build.send_signal(signal.SIGINT)
            break
        time.sleep(0.2)
    if build.wait() != 8:
        with open(log) as f:
            print(f.read()[-3000:])
        raise SystemExit(f"{label}: the build ended with {build.returncode}, not interrupted")
    shutdown(label, bazel, base)
    subprocess.run(command(bazel, base, "clean"), cwd=WS, check=True, capture_output=True)


os.makedirs(WS)
os.makedirs(RESULTS)
FILES["BUILD.bazel"] = FILES["BUILD.bazel"].replace("FILES_PER_SANDBOX", str(FILES_PER_SANDBOX))
for path, text in FILES.items():
    with open(f"{WS}/{path}", "w") as f:
        f.write(text)
os.chmod(f"{WS}/status.sh", 0o755)

waited_before = left_behind("left-behind-before", BEFORE)
waited_after = left_behind("left-behind-after", AFTER)
big_sandbox("big-sandbox-before", BEFORE)
deleted_after = big_sandbox("big-sandbox-after", AFTER)
for n in range(ROUNDS):
    for name, bazel in ("before", BEFORE), ("after", AFTER):
        load(f"load-{name}-{n}", bazel, f"{WORK}/load-{name}")
        subprocess.run(command(bazel, f"{WORK}/load-{name}", "shutdown"), cwd=WS, check=True)
print("\n| shutdown | client, s | server gone after, s | waited 60 s |\n| --- | ---: | ---: | --- |")
for label, seconds, gone, waited in rows:
    print(f"| {label} | {seconds:.1f} | {gone:.1f} | {waited} |")
if sys.platform == "darwin" and (not waited_before or waited_after):
    sys.exit("the left-behind process must delay only the Bazel without the fix")
if not deleted_after:
    sys.exit("files of the sandboxes are left after the shutdown")
