"""Copies the benchmark into a checkout of Bazel, and lets FileSystemLock time the cache-wide lock."""

import pathlib
import shutil
import sys

here = pathlib.Path(__file__).parent
checkout = pathlib.Path(sys.argv[1])
package = checkout / "src/test/java/com/google/devtools/build/lib/bazel/repository/cache/gcbench"
shutil.rmtree(package, ignore_errors=True)
package.mkdir()
shutil.copy(here / "BUILD.bazel-src", package / "BUILD")
shutil.copy(here / "GcBench.java", package / "GcBench.java")

path = checkout / "src/main/java/com/google/devtools/build/lib/util/FileSystemLock.java"
source = path.read_text(encoding="utf-8")


def replace(old, new, count):
    global source
    if source.count(old) != count:
        raise ValueError(f"{source.count(old)} matches of {old!r}, not {count}")
    source = source.replace(old, new)


replace(
    "  private final FileLock lock;\n",
    """  private final FileLock lock;
  public static volatile long maxExclusiveNanos;
  public static volatile long exclusiveNanos;
  private boolean timed;
  private final long acquired = System.nanoTime();
""",
    1,
)
# Not the locks of leases and of the check for free space, which no command waits for.
replace(
    "    return new FileSystemLock(channel, lock);\n",
    """    var result = new FileSystemLock(channel, lock);
    result.timed = path.getBaseName().equals("gc_lock") && !lock.isShared();
    return result;
""",
    2,
)
replace(
    "      lock.release();\n",
    """      lock.release();
      if (timed) {
        long nanos = System.nanoTime() - acquired;
        maxExclusiveNanos = Math.max(maxExclusiveNanos, nanos);
        exclusiveNanos += nanos;
      }
""",
    1,
)
path.write_text(source, encoding="utf-8")
