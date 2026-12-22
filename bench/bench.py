"""Compares build time and sandbox disk use with and without a limit on stashed sandboxes.

Usage: bench.py BIN_DIR OUT_DIR [--rounds N] [--inmemory] [--large] [--deadline-minutes N]

The build has several stages with a mnemonic each. The actions of a stage run in parallel, have
thousands of inputs and take half a second. A stage waits for the one before it, so that each
mnemonic reaches the full parallelism. A round has these builds for every variant, on one server:

  first:    after `clean`, so without any stash
  full:     an input of every action has changed
  one each: an input of one action per stage has changed
  at once:  like full, but started right after another full build, while the server may still be
            deleting that one's sandboxes

Before each other build, the pending deletions are awaited, then what is left in the sandbox
directory is counted. --large has as many inputs per action as the largest stashes seen in
practice, but fewer actions and only two variants, so that it fits on a hosted runner.

OUT_DIR gets results.tsv and, after every round, summary.md.
"""

import argparse
import os
import pathlib
import shutil
import statistics
import subprocess
import time

DEFS = """
def _stage_impl(ctx):
    outs = []
    for own in ctx.files.own:
        out = ctx.actions.declare_file(ctx.label.name + "/" + own.basename)
        ctx.actions.run_shell(
            outputs = [out],
            inputs = depset([own, ctx.file.stamp], transitive = [
                depset(ctx.files.data),
                depset(ctx.files.previous),
            ]),
            # The output is always the same, so a changed input doesn't rerun the later stages.
            command = "sleep 0.5; : > " + out.path,
            mnemonic = ctx.attr.mnemonic,
        )
        outs.append(out)
    return [DefaultInfo(files = depset(outs))]

stage = rule(
    implementation = _stage_impl,
    attrs = {
        "data": attr.label_list(allow_files = True),
        "mnemonic": attr.string(),
        "own": attr.label_list(allow_files = True),
        "previous": attr.label_list(),
        "stamp": attr.label(allow_single_file = True),
    },
)
"""

BUILD = """
load(":defs.bzl", "stage")

[stage(
    name = "stage%d" % i,
    data = glob(["data/**"]),
    mnemonic = "Stage%d" % i,
    own = glob(["own%d/*" % i]),
    previous = [":stage%d" % (i - 1)] if i else [],
    stamp = "stamp",
) for i in range({stages})]
"""

PARALLEL = 16

# Name, binary, limit. The old binary has no limit.
VARIANTS = {
    "old": ("old", None),
    "limit 8": ("new", 8),
    "limit 4 (default)": ("new", 4),
    "limit 0": ("new", 0),
}
LARGE_VARIANTS = ("old", "limit 4 (default)")
BUILDS = ("first", "full", "one each", "at once")


class Bench:
    def __init__(self, args):
        self.args = args
        self.variants = list(LARGE_VARIANTS if args.large else VARIANTS)
        self.stages, self.actions, self.inputs = (2, 32, 27500) if args.large else (4, 48, 2000)
        self.base = args.out_dir.parent / "bench"
        self.workspace = self.base / "workspace"
        self.workspace.mkdir(parents=True)
        self.changes = 0
        self.write("MODULE.bazel", 'module(name = "bench")\n')
        self.write("defs.bzl", DEFS)
        self.write("BUILD", BUILD.replace("{stages}", str(self.stages)))
        self.write("stamp", "")
        for index in range(self.inputs):
            self.write(f"data/directory_{index // 50}/some_input_file_{index}.txt", f"{index}\n")
        for stage in range(self.stages):
            for action in range(self.actions):
                self.write(f"own{stage}/action_{action}", "")
        self.results = {}

    def write(self, name, text):
        path = self.workspace / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def change(self, *names):
        self.changes += 1
        for name in names:
            self.write(name, f"change {self.changes}\n")

    def output_base(self, variant):
        return self.base / f"output-{list(VARIANTS).index(variant)}"

    def bazel(self, variant, *command):
        binary, _ = VARIANTS[variant]
        return subprocess.run(
            [
                self.args.bin_dir / f"bazel-{binary}",
                "--ignore_all_rc_files",
                f"--output_user_root={self.base / 'root'}",
                f"--output_base={self.output_base(variant)}",
                *command,
            ],
            cwd=self.workspace,
        ).returncode

    def build(self, variant, *targets):
        """Returns the exit code and the wall time of a build."""
        _, limit = VARIANTS[variant]
        flags = [
            "--spawn_strategy=sandboxed",
            "--reuse_sandbox_directories",
            f"--experimental_inmemory_sandbox_stashes={self.args.inmemory}",
            f"--jobs={PARALLEL}",
            f"--local_resources=cpu={PARALLEL}",
            "--lockfile_mode=off",
            "--noshow_progress",
            "--color=no",
            "--curses=no",
        ]
        if limit is not None:
            flags.append(f"--experimental_max_stashed_sandboxes_per_mnemonic={limit}")
        start = time.monotonic()
        code = self.bazel(variant, "build", *flags, *targets)
        return code, time.monotonic() - start

    def warm_up(self, variant):
        """Downloads what a build needs, so that no round does."""
        for attempt in range(1, 6):
            code, _ = self.build(variant, "//:stage0")
            if code == 0:
                break
            time.sleep(30 * attempt)
        else:
            raise SystemExit(f"{variant} can't build")
        self.check(self.bazel(variant, "shutdown"))

    @staticmethod
    def check(code):
        if code:
            raise SystemExit(f"Bazel exited with {code}")

    def pending_deletions(self, variant):
        """Returns how many trees the server is deleting or still has to."""
        trash = self.output_base(variant) / "sandbox" / "_moved_trash_dir"
        return len(list(trash.iterdir())) if trash.exists() else 0

    def await_deletions(self, variant):
        """Returns how long the server kept deleting sandboxes."""
        start = time.monotonic()
        while self.pending_deletions(variant):
            if time.monotonic() - start > 1200:
                raise SystemExit(f"the trash of {variant} still isn't empty")
            time.sleep(0.05)
        return time.monotonic() - start

    def sandbox_state(self, variant):
        """Returns the stashes of each mnemonic, and the MB and files in the sandbox directory."""
        sandbox = self.output_base(variant) / "sandbox"
        stashes = [
            len([path for path in directory.iterdir() if path.name.isdigit()])
            for directory in sorted((sandbox / "sandbox_stash").iterdir())
        ]
        blocks = files = 0
        for directory, names, others in os.walk(sandbox):
            for name in names + others:
                blocks += os.lstat(os.path.join(directory, name)).st_blocks
                files += 1
        return stashes, blocks * 512 / 1e6, files

    def run(self, variant):
        """Returns the metrics of one round of a variant."""
        _, limit = VARIANTS[variant]
        self.check(self.bazel(variant, "clean"))
        self.await_deletions(variant)
        metrics = {}
        for build in BUILDS:
            if build in ("full", "at once"):
                self.change("stamp")
            elif build == "one each":
                self.change(*(f"own{stage}/action_0" for stage in range(self.stages)))
            if build == "at once":
                code, _ = self.build(variant, "//:all")
                self.check(code)
                self.change("stamp")
                pending = self.pending_deletions(variant)
                metrics[f"{build}: trees still to delete at its start"] = pending
            code, wall = self.build(variant, "//:all")
            self.check(code)
            deleting = self.await_deletions(variant)
            stashes, megabytes, files = self.sandbox_state(variant)
            print(f"{variant}, {build}: stashes {stashes}, {wall:.1f} s", flush=True)
            if len(stashes) != self.stages or (limit is not None and max(stashes) > limit):
                raise SystemExit(f"unexpected stashes: {stashes}")
            if limit is None and min(stashes) <= 8:
                raise SystemExit(f"too few stashes for a limit to matter: {stashes}")
            metrics[f"{build}: wall time (s)"] = wall
            metrics[f"{build}: stashes afterwards"] = sum(stashes)
            metrics[f"{build}: sandbox disk afterwards (MB)"] = megabytes
            metrics[f"{build}: sandbox files afterwards"] = files
            metrics[f"{build}: deleting after the build (s)"] = deleting
        # Two variants' leftovers of large sandboxes may not fit on the disk.
        self.check(self.bazel(variant, "clean"))
        self.await_deletions(variant)
        self.check(self.bazel(variant, "shutdown"))
        return metrics

    def summarize(self, rounds):
        lines = [
            f"{self.stages} mnemonics with {self.actions} actions each, "
            f"{self.inputs} inputs per action, "
            f"{PARALLEL} in parallel on {os.cpu_count()} CPUs, "
            f"in-memory stashes: {self.args.inmemory}. "
            f"{rounds} of {self.args.rounds} rounds. Medians of the rounds, with their range.",
            "",
            f"| metric | {' | '.join(self.variants)} |",
            "|---|" + "---|" * len(self.variants),
        ]
        for metric, values in self.results.items():
            cells = [
                f"{statistics.median(v):,.1f} ({min(v):,.1f} to {max(v):,.1f})"
                for v in (values[variant] for variant in self.variants)
            ]
            lines.append(f"| {metric} | {' | '.join(cells)} |")
        (self.args.out_dir / "summary.md").write_text("\n".join(lines) + "\n")

    def main(self):
        begin = time.monotonic()
        for variant in self.variants:
            self.warm_up(variant)
        longest = 0
        names = self.variants
        for index in range(self.args.rounds):
            round_start = time.monotonic()
            if round_start - begin + longest * 1.05 > self.args.deadline_minutes * 60:
                print(f"no time for round {index + 1}")
                break
            measured = {}
            # Another variant goes first in each round.
            first = index % len(names)
            for variant in names[first:] + names[:first]:
                measured[variant] = self.run(variant)
                with (self.args.out_dir / "results.tsv").open("a") as file:
                    for metric, value in measured[variant].items():
                        file.write(f"{index + 1}\t{variant}\t{metric}\t{value}\n")
            # Only whole rounds, so that all variants have as many values.
            for variant, metrics in measured.items():
                for metric, value in metrics.items():
                    values = self.results.setdefault(metric, {v: [] for v in self.variants})
                    values[variant].append(value)
            self.summarize(index + 1)
            longest = max(longest, time.monotonic() - round_start)


def parse():
    parser = argparse.ArgumentParser()
    parser.add_argument("bin_dir", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("out_dir", type=lambda p: pathlib.Path(p).resolve())
    parser.add_argument("--rounds", type=int, default=8)
    parser.add_argument("--inmemory", action="store_true")
    parser.add_argument("--large", action="store_true")
    parser.add_argument("--deadline-minutes", type=float, default=150)
    return parser.parse_args()


if __name__ == "__main__":
    arguments = parse()
    shutil.rmtree(arguments.out_dir, ignore_errors=True)
    arguments.out_dir.mkdir(parents=True)
    Bench(arguments).main()
