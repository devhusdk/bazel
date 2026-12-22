package com.google.devtools.build.lib.bazel.repository.cache;

import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.util.FileSystems;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;

/**
 * Creates a repo contents cache, or measures garbage collection of one. bench.py runs it.
 *
 * <pre>
 * GcBench create CACHE ENTRIES LARGE_FILES
 * GcBench passes CACHE PROBER.py
 * GcBench free-space CACHE PROBER.py MISSING_BYTES
 * </pre>
 *
 * It is compiled against versions whose caches differ, so it looks up what they don't share.
 */
public final class GcBench {
  private static final int SMALL_FILES = 8;
  private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
  private static final Duration MAX_AGE = Duration.ofDays(14);

  private final Path cachePath;

  private GcBench(Path cachePath) {
    this.cachePath = cachePath;
  }

  public static void main(String[] args) throws Exception {
    var bench = new GcBench(FileSystems.getNativeFileSystem().getPath(args[1]));
    switch (args[0]) {
      case "create" -> bench.create(Integer.parseInt(args[2]), Integer.parseInt(args[3]));
      case "passes" -> bench.passes(args[2]);
      case "free-space" -> bench.freeSpace(args[2], Long.parseLong(args[3]));
      default -> throw new IllegalArgumentException(args[0]);
    }
  }

  private LocalRepoContentsCache newCache() {
    var cache = new LocalRepoContentsCache();
    cache.setPath(cachePath);
    return cache;
  }

  private static Method find(String name) throws NoSuchMethodException {
    for (var method : LocalRepoContentsCache.class.getMethods()) {
      if (method.getName().equals(name)) {
        return method;
      }
    }
    throw new NoSuchMethodException(name);
  }

  /** Whether this version has --repo_contents_cache_gc_max_size. Upstream master doesn't yet. */
  private static boolean hasMaxSize() throws NoSuchMethodException {
    return find("createGcIdleTask").getParameterCount() == 3;
  }

  private IdleTask gcTask(long maxSize) throws Exception {
    return (IdleTask)
        (hasMaxSize()
            ? find("createGcIdleTask").invoke(newCache(), MAX_AGE, maxSize, Duration.ZERO)
            : find("createGcIdleTask").invoke(newCache(), MAX_AGE, Duration.ZERO));
  }

  private void create(int entries, int largeFiles) throws Exception {
    var cache = newCache();
    long now = System.currentTimeMillis() * 1_000_000;
    for (int i = 0; i < entries; i++) {
      add(cache, i, SMALL_FILES, 6000, now - 2 * DAY_NANOS + i * 1000L);
    }
    // More recently used than all others.
    for (int i = 0; largeFiles > 0 && i < 2; i++) {
      add(cache, entries + i, largeFiles, 40_000, now - DAY_NANOS + i * 1000L);
    }
  }

  private void add(LocalRepoContentsCache cache, int entry, int files, int maxFileSize, long mtime)
      throws Exception {
    Path external = cachePath.replaceName(cachePath.getBaseName() + "-external");
    Path repo = external.getChild("repo");
    repo.deleteTree();
    var random = new Random(entry);
    byte[] content = new byte[maxFileSize];
    var repoPath = repo.getPathFile().toPath();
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
    var move = find("moveToCache");
    var added =
        (LocalRepoContentsCache.CandidateRepo)
            (move.getParameterCount() == 4
                ? move.invoke(cache, "repo", repo, marker, hash)
                : move.invoke(cache, repo, marker, hash));
    added.recordedInputsFile().setLastModifiedTimeNanos(mtime);
  }

  private void passes(String prober) throws Exception {
    IdleTask age = gcTask(0);
    IdleTask maxSize = hasMaxSize() ? gcTask(Long.MAX_VALUE) : null;
    // As the first garbage collection of a server: its code isn't compiled yet.
    measure("age, first pass of the server", age, null);
    if (maxSize != null) {
      measure("unused", maxSize, null);
    }
    measure("age, warm", age, null);
    if (maxSize != null) {
      measure("size, warm", maxSize, null);
    }
    measure("age, with a waiting process", age, prober);
    if (maxSize != null) {
      measure("size, with a waiting process", maxSize, prober);
    }
  }

  private void freeSpace(String prober, long missing) throws Exception {
    long minFreeSpace = cachePath.getPathFile().getUsableSpace() + missing;
    measure(
        "free space",
        (IdleTask) find("createFreeSpaceIdleTask").invoke(newCache(), minFreeSpace),
        prober);
  }

  private void measure(String name, IdleTask task, String prober) throws Exception {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    var probe = prober == null ? null : startProbe(prober);
    System.gc();
    FileSystemLock.maxExclusiveNanos = 0;
    FileSystemLock.exclusiveNanos = 0;
    boolean aborted = false;
    long allocated = threads.getCurrentThreadAllocatedBytes();
    long start = System.nanoTime();
    try {
      task.run();
    } catch (IdleTaskException e) {
      // Upstream master ends garbage collection when another process has the lock.
      if (probe == null || !(e.getCause() instanceof FileSystemLock.LockAlreadyHeldException)) {
        throw e;
      }
      aborted = true;
    }
    long nanos = System.nanoTime() - start;
    allocated = threads.getCurrentThreadAllocatedBytes() - allocated;
    System.out.printf(
        "{\"measure\": \"%s\", \"seconds\": %.4f, \"allocated_mb\": %.2f, \"aborted\": %b,"
            + " \"lock_max_ms\": %.2f, \"lock_total_ms\": %.2f, \"waits\": %s}%n",
        name,
        nanos / 1e9,
        allocated / 1e6,
        aborted,
        FileSystemLock.maxExclusiveNanos / 1e6,
        FileSystemLock.exclusiveNanos / 1e6,
        probe == null ? "null" : endProbe(probe));
  }

  private Process startProbe(String prober) throws Exception {
    Path root = cachePath;
    try {
      root = cachePath.getChild((String) LocalRepoContentsCache.class.getField("LAYOUT_DIR").get(null));
    } catch (NoSuchFieldException e) {
      // Upstream master has no layout directory.
    }
    var process =
        new ProcessBuilder(
                "python3", prober, root.getChild(LocalRepoContentsCache.LOCK_PATH).getPathString())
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
}
