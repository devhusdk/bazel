"""Prints how long linking large identical entries holds the cache-wide lock.

    lock-time.py BAZEL_CHECKOUT FILES_PER_ENTRY

Adds a test that shares three entries with that many files and a log line to the source, runs the
tests and restores both files. The file system of the test looks up the type of each file with one
more call than Bazel does on Linux and macOS, so the real time is shorter rather than longer.
"""

import pathlib
import subprocess
import sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from mutations import SOURCE, TARGET, mutate  # noqa: E402

TEST = SOURCE.replace("/main/", "/test/").replace(".java", "Test.java")
LOOP_END = "} while (next < items.size() && clock.nanoTime() - start < gcLockHoldTime.toNanos());"
PRINT = """
          System.err.printf(
              "LOCK_TIME %d ms, %d of %d steps done%n",
              (clock.nanoTime() - start) / 1_000_000, next, items.size());"""
NEXT_TEST = """  @Test
  public void gc_readOnly_deletesSharedContentsThatACrashLeftWritable() throws Exception {
"""
NEW_TEST = """  @Test
  public void gc_readOnly_measuresTheLockTime() throws Exception {
    assumeUnixPermissions();
    RepoEdit addFiles =
        repoDir -> {
          for (int i = 0; i < FILES; i++) {
            Path dir = repoDir.getChild("d" + i / 20);
            if (i % 20 == 0) {
              dir.createDirectory();
            }
            FileSystemUtils.writeContentAsLatin1(dir.getChild("f" + i), "");
          }
        };
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    fetchIntoCache(cache, outputBase, "first", addFiles);
    fetchIntoCache(cache, outputBase, "second", addFiles);
    fetchIntoCache(cache, outputBase, "third", addFiles);
    System.err.println("LOCK_TIME start");
    collectIdle(cache);
    System.err.println("LOCK_TIME end");
    assertThat(sharedContents(outputBase)).hasSize(1);
  }

"""


def main(checkout, files):
    source = pathlib.Path(checkout, SOURCE)
    test = pathlib.Path(checkout, TEST)
    originals = [(path, path.read_text(encoding="utf-8")) for path in (source, test)]
    new_test = NEW_TEST.replace("FILES", str(int(files)))
    edits = [(LOOP_END, LOOP_END + PRINT)], [(NEXT_TEST, new_test + NEXT_TEST)]
    try:
        for (path, text), edit in zip(originals, edits):
            path.write_text(mutate(text, edit), encoding="utf-8")
        code = subprocess.run(
            ["bazel", "test", "--test_output=errors", TARGET], cwd=checkout, check=False
        ).returncode
    finally:
        for path, text in originals:
            path.write_text(text, encoding="utf-8")
    logs = pathlib.Path(checkout, "bazel-testlogs", TARGET[2:].replace(":", "/"))
    measured = []
    for log in logs.rglob("test.log"):
        inside = False
        for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
            if "LOCK_TIME" in line:
                inside = inside and "LOCK_TIME end" not in line or "LOCK_TIME start" in line
                measured += [line] if inside and "start" not in line else []
    print(f"exit code {code}, {files} files per entry, each time the lock was held:")
    print("\n".join(measured) or "PROBLEM: nothing measured")
    return 0 if code == 0 and measured else 1


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
