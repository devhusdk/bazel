"""Finds tests of prs.py that their target doesn't have. run.py does this before it builds anything.

Usage: check_targets.py SOURCES

SOURCES is a checkout of LANDING. A target passes even if it lacks a test that MUST_RUN names under it,
so that would only show after the whole job.
"""

import ast
import builtins
import collections
import pathlib
import re
import sys

import prs


class Unknown:
    """Stands for a value from a .bzl file. In a list, it adds nothing."""

    def __call__(self, *args, **kwargs):
        return self

    def __getattr__(self, name):
        return self

    def __iter__(self):
        return iter(())

    def __add__(self, other):
        return other

    __radd__ = __add__


def _select(branches, **kwargs):
    lists = [value for value in branches.values() if isinstance(value, list)]
    return [item for value in lists for item in value] if lists else Unknown()


class Packages:
    def __init__(self, sources):
        self.sources = sources
        self.rules = {}

    def _glob(self, package):
        def glob(include, exclude=(), **kwargs):
            # Without the files of packages below this one.
            files = {file for pattern in include for file in package.glob(pattern) if file.is_file()}
            files -= {file for pattern in exclude for file in package.glob(pattern)}
            return sorted(
                file.relative_to(package).as_posix()
                for file in files
                if not any((parent / "BUILD").is_file() for parent in file.parents if package in parent.parents)
            )

        return glob

    def _load(self, name):
        """Returns the attributes of each rule in a package. The BUILD files are also valid Python."""
        path = self.sources / name / "BUILD"
        tree = ast.parse(path.read_text(encoding="utf-8"), str(path))
        rules = {}

        def rule(*args, **kwargs):
            if "name" in kwargs:
                rules[kwargs["name"]] = kwargs
            return Unknown()

        used = {node.id for node in ast.walk(tree) if isinstance(node, ast.Name)}
        called = {node.func.id for node in ast.walk(tree) if isinstance(node, ast.Call) and isinstance(node.func, ast.Name)}
        names = {name: rule if name in called else Unknown() for name in used if not hasattr(builtins, name)}
        names |= {"glob": self._glob(path.parent), "select": _select}
        exec(compile(tree, str(path), "exec"), names)
        return rules

    def rule(self, label):
        package, name = label.removeprefix("//").split(":")
        if package not in self.rules:
            self.rules[package] = self._load(package)
        return self.rules[package].get(name)

    def test_files(self, label):
        """Returns the sources of a test, and for a suite of classes those of its libraries."""
        package = label.removeprefix("//").split(":")[0]
        rule = self.rule(label)
        files = []
        for source in rule.get("srcs") or ():
            source = source.removeprefix(":")
            if not source.startswith(("//", "@")) and self.rule(f"//{package}:{source}") is None:
                files.append(self.sources / package / source)
        if not files:
            for library in rule.get("runtime_deps") or ():
                if library.startswith(":"):
                    files += self.test_files(f"//{package}{library}")
        return files


def _has_test(text, test_class, method):
    if not re.search(rf"^\s*(?:(?:public )?void|def|function) +{method} *\(", text, re.MULTILINE):
        return bool(re.search(rf"^TEST(?:_F)?\({test_class}, {method}\)", text, re.MULTILINE))
    # Shell tests have no class.
    return not test_class or bool(re.search(rf"\bclass {test_class}\b", text))


def misplaced(sources, job):
    """Returns what is wrong with the tests that a job has to run."""
    packages = Packages(sources)
    problems = []
    for pr, targets in prs.TESTS.get(job, {}).items():
        for target in targets:
            rule = packages.rule(target)
            if rule is None:
                problems.append(f"PR {pr}: {target} doesn't exist")
            elif job == "windows" and "no_windows" in (rule.get("tags") or ()) and target not in prs.FILTERS[job]:
                problems.append(f"PR {pr}: {target} has the tag no_windows")
    known = collections.defaultdict(set)
    for targets in prs.TESTS.values():
        for pr, labels in targets.items():
            known[pr].update(labels)
    for pr, tests in prs.MUST_RUN.items():
        for target, names in tests.items():
            if target not in known[pr]:
                problems.append(f"PR {pr}: {target} is in MUST_RUN, but in no job of TESTS")
            if target not in prs.TESTS.get(job, {}).get(pr, ()) or packages.rule(target) is None:
                continue
            texts = [file.read_text(encoding="utf-8") for file in packages.test_files(target)]
            for name in names:
                if not any(_has_test(text, *name.split("#")) for text in texts):
                    problems.append(f"PR {pr}: {target} doesn't have {name}")
    return problems


def main():
    problems = sorted({problem for job in prs.TESTS for problem in misplaced(pathlib.Path(sys.argv[1]), job)})
    print("\n".join(problems) or "each test is in its target")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
