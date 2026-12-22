package com.google.devtools.build.lib.bazel.repository.cache;

import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.util.FileSystems;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Measures garbage collection of a repo contents cache with many small entries and two identical
 * large ones: how long a pass takes, how long it holds the cache-wide lock, how long another
 * process waits for that lock, and how much heap it needs.
 *
 * <pre>GcBenchmark DIR PROBER.py ENTRIES LARGE_FILES (writable|read-only) (time|heap)</pre>
 */
public final class GcBenchmark {
  private static final int SMALL_FILES = 8;
  private static final long DAY_NANOS = Duration.ofDays(1).toNanos();

  private final Path dir;
  private final String prober;
  private final boolean readOnly;
  private final boolean measureHeap;

  private GcBenchmark(Path dir, String prober, boolean readOnly, boolean measureHeap) {
    this.dir = dir;
    this.prober = prober;
    this.readOnly = readOnly;
    this.measureHeap = measureHeap;
  }

  public static void main(String[] args) throws Exception {
    var benchmark =
        new GcBenchmark(
            FileSystems.getNativeFileSystem().getPath(args[0]),
            args[1],
            args[4].equals("read-only"),
            args[5].equals("heap"));
    benchmark.run(Integer.parseInt(args[2]), Integer.parseInt(args[3]));
  }

  private LocalRepoContentsCache newCache() throws Exception {
    var cache = new LocalRepoContentsCache();
    cache.setPath(dir.getChild("cache"));
    if (readOnly) {
      // The ports to master don't have it.
      LocalRepoContentsCache.class.getMethod("setReadOnly", boolean.class).invoke(cache, true);
    }
    return cache;
  }

  private void run(int entries, int largeFiles) throws Exception {
    long start = System.nanoTime();
    var cache = newCache();
    long now = System.currentTimeMillis() * 1_000_000;
    // Each two entries have the same contents, as after a change of an input that the repo rule
    // read but didn't use.
    for (int i = 0; i < entries; i++) {
      add(cache, i, i / 2, SMALL_FILES, 6000, now - 2 * DAY_NANOS + i);
    }
    // More recently used than all others.
    for (int i = 0; i < 2; i++) {
      add(cache, entries + i, entries, largeFiles, 40_000, now - DAY_NANOS + i);
    }
    System.out.printf("added the entries in %.1f s%n", (System.nanoTime() - start) / 1e9);

    IdleTask age = newCache().createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO);
    IdleTask maxSize =
        newCache().createGcIdleTask(Duration.ofDays(14), Long.MAX_VALUE, Duration.ZERO);
    measure("age limit, first, cold", age, true);
    measure("age limit, again, cold", age, true);
    measure("age limit, again, warm", age, false);
    measure("size limit, first, cold", maxSize, true);
    measure("size limit, again, warm", maxSize, false);

    java.lang.reflect.Method freeSpace;
    try {
      freeSpace = LocalRepoContentsCache.class.getMethod("createFreeSpaceIdleTask", long.class);
    } catch (NoSuchMethodException e) {
      return;
    }
    java.io.File disk = dir.getPathFile();
    measure("free space, enough", (IdleTask) freeSpace.invoke(newCache(), 1L), false);
    long missing = 100L << 20;
    measure(
        "free space, 100 MiB missing, cold",
        (IdleTask) freeSpace.invoke(newCache(), disk.getUsableSpace() + missing),
        true);
    // More than the disk has, as if the limit was set too high.
    IdleTask everything =
        (IdleTask) freeSpace.invoke(newCache(), disk.getTotalSpace() + (1L << 40));
    if (measureHeap) {
      measure("free space, everything, cold", everything, true);
    } else {
      measureInterrupts("free space, everything, interrupted every 2 s", everything);
    }
  }

  private void add(
      LocalRepoContentsCache cache, int entry, int contents, int files, int maxFileSize, long mtime)
      throws Exception {
    Path external = dir.getChild("external");
    Path repo = external.getChild("repo");
    repo.deleteTree();
    var random = new Random(contents);
    byte[] content = new byte[maxFileSize];
    java.nio.file.Path repoPath = repo.getPathFile().toPath();
    for (int i = 0; i < files; i++) {
      // 20 files in each directory.
      var fileDir = repoPath.resolve("dir" + i / 400).resolve("sub" + i / 20);
      Files.createDirectories(fileDir);
      random.nextBytes(content);
      try (var out = Files.newOutputStream(fileDir.resolve("file" + i))) {
        out.write(content, 0, 1 + random.nextInt(maxFileSize));
      }
    }
    Path marker = external.getChild("@repo.marker");
    Files.writeString(marker.getPathFile().toPath(), "inputs " + entry + "\n");
    String hash =
        (UUID.nameUUIDFromBytes(("a" + entry).getBytes()).toString()
                + UUID.nameUUIDFromBytes(("b" + entry).getBytes()))
            .replace("-", "");
    var added = moveToCache(cache, repo, marker, hash);
    added.recordedInputsFile().setLastModifiedTimeNanos(mtime);
  }

  private static LocalRepoContentsCache.CandidateRepo moveToCache(
      LocalRepoContentsCache cache, Path repo, Path marker, String hash) throws Exception {
    for (var method : LocalRepoContentsCache.class.getMethods()) {
      if (method.getName().equals("moveToCache")) {
        // The one with the read-only flag also takes who gets its warnings.
        EventHandler handler = event -> System.out.println(event);
        return (LocalRepoContentsCache.CandidateRepo)
            (method.getParameterCount() == 4
                ? method.invoke(cache, "repo", repo, marker, hash)
                : method.invoke(cache, "repo", repo, marker, hash, handler));
      }
    }
    throw new NoSuchMethodException("moveToCache");
  }

  private void dropPageCache() throws IOException, InterruptedException {
    if (System.getenv("KEEP_PAGE_CACHE") != null) {
      return;
    }
    int code =
        new ProcessBuilder("sudo", "sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches")
            .inheritIO()
            .start()
            .waitFor();
    if (code != 0) {
      throw new IOException("could not drop the page cache");
    }
  }

  private void measure(String name, IdleTask task, boolean cold) throws Exception {
    if (cold) {
      dropPageCache();
    }
    if (measureHeap) {
      measureHeap(name, task);
      return;
    }
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    var probe = startProbe();
    long allocated = threads.getCurrentThreadAllocatedBytes();
    FileSystemLock.maxExclusiveNanos = 0;
    FileSystemLock.exclusiveNanos = 0;
    long start = System.nanoTime();
    task.run();
    long nanos = System.nanoTime() - start;
    allocated = threads.getCurrentThreadAllocatedBytes() - allocated;
    report(
        "%s | %.2f s | lock held at most %.0f ms, %.2f s in total | %s | %d MB allocated"
            .formatted(
                name,
                nanos / 1e9,
                FileSystemLock.maxExclusiveNanos / 1e6,
                FileSystemLock.exclusiveNanos / 1e9,
                endProbe(probe),
                allocated >> 20));
  }

  /** Runs a task as a server does that gets a new command every two seconds. */
  private void measureInterrupts(String name, IdleTask task) throws Exception {
    dropPageCache();
    long longest = 0;
    long total = 0;
    int interrupts = 0;
    while (true) {
      var failure = new AtomicReference<Exception>();
      var thread =
          new Thread(
              () -> {
                try {
                  task.run();
                } catch (Exception e) {
                  failure.set(e);
                }
              });
      long start = System.nanoTime();
      thread.start();
      thread.join(2000);
      long interrupted = System.nanoTime();
      thread.interrupt();
      thread.join();
      long end = System.nanoTime();
      total += end - start;
      if (failure.get() == null) {
        break;
      }
      if (!(failure.get() instanceof InterruptedException)) {
        throw failure.get();
      }
      interrupts++;
      if (interrupts == 200) {
        report(name + " | never finished");
        return;
      }
      longest = Math.max(longest, end - interrupted);
    }
    report(
        "%s | %.2f s | %d interrupts, the longest took %.0f ms"
            .formatted(name, total / 1e9, interrupts, longest / 1e6));
  }

  /** Reports how much the heap in use grows, by collecting garbage all the time. */
  private void measureHeap(String name, IdleTask task) throws Exception {
    long before = usedHeap();
    var failure = new AtomicReference<Exception>();
    var thread =
        new Thread(
            () -> {
              try {
                task.run();
              } catch (Exception e) {
                failure.set(e);
              }
            });
    long max = 0;
    int samples = 0;
    thread.start();
    do {
      max = Math.max(max, usedHeap() - before);
      samples++;
      thread.join(20);
    } while (thread.isAlive());
    if (failure.get() != null) {
      throw failure.get();
    }
    report("%s | at most %.1f MB more heap in use (%d samples)".formatted(name, max / 1e6, samples));
  }

  private static long usedHeap() {
    System.gc();
    return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
  }

  private Process startProbe() throws IOException {
    Path lock =
        dir.getChild("cache")
            .getChild(LocalRepoContentsCache.LAYOUT_DIR)
            .getChild(LocalRepoContentsCache.LOCK_PATH);
    var process =
        new ProcessBuilder("python3", prober, lock.getPathString())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start();
    // Written once it runs.
    if (process.getInputStream().read() != '!') {
      throw new IOException("the prober failed");
    }
    return process;
  }

  private static String endProbe(Process process) throws IOException, InterruptedException {
    process.getOutputStream().close();
    String output = new String(process.getInputStream().readAllBytes()).strip();
    if (process.waitFor() != 0) {
      throw new IOException("the prober failed");
    }
    return output;
  }

  private void report(String line) {
    System.out.printf("RESULT %s | %s%n", readOnly ? "read-only" : "writable", line);
  }
}
