"""Measures how long local actions for several CPUs wait in a stream of actions for 1.

Usage: bench.py BIN_DIR OUT_DIR [--rounds N]

The actions only sleep and Bazel gets 4 CPUs, so this shows the effect of the order alone. Every run
has a new output base. The order of the arms turns around from round to round.
"""

import argparse
import pathlib
import shutil
import statistics
import subprocess
import time

HERE = pathlib.Path(__file__).resolve().parent
# Name, binary and options. "all missing" holds everything back that the blocked action is missing,
# "in order" only what it can use next. Both do so after 100 passes.
ARMS = {"old": ("old", []), "all missing": ("younger", []),
        "in order": ("fixed", ["--experimental_prevent_local_action_starvation"]),
        "in order, flag off": ("fixed", [])}
CASES = {
    "chain": "one action for 2 CPUs, 20 more behind it",
    "alone": "one action for 2 CPUs, nothing behind it",
    "many": "121 of 1,202 actions need 2 CPUs",
    "gpu": "one action for 4 CPUs and the gpu, which an action for 1 CPU uses for 30 s",
}
METRICS = [
    ("wall time (s)", "{:.1f}"),
    ("wait of the first wide action (s)", "{:.1f}"),
    ("actions that started during that wait", "{:.0f}"),
    ("last start of a wide action (s)", "{:.1f}"),
]


def run(bin_dir, work, arm, case):
    base = work / "ob"
    binary, extra = ARMS[arm]
    bazel = [str(bin_dir / f"bazel-{binary}"), "--nohome_rc", "--nosystem_rc", f"--output_base={base}",
             f"--output_user_root={work / 'user'}"]
    options = ["--local_resources=cpu=4", "--local_resources=memory=8000", "--jobs=200",
               "--local_resources=gpu=1", "--spawn_strategy=local", "--lockfile_mode=off", *extra]
    try:
        # Starts the server and loads the packages, which is not measured.
        subprocess.run(bazel + ["build", "--nobuild", *options, f"//:{case}"], cwd=HERE / "ws",
                       check=True, capture_output=True)
        start = time.monotonic()
        subprocess.run(bazel + ["build", *options, f"//:{case}"], cwd=HERE / "ws", check=True,
                       capture_output=True, timeout=900)
        wall = time.monotonic() - start
        outputs = base / "execroot/_main/bazel-out"
        starts = {f.name: float(f.read_text()) for f in outputs.glob(f"*/bin/{case}/*")}
        assert len(starts) >= 1202, len(starts)
        zero = min(starts.values())
        first, ready = starts["wide_first"], starts["ready"] + 1
        if case == "gpu":
            # The case shows nothing if the wide action was first, or if both could use the gpu at once.
            assert first >= starts["gpu_hold"] + 30, (first, starts["gpu_hold"])
        return [wall, first - ready, sum(ready < s < first for s in starts.values()),
                max(s for n, s in starts.items() if n.startswith("wide")) - zero]
    except subprocess.CalledProcessError as e:
        print(e.stderr.decode()[-3000:], flush=True)
        raise
    finally:
        subprocess.run(bazel + ["shutdown"], cwd=HERE / "ws", capture_output=True)
        subprocess.run(["chmod", "-R", "u+w", str(base)], check=True)
        shutil.rmtree(base)


def summary(results, rounds):
    lines = [f"Medians of {rounds} rounds, with their range.", "",
             "| case | metric | " + " | ".join(ARMS) + " |", "|---" * (2 + len(ARMS)) + "|"]
    for case, text in CASES.items():
        for i, (metric, form) in enumerate(METRICS):
            cells = []
            for arm in ARMS:
                values = [r[i] for r in results.get((case, arm), [])]
                cells.append(f"{form.format(statistics.median(values))} "
                             f"({form.format(min(values))} to {form.format(max(values))})" if values else "-")
            lines.append("| " + " | ".join([text, metric, *cells]) + " |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("bin", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("out", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("--rounds", type=int, default=6)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    work = args.out.parent / "bench-work"
    work.mkdir(exist_ok=True)
    results = {}
    with open(args.out / "results.tsv", "w") as tsv:
        for number in range(1, args.rounds + 1):
            for case in CASES:
                for arm in ARMS if number % 2 else reversed(ARMS):
                    result = run(args.bin, work, arm, case)
                    results.setdefault((case, arm), []).append(result)
                    print(number, case, arm, *(f"{v:.1f}" for v in result), sep="\t", flush=True)
                    print(number, case, arm, *(f"{v:.2f}" for v in result), sep="\t", file=tsv, flush=True)
            (args.out / "summary.md").write_text(summary(results, number))


main()
