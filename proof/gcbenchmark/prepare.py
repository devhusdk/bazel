"""Copies the benchmark into a checkout of Bazel, and lets FileSystemLock time exclusive locks."""

import pathlib
import re
import shutil
import sys

here = pathlib.Path(__file__).parent
checkout = pathlib.Path(sys.argv[1])
package = checkout / "src/test/java/com/google/devtools/build/lib/bazel/repository/cache/gcbenchmark"
package.mkdir()
for name in ("BUILD", "GcBenchmark.java"):
    shutil.copy(here / name, package / name)

path = checkout / "src/main/java/com/google/devtools/build/lib/util/FileSystemLock.java"
source = path.read_text(encoding="utf-8")


def replace(old, new, count=1):
    global source
    if not source.count(old) >= 1:
        raise ValueError(f"no match of {old!r}")
    source = source.replace(old, new, count)


replace(
    "  private final FileLock lock;\n",
    """  private final FileLock lock;
  public static volatile long maxExclusiveNanos;
  public static volatile long exclusiveNanos;
  private boolean timed = true;
  private final long acquired = System.nanoTime();
""",
)
# The first one is in tryGet, which only takes the lock of the check for free space. No command
# waits for that one.
replace(
    "    return new FileSystemLock(channel, lock);\n",
    """    var untimed = new FileSystemLock(channel, lock);
    untimed.timed = false;
    return untimed;
""",
)
assert source.index("untimed") < source.index(" get(Path path")
replace(
    "      lock.release();\n",
    """      boolean exclusive = !lock.isShared();
      lock.release();
      if (timed && exclusive) {
        long nanos = System.nanoTime() - acquired;
        maxExclusiveNanos = Math.max(maxExclusiveNanos, nanos);
        exclusiveNanos += nanos;
      }
""",
)
path.write_text(source, encoding="utf-8")
