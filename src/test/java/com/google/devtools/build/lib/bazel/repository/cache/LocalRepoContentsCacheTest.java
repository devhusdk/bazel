// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.bazel.repository.cache;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Range;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.CandidateRepo;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.LinkedEntry;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.UsableSpace;
import com.google.devtools.build.lib.clock.Clock;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.testutil.ExternalFileSystemLock;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.util.FileSystemLock.LockMode;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.JavaIoFileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link LocalRepoContentsCache}. */
@RunWith(JUnit4.class)
public final class LocalRepoContentsCacheTest {
  private static Path root(Path cachePath) {
    return cachePath.getChild(LocalRepoContentsCache.LAYOUT_DIR);
  }

  private static Path leases(Path cachePath) {
    return root(cachePath).getChild(LocalRepoContentsCache.LEASES_PATH);
  }

  /** Adds an entry named by {@link #id}. */
  private static Path addRepo(Path cachePath, String hashLabel, String name) throws IOException {
    var entry = root(cachePath).getRelative(hashOf(hashLabel));
    var repo = entry.getRelative(uuidOf(name));
    repo.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(repo.getRelative("data"), "data");
    var inputs =
        repo.replaceName(repo.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    FileSystemUtils.writeContentAsLatin1(inputs, hashLabel + name);
    inputs.setLastModifiedTimeNanos(1);
    return repo;
  }

  private static LocalRepoContentsCache newCache(Path cachePath) {
    var cache = new LocalRepoContentsCache();
    cache.setPath(cachePath);
    return cache;
  }

  /** Creates a contents directory with a file in a subdirectory, all of them read-only if asked. */
  private static Path addContents(Path contentsDir, boolean readOnly) throws IOException {
    Path subDir = contentsDir.getChild("sub");
    subDir.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(subDir.getChild("file"), "contents");
    if (readOnly) {
      subDir.getChild("file").setWritable(false);
      subDir.setWritable(false);
      contentsDir.setWritable(false);
    }
    return contentsDir;
  }

  /** Returns a name of the form of an entry directory, that is, a predeclared inputs hash. */
  private static String hash(char c) {
    return String.valueOf(c).repeat(64);
  }

  /** Returns a name of the form of a contents directory below an entry directory. */
  private static String uuid() {
    return UUID.randomUUID().toString();
  }

  /** Returns the predeclared inputs hash that a test names {@code label}. */
  private static String hashOf(String label) {
    return Hashing.sha256().hashString(label, UTF_8).toString();
  }

  /** Returns the contents directory name that a test names {@code label}. */
  private static String uuidOf(String label) {
    return UUID.nameUUIDFromBytes(label.getBytes(UTF_8)).toString();
  }

  /** Returns the id of the entry that {@link #addRepo} adds for the given names. */
  private static String id(String hashLabel, String name) {
    return hashOf(hashLabel) + "/" + uuidOf(name);
  }

  /** Returns the entries listed in an entries file, without the empty lines that appends leave. */
  private static ImmutableList<String> entriesIn(Path entriesFile) throws IOException {
    return FileSystemUtils.readContent(entriesFile, ISO_8859_1)
        .lines()
        .filter(line -> !line.isEmpty())
        .collect(toImmutableList());
  }

  private static void assertTrashIsEmpty(Path cachePath) throws IOException {
    assertThat(cachePath.getChild(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_deletesEntryWithReadOnlyContents() throws Exception {
    // Windows has no read-only directories.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path cachePath = newCachePath();
    Path entryDir = cachePath.getChild(hash('a'));
    String name = uuid();
    Path contentsDir = addContents(entryDir.getChild(name), /* readOnly= */ true);
    Path recordedInputsFile = entryDir.getChild(name + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(recordedInputsFile, "inputs");
    recordedInputsFile.setLastModifiedTimeNanos(1);

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(recordedInputsFile.exists()).isFalse();
    assertThat(contentsDir.exists()).isFalse();
    assertTrashIsEmpty(cachePath);
  }

  @Test
  public void gc_deletesOldContentsWithoutRecordedInputs() throws Exception {
    Path cachePath = newCachePath();
    Path entryDir = cachePath.getChild(hash('a'));
    // Left behind by a GC that deleted the recorded inputs file, but couldn't move the read-only
    // directory to the trash.
    Path orphan =
        addContents(entryDir.getChild(uuid()), /* readOnly= */ OS.getCurrent() != OS.WINDOWS);
    orphan.setLastModifiedTimeNanos(1);
    // Too recent to be sure that no server is still moving it into the cache.
    Path recentOrphan = addContents(entryDir.getChild(uuid()), /* readOnly= */ false);
    String usedName = uuid();
    Path used = addContents(entryDir.getChild(usedName), /* readOnly= */ false);
    used.setLastModifiedTimeNanos(1);
    FileSystemUtils.writeContentAsLatin1(entryDir.getChild(usedName + ".recorded_inputs"), "");

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(orphan.exists()).isFalse();
    assertThat(recentOrphan.exists()).isTrue();
    assertThat(used.exists()).isTrue();
    assertTrashIsEmpty(cachePath);
  }

  @Test
  public void gc_keepsDirectoriesItDidNotCreate() throws Exception {
    Path cachePath = newCachePath();
    Path orphan =
        addContents(cachePath.getRelative(hash('a') + "/" + uuid()), /* readOnly= */ false);
    // Directories of a different cache layout sharing this root, which have no recorded inputs
    // file next to them: entry, trash and lease directories in a versioned subdirectory.
    Path otherLayoutEntry =
        addContents(cachePath.getRelative("v2/" + hash('b') + "/" + uuid()), /* readOnly= */ false);
    Path otherLayoutTrash =
        addContents(cachePath.getRelative("v2/_trash/" + uuid()), /* readOnly= */ false);
    Path otherLayoutLeases =
        addContents(cachePath.getRelative("v2/_leases"), /* readOnly= */ false);
    // A directory not named like a contents directory, in an entry directory.
    Path notContents =
        addContents(cachePath.getRelative(hash('c') + "/not-a-uuid"), /* readOnly= */ false);
    // A contents directory in a directory not named like an entry directory.
    Path notInEntry =
        addContents(cachePath.getRelative("not-a-hash/" + uuid()), /* readOnly= */ false);
    for (Path dir :
        new Path[] {
          orphan,
          otherLayoutEntry,
          otherLayoutEntry.getParentDirectory(),
          otherLayoutTrash,
          otherLayoutTrash.getParentDirectory(),
          otherLayoutLeases,
          notContents,
          notInEntry
        }) {
      // Old enough to be collected if it were an orphan.
      dir.setLastModifiedTimeNanos(1);
    }

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(orphan.exists()).isFalse();
    assertThat(otherLayoutEntry.exists()).isTrue();
    assertThat(otherLayoutTrash.exists()).isTrue();
    assertThat(otherLayoutLeases.exists()).isTrue();
    assertThat(notContents.exists()).isTrue();
    assertThat(notInEntry.exists()).isTrue();
    assertTrashIsEmpty(cachePath);
  }

  @Test
  public void gc_continuesPastDirectoriesItCannotMove() throws Exception {
    String stuckEntry = uuid();
    String stuckOrphan = uuid();
    Path cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // As for a directory owned by another user, which can't be made writable.
                String name = sourcePath.getBaseName();
                if (name.equals(stuckEntry) || name.equals(stuckOrphan)) {
                  throw new IOException(sourcePath + " (Permission denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    Path stuck =
        addContents(cachePath.getRelative(hash('a') + "/" + stuckEntry), /* readOnly= */ false);
    Path stuckInputs = cachePath.getRelative(hash('a') + "/" + stuckEntry + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(stuckInputs, "stuck");
    stuckInputs.setLastModifiedTimeNanos(1);
    Path stuck2 =
        addContents(cachePath.getRelative(hash('b') + "/" + stuckOrphan), /* readOnly= */ false);
    stuck2.setLastModifiedTimeNanos(1);
    Path orphan =
        addContents(cachePath.getRelative(hash('c') + "/" + uuid()), /* readOnly= */ false);
    orphan.setLastModifiedTimeNanos(1);
    String oldName = uuid();
    Path old = addContents(cachePath.getRelative(hash('d') + "/" + oldName), /* readOnly= */ false);
    Path recordedInputsFile = cachePath.getRelative(hash('d') + "/" + oldName + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(recordedInputsFile, "inputs");
    recordedInputsFile.setLastModifiedTimeNanos(1);

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(stuck.exists()).isTrue();
    assertThat(stuckInputs.exists()).isFalse();
    assertThat(stuck2.exists()).isTrue();
    assertThat(orphan.exists()).isFalse();
    assertThat(old.exists()).isFalse();
    assertTrashIsEmpty(cachePath);
  }

  private static Path newCachePath() throws IOException {
    return TestUtils.createUniqueTmpDir(new JavaIoFileSystem(DigestHashFunction.SHA256));
  }

  private static CandidateRepo candidate(
      LocalRepoContentsCache cache, String hashLabel, Path repoDir) {
    return cache.getCandidateRepos(hashOf(hashLabel)).stream()
        .filter(c -> c.contentsDir().equals(repoDir))
        .findFirst()
        .get();
  }

  private static void runGc(LocalRepoContentsCache cache) throws Exception {
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();
  }

  @Test
  public void gc_retriesADirectoryItCannotMoveAndWarnsOnce() throws Exception {
    checkRetriesADirectoryItCannotMoveAndWarnsOnce(LocalRepoContentsCacheTest::root);
  }

  @Test
  public void gc_retriesAnOldLayoutDirectoryItCannotMoveAndWarnsOnce() throws Exception {
    checkRetriesADirectoryItCannotMoveAndWarnsOnce(cachePath -> cachePath);
  }

  /**
   * Checks that an entry whose contents can't be moved is retried by the orphan pass of the same
   * run and logged as a warning only once, with the entries in the directory {@code entriesDir}
   * returns for the cache directory.
   */
  private static void checkRetriesADirectoryItCannotMoveAndWarnsOnce(
      Function<Path, Path> entriesDir) throws Exception {
    String stuckName = uuid();
    var renames = new AtomicInteger();
    Path cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (sourcePath.getBaseName().equals(stuckName)) {
                  renames.incrementAndGet();
                  throw new IOException(sourcePath + " (Device or resource busy)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    // Recently changed, as if making it writable for the move had just updated its ctime
    // (JavaIoFileSystem reports the mtime as the ctime).
    Path entryDir = entriesDir.apply(cachePath).getChild(hash('a'));
    Path stuck = addContents(entryDir.getChild(stuckName), /* readOnly= */ false);
    Path stuckInputs = entryDir.getChild(stuckName + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(stuckInputs, "stuck");
    stuckInputs.setLastModifiedTimeNanos(1);
    var warnings = new AtomicInteger();
    Logger logger = Logger.getLogger(LocalRepoContentsCache.class.getName());
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
              warnings.incrementAndGet();
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try {
      var cache = newCache(cachePath);
      cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

      // The orphan pass retried the directory in the same run despite its recent ctime.
      assertThat(stuckInputs.exists()).isFalse();
      assertThat(renames.get()).isEqualTo(2);

      cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

      assertThat(renames.get()).isEqualTo(3);
      assertThat(warnings.get()).isEqualTo(1);
      assertThat(stuck.exists()).isTrue();
    } finally {
      logger.removeHandler(handler);
    }
  }

  @Test
  public void gc_deletesTheTrashOfAnInterruptedGcFirst() throws Exception {
    Path cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                super.renameTo(sourcePath, targetPath);
                // As a new command does while garbage collection runs.
                Thread.currentThread().interrupt();
              }
            });
    Path trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    var cache = newCache(cachePath);
    addRepo(cachePath, "a", "repo");
    assertThrows(InterruptedException.class, () -> runGc(cache));
    assertThat(trash.getDirectoryEntries()).hasSize(1);
    Path trashedByFirstGc = trash.getDirectoryEntries().iterator().next();

    addRepo(cachePath, "b", "repo");
    assertThrows(InterruptedException.class, () -> runGc(cache));

    assertThat(trashedByFirstGc.exists()).isFalse();
  }

  @Test
  public void gc_releasesLockBetweenEntries() throws Exception {
    var tmp = TestUtils.createUniqueTmpDir(null).asFragment();
    var entriesRoot = tmp.getRelative(LocalRepoContentsCache.LAYOUT_DIR);
    var sharedLocksAcquired = new AtomicInteger();
    var fs =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<Dirent> readdir(PathFragment path, boolean followSymlinks)
              throws IOException {
            var entries = super.readdir(path, followSymlinks);
            if (!path.equals(entriesRoot)) {
              return entries;
            }
            return Collections2.transform(
                entries,
                entry -> {
                  if (entry.getType() == Dirent.Type.DIRECTORY
                      && !entry.getName().startsWith("_")) {
                    try (var lock =
                        FileSystemLock.tryGet(
                            getPath(entriesRoot).getRelative(LocalRepoContentsCache.LOCK_PATH),
                            LockMode.SHARED)) {
                      sharedLocksAcquired.incrementAndGet();
                    } catch (IOException e) {
                      throw new UncheckedIOException(e);
                    }
                  }
                  return entry;
                });
          }
        };
    var cachePath = fs.getPath(tmp);
    var first = addRepo(cachePath, "first", "repo");
    var second = addRepo(cachePath, "second", "repo");

    var cache = newCache(cachePath);
    cache.setGcLockHoldTime(Duration.ZERO);
    runGc(cache);

    assertThat(sharedLocksAcquired.get()).isEqualTo(2);
    assertThat(first.getParentDirectory().exists()).isFalse();
    assertThat(second.getParentDirectory().exists()).isFalse();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_readsTheLeasesOnceForTheHashesItHandlesWithinTheHoldTime() throws Exception {
    var leaseReads = new AtomicInteger();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                if (path.getBaseName().equals(LocalRepoContentsCache.LEASES_PATH)) {
                  leaseReads.incrementAndGet();
                }
                return super.getDirectoryEntries(path);
              }
            });
    var first = addRepo(cachePath, "first", "repo");
    var second = addRepo(cachePath, "second", "repo");
    var third = addRepo(cachePath, "third", "repo");
    var cache = newCache(cachePath);
    cache.setGcLockHoldTime(Duration.ofHours(1));

    runGc(cache);

    assertThat(leaseReads.get()).isEqualTo(1);
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isFalse();
    assertThat(third.exists()).isFalse();
  }

  @Test
  public void gc_keepsEntriesLeasedWhileItReleasedTheLock() throws Exception {
    var leaseReads = new AtomicInteger();
    var entriesFile = new AtomicReference<Path>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                // Garbage collection lists the leases first each time it takes the cache-wide
                // lock, so a lease changed here is one changed while the lock was released.
                if (path.getBaseName().equals(LocalRepoContentsCache.LEASES_PATH)
                    && leaseReads.incrementAndGet() == 2) {
                  FileSystemUtils.writeContentAsLatin1(
                      entriesFile.get(), id("first", "repo") + "\n" + id("second", "repo") + "\n");
                }
                return super.getDirectoryEntries(path);
              }
            });
    var first = addRepo(cachePath, "first", "repo");
    var second = addRepo(cachePath, "second", "repo");
    leases(cachePath).createDirectoryAndParents();
    entriesFile.set(leases(cachePath).getChild("other.entries"));
    FileSystemUtils.writeContentAsLatin1(entriesFile.get(), "");
    var cache = newCache(cachePath);
    cache.setGcLockHoldTime(Duration.ZERO);

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      runGc(cache);
    }

    // The entry handled while nothing was leased is collected, the other one is kept.
    assertThat(leaseReads.get()).isEqualTo(2);
    assertThat(ImmutableList.of(first.exists(), second.exists())).containsExactly(false, true);
  }

  @Test
  public void gc_ignoresIncompleteAndMalformedLeaseLines() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    leases(cachePath).createDirectoryAndParents();

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("other.entries"),
          "\ngarbage\n"
              + hashOf("first")
              + "/not-a-uuid\n"
              + id("first", "used")
              + "\n"
              + hashOf("first").substring(0, 10));
      runGc(newCache(cachePath));
    }

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
  }

  @Test
  public void useEntry_neverJoinsALineThatAFailedAppendLeftIncomplete() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    var entriesFile =
        leases(cachePath).getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(".entries"))
            .collect(onlyElement());
    // For example, the disk was full.
    try (var out = entriesFile.getOutputStream(/* append= */ true)) {
      out.write(hashOf("other").substring(0, 10).getBytes(UTF_8));
    }

    assertThat(cache.useEntry(candidate(cache, "first", used))).isTrue();

    assertThat(entriesIn(entriesFile)).contains(id("first", "used"));
    cache.endCommand();
  }

  @Test
  public void gc_collectsNoEntriesWhileALeaseCannotBeRead() throws Exception {
    // Windows has no file permissions of this kind.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    var unused = addRepo(cachePath, "first", "unused");
    var entriesFile = leases(cachePath).getChild("other.entries");
    leases(cachePath).createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(entriesFile, id("second", "used") + "\n");
    // For example, the lease of another user, who doesn't let others read their files.
    entriesFile.setReadable(false);
    assumeFalse("can read files without permission", entriesFile.isReadable());

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      runGc(newCache(cachePath));
    }

    assertThat(unused.exists()).isTrue();
    entriesFile.setReadable(true);
  }

  @Test
  public void gc_keepsEntriesLeasedByAnotherServer() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var other = addRepo(cachePath, "second", "other");
    var lockFile = leases(cachePath).getChild("other.lock");
    var entriesFile = leases(cachePath).getChild("other.entries");
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(lockFile)) {
      FileSystemUtils.writeContentAsLatin1(entriesFile, id("first", "used") + "\n");
      runGc(newCache(cachePath));
    }

    assertThat(used.exists()).isTrue();
    assertThat(used.getParentDirectory().getChild(uuidOf("used") + ".recorded_inputs").exists())
        .isTrue();
    assertThat(unused.exists()).isFalse();
    assertThat(other.exists()).isFalse();
    assertThat(lockFile.exists()).isTrue();
    assertThat(entriesFile.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_deletesLeasesOfDeadServers() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var lockFile = leases(cachePath).getChild("dead.lock");
    var entriesFile = leases(cachePath).getChild("dead.entries");
    leases(cachePath).createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(lockFile, "");
    FileSystemUtils.writeContentAsLatin1(entriesFile, id("first", "used") + "\n");

    runGc(newCache(cachePath));

    assertThat(used.exists()).isFalse();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void gc_keepsEntriesOfALeaseItCannotCheck() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var lockFile = leases(cachePath).getChild("other.lock");
    var entriesFile = leases(cachePath).getChild("other.entries");
    leases(cachePath).createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(lockFile, "");
    FileSystemUtils.writeContentAsLatin1(entriesFile, id("first", "used") + "\n");
    // As if another user's server created it, so this one can't open it for writing.
    lockFile.setWritable(false);
    assumeFalse(lockFile.isWritable());

    runGc(newCache(cachePath));

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
    assertThat(lockFile.exists()).isTrue();
    assertThat(entriesFile.exists()).isTrue();
  }

  @Test
  public void gc_deletesEntriesFilesWithoutALockFile() throws Exception {
    var cachePath = newCachePath();
    var listed = addRepo(cachePath, "first", "listed");
    var entriesFile = leases(cachePath).getChild("ended.entries");
    leases(cachePath).createDirectoryAndParents();
    // Left by a command that couldn't take the cache-wide lock when it ended.
    FileSystemUtils.writeContentAsLatin1(entriesFile, id("first", "listed") + "\n");

    runGc(newCache(cachePath));

    assertThat(listed.exists()).isFalse();
    assertThat(entriesFile.exists()).isFalse();
  }

  @Test
  public void gc_keepsEntriesOfTheRunningCommand() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", used))).isTrue();

    runGc(cache);

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();

    cache.endCommand();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    runGc(cache);

    assertThat(used.exists()).isFalse();
  }

  @Test
  public void startCommand_leasesEntriesLinkedInEarlierCommands() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    var candidate = candidate(cache, "first", used);
    assertThat(cache.useEntry(candidate)).isTrue();
    cache.recordHit("repo", candidate);
    cache.endCommand();

    cache.startCommand();
    var entriesFiles =
        leases(cachePath).getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(".entries"))
            .toList();
    assertThat(entriesFiles).hasSize(1);
    assertThat(entriesIn(entriesFiles.get(0))).containsExactly(id("first", "used"));
    runGc(cache);
    cache.endCommand();

    assertThat(used.exists()).isTrue();
  }

  @Test
  public void startCommand_leasesLinkedEntriesAfterThePathChangedAndBack() throws Exception {
    var cachePath = newCachePath();
    var otherPath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    var candidate = candidate(cache, "first", used);
    assertThat(cache.useEntry(candidate)).isTrue();
    cache.recordHit("repo", candidate);
    cache.endCommand();

    // As BazelRepositoryModule does when --repo_contents_cache is set: the default path first.
    cache.setPath(otherPath);
    cache.setPath(cachePath);
    cache.startCommand();

    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    cache.endCommand();
  }

  @Test
  public void startCommand_leasesLinkedEntriesInTheCacheOfAnEarlierPath() throws Exception {
    var cachePath = newCachePath();
    var otherPath = newCachePath();
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();

    // Without --experimental_check_external_repository_files, Skyframe keeps the repo as it is.
    cache.setPath(otherPath);
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    clock.advance(Duration.ofHours(4));
    cache.startCommand();

    assertThat(leasedEntries(otherPath)).isEmpty();
    assertThat(leasedEntries(cachePath)).containsExactly(id("hash", "repo"));
    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
    cache.endCommand();
    assertThat(leases(otherPath).getDirectoryEntries()).isEmpty();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();

    // The same if the cache is disabled.
    cache.setPath(null);
    cache.startCommand();
    assertThat(leasedEntries(cachePath)).containsExactly(id("hash", "repo"));
    cache.endCommand();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();

    // A cache that was deleted since isn't created again.
    cachePath.deleteTree();
    cache.startCommand();
    cache.endCommand();
    assertThat(cachePath.exists()).isFalse();
  }

  @Test
  public void useLinkedEntry_leasesAnEntryInAnotherCache() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var collected = addRepo(cachePath, "first", "collected");
    recordedInputs(collected).delete();
    var repoRoots = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var usedLink = repoRoots.getChild("used");
    usedLink.createSymbolicLink(used);
    var collectedLink = repoRoots.getChild("collected");
    collectedLink.createSymbolicLink(collected);

    // With --nofetch, a repo that an earlier command linked is used as it is.
    for (Path otherPath : Arrays.asList(newCachePath(), null)) {
      var cache = newCache(otherPath);
      cache.startCommand();

      assertThat(cache.useLinkedEntry("used", usedLink)).isEqualTo(LinkedEntry.USABLE);
      assertThat(cache.useLinkedEntry("collected", collectedLink))
          .isEqualTo(LinkedEntry.UNUSABLE);

      assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
      cache.endCommand();
      assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    }
  }

  @Test
  public void useLinkedEntry_usesAnEntryInAnotherCacheThatCannotBeLocked() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var collected = addRepo(cachePath, "first", "collected");
    recordedInputs(collected).delete();
    // As in a read-only cache, but this also fails for root and on Windows.
    root(cachePath).getChild(LocalRepoContentsCache.LOCK_PATH).createDirectory();
    var repoRoots = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var usedLink = repoRoots.getChild("used");
    usedLink.createSymbolicLink(used);
    var collectedLink = repoRoots.getChild("collected");
    collectedLink.createSymbolicLink(collected);

    // With --nofetch, the repo can't be fetched instead.
    for (Path otherPath : Arrays.asList(newCachePath(), null)) {
      var cache = newCache(otherPath);
      cache.startCommand();

      assertThat(cache.useLinkedEntry("used", usedLink)).isEqualTo(LinkedEntry.USABLE);
      assertThat(cache.useLinkedEntry("collected", collectedLink))
          .isEqualTo(LinkedEntry.UNUSABLE);

      cache.endCommand();
      // Nor does the entry fail a later command.
      cache.startCommand();
      cache.endCommand();
    }

    // In the current cache, an entry that can't be leased is a miss.
    assertThat(newCache(cachePath).useLinkedEntry("used", usedLink))
        .isEqualTo(LinkedEntry.UNUSABLE);
  }

  @Test
  public void startCommand_ignoresTheCacheOfAnEarlierPathThatBecameInaccessible() throws Exception {
    var accessible = new AtomicBoolean(true);
    var earlierPath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public boolean exists(PathFragment path, boolean followSymlinks) throws IOException {
                if (!accessible.get()) {
                  throw new IOException(path + " (Permission denied)");
                }
                return super.exists(path, followSymlinks);
              }
            });
    var used = addRepo(earlierPath, "first", "used");
    var cache = newCache(earlierPath);
    cache.startCommand();
    var candidate = candidate(cache, "first", used);
    assertThat(cache.useEntry(candidate)).isTrue();
    cache.recordHit("used", candidate);
    cache.endCommand();

    accessible.set(false);
    cache.setPath(null);
    cache.startCommand();
    cache.endCommand();
  }

  @Test
  public void startCommand_doesNotLeaseAnEntryARepoNoLongerLinks() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    var candidate = candidate(cache, "first", used);
    assertThat(cache.useEntry(candidate)).isTrue();
    cache.recordHit("repo", candidate);
    cache.endCommand();
    // As RepositoryFetchFunction does before it sets up the repo again, for example by fetching it
    // without the cache.
    cache.forgetLink("repo");

    cache.startCommand();

    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
  }

  @Test
  public void useEntry_failsForAnEntryThatWasCollected() throws Exception {
    var cachePath = newCachePath();
    addRepo(cachePath, "first", "repo");
    var cache = newCache(cachePath);
    var candidate = cache.getCandidateRepos(hashOf("first")).get(0);

    runGc(cache);
    cache.startCommand();

    assertThat(cache.useEntry(candidate)).isFalse();
    cache.endCommand();
  }

  @Test
  public void useLinkedEntry_leasesTheEntryARepoLinks() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(used);
    var cache = newCache(cachePath);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    runGc(cache);

    assertThat(used.exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void useLinkedEntryAndStartCommand_markTheEntryAsUsedAtMostOnceAnHour() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var inputs = used.replaceName(uuidOf("used") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(used);
    // Not 1: NTFS stores timestamps in 100ns ticks, so 1ns would read back as 0.
    long oldMtimeNanos = Duration.ofSeconds(1).toNanos();
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);

    assertThat(inputs.getLastModifiedTimeNanos()).isGreaterThan(oldMtimeNanos);

    inputs.setLastModifiedTimeNanos(oldMtimeNanos);
    clock.advance(Duration.ofMinutes(59));
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();
    cache.startCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isEqualTo(oldMtimeNanos);

    cache.endCommand();
    clock.advance(Duration.ofMinutes(2));
    // Skyframe may reuse the repo without looking it up again.
    cache.startCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isGreaterThan(oldMtimeNanos);
    cache.endCommand();
  }

  @Test
  public void endCommand_marksLinkedEntriesAsUsedAfterALongCommand() throws Exception {
    var cachePath = newCachePath();
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    clock.advance(Duration.ofHours(3));

    cache.endCommand();

    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
  }

  @Test
  public void startCommand_marksLinkedEntriesAsUsedAfterTheMachineWasSuspended() throws Exception {
    var cachePath = newCachePath();
    var currentTimeMillis = new AtomicLong();
    var cache =
        new LocalRepoContentsCache(
            new Clock() {
              @Override
              public long currentTimeMillis() {
                return currentTimeMillis.get();
              }

              @Override
              public long nanoTime() {
                return 0;
              }
            });
    cache.setPath(cachePath);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    currentTimeMillis.set(Duration.ofHours(3).toMillis());

    cache.startCommand();

    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
    cache.endCommand();
  }

  /** Returns the entries listed in the lease of the running command. */
  private static ImmutableList<String> leasedEntries(Path cachePath) throws IOException {
    var entriesFiles =
        leases(cachePath).getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(".entries"))
            .toList();
    assertThat(entriesFiles).hasSize(1);
    return entriesIn(entriesFiles.get(0));
  }

  @Test
  public void useLinkedEntry_rejectsOldLayoutEntries() throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, "old", Path.NOW_SENTINEL_TIME);
    var outputBase = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var oldLink = outputBase.getChild("old");
    oldLink.createSymbolicLink(old);
    var notInCache = outputBase.getChild("elsewhere");
    notInCache.createSymbolicLink(outputBase.getChild("dir"));
    var fetched = outputBase.getChild("fetched");
    fetched.createDirectory();
    var cache = newCache(cachePath);
    cache.startCommand();

    // An older Bazel's garbage collection only spares the entry while its own lock is held, which
    // this server doesn't hold, so the repo must be fetched again.
    assertThat(cache.useLinkedEntry("old", oldLink)).isEqualTo(LinkedEntry.OLD_LAYOUT);
    assertThat(cache.useLinkedEntry("elsewhere", notInCache)).isEqualTo(LinkedEntry.USABLE);
    assertThat(cache.useLinkedEntry("fetched", fetched)).isEqualTo(LinkedEntry.USABLE);

    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
    // Nor does a later command lease it.
    cache.startCommand();
    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
  }

  @Test
  public void useLinkedEntry_rejectsAnEntryThatWasCollected() throws Exception {
    var cachePath = newCachePath();
    var collected = addRepo(cachePath, "first", "collected");
    var stuck = addRepo(cachePath, "first", "stuck");
    var repoRoots = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    repoRoots.getChild("collected").createSymbolicLink(collected);
    repoRoots.getChild("stuck").createSymbolicLink(stuck);
    var cache = newCache(cachePath);
    runGc(cache);
    // As if garbage collection deleted the recorded inputs file but couldn't move the contents.
    stuck.createDirectoryAndParents();
    cache.startCommand();

    assertThat(cache.useLinkedEntry("collected", repoRoots.getChild("collected")))
        .isEqualTo(LinkedEntry.UNUSABLE);
    assertThat(cache.useLinkedEntry("stuck", repoRoots.getChild("stuck")))
        .isEqualTo(LinkedEntry.UNUSABLE);

    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
  }

  @Test
  public void gc_keepsTheLeaseOfTheRunningCommandLocked() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", used))).isTrue();
    var lockFile =
        leases(cachePath).getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(".lock"))
            .findFirst()
            .get();

    runGc(cache);

    // Garbage collection must not try to lock the lease of its own server: on POSIX, closing the
    // lock file afterwards would release the lock, and another server would then collect the
    // entries of the running command.
    assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(lockFile).close());
    assertThat(used.exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void moveToCache_leasesTheNewEntry() throws Exception {
    var cachePath = newCachePath();
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.createDirectory();
    FileSystemUtils.writeContentAsLatin1(repoRoot.getChild("BUILD"), "");
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.startCommand();

    var entry = cache.moveToCache("repo", repoRoot, marker, hashOf("first"));
    entry.recordedInputsFile().setLastModifiedTimeNanos(1);
    runGc(cache);

    assertThat(entry.contentsDir().exists()).isTrue();
    assertThat(repoRoot.resolveSymbolicLinks()).isEqualTo(entry.contentsDir());
    cache.endCommand();
  }

  @Test
  public void gc_keepsMarkersStagedByRunningCommands() throws Exception {
    var cachePath = newCachePath();
    var trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    var collected = trash.getChild("gc-collected");
    collected.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(collected.getChild("file"), "old repo contents");
    var abandonedMarker = trash.getChild("abandoned");
    FileSystemUtils.writeContentAsLatin1(abandonedMarker, "abandoned marker");
    abandonedMarker.setLastModifiedTimeNanos(1);
    var liveMarker = trash.getChild("live");
    FileSystemUtils.writeContentAsLatin1(liveMarker, "live marker");

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(collected.exists()).isFalse();
    assertThat(abandonedMarker.exists()).isFalse();
    assertThat(liveMarker.exists()).isTrue();
  }

  @Test
  public void gc_keepsMarkerStagedWhileDeletingTheTrash() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    var collected = trash.getChild("gc-collected");
    collected.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(collected.getChild("file"), "old repo contents");
    var abandonedMarker = trash.getChild("abandoned");
    FileSystemUtils.writeContentAsLatin1(abandonedMarker, "abandoned marker");
    abandonedMarker.setLastModifiedTimeNanos(1);
    var liveMarker = trash.getChild("live");
    var markerStaged = new AtomicBoolean();
    doAnswer(
            invocation -> {
              PathFragment dir = invocation.getArgument(0);
              if (dir.startsWith(trash.asFragment()) && markerStaged.compareAndSet(false, true)) {
                // Simulate another server staging a marker in moveToCache as deletion starts.
                // Acquiring the shared lock also checks that GC has released the exclusive lock.
                try (var lock =
                    FileSystemLock.tryGet(
                        root(cachePath).getChild(LocalRepoContentsCache.LOCK_PATH),
                        LockMode.SHARED)) {
                  FileSystemUtils.writeContentAsLatin1(liveMarker, "live marker");
                }
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .deleteTree(any());

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(markerStaged.get()).isTrue();
    assertThat(collected.exists()).isFalse();
    assertThat(abandonedMarker.exists()).isFalse();
    assertThat(FileSystemUtils.readContent(liveMarker, ISO_8859_1)).isEqualTo("live marker");
  }

  @Test
  public void gc_toleratesEntriesDeletedByAnotherGc() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var vanishing = addRepo(cachePath, "first", "vanishing");
    var renamedAway = addRepo(cachePath, "first", "renamed");
    var ordinary = addRepo(cachePath, "second", "ordinary");
    var vanishingInputs =
        vanishing
            .getParentDirectory()
            .getChild(uuidOf("vanishing") + ".recorded_inputs")
            .asFragment();
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(vanishingInputs)) {
                throw new FileNotFoundException("deleted by another GC");
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getLastModifiedTimeNanos(any(), anyBoolean());
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(renamedAway.asFragment())) {
                throw new FileNotFoundException("deleted by another GC");
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .renameTo(any(), any());

    runGc(newCache(cachePath));

    assertThat(ordinary.exists()).isFalse();
  }

  /** An entry of a Bazel without {@link LocalRepoContentsCache#LAYOUT_DIR}, next to the layout. */
  private static Path addOldLayoutEntry(Path cachePath, String name, long mtimeNanos)
      throws IOException {
    var repo = cachePath.getRelative("first/" + name);
    repo.createDirectoryAndParents();
    var inputs = cachePath.getRelative("first/" + name + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(inputs, "inputs " + name);
    inputs.setLastModifiedTimeNanos(mtimeNanos);
    return repo;
  }

  @Test
  public void gc_collectsOldLayoutEntriesByAge() throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, "old", 1);
    var recent = addOldLayoutEntry(cachePath, "recent", Path.NOW_SENTINEL_TIME);
    var oldTrash = cachePath.getRelative(LocalRepoContentsCache.TRASH_PATH);
    oldTrash.getRelative("leftover").createDirectoryAndParents();

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(old.exists()).isFalse();
    assertThat(old.getParentDirectory().getRelative("old.recorded_inputs").exists()).isFalse();
    assertThat(recent.exists()).isTrue();
    assertThat(oldTrash.getDirectoryEntries()).isEmpty();
  }

  @Test
  public void gc_leavesOldLayoutEntriesWhileAnOldServerRunsACommand() throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, "old", 1);

    try (var command =
        ExternalFileSystemLock.getShared(cachePath.getRelative(LocalRepoContentsCache.LOCK_PATH))) {
      newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();
    }

    assertThat(old.exists()).isTrue();
    assertThat(old.getParentDirectory().getRelative("old.recorded_inputs").exists()).isTrue();
  }

  @Test
  public void gc_keepsOldLayoutEntriesWithoutMaxAge() throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, "old", 1);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(old.exists()).isTrue();
  }

  @Test
  public void gc_leavesNoOldLockInANewCache() throws Exception {
    var cachePath = newCachePath();
    addRepo(cachePath, "first", "repo");

    runGc(newCache(cachePath));

    assertThat(cachePath.getChild(LocalRepoContentsCache.LOCK_PATH).exists()).isFalse();
  }

  /**
   * The layout directory of the entry lock protocol, which released Bazel builds use next to this
   * layout: a server holds a shared lock on {@code <UUID>.lock} next to each entry it uses, and
   * garbage collection deletes the entries whose lock it can take exclusively.
   */
  private static final String ENTRY_LOCK_LAYOUT_DIR = "v2";

  private static Path entryLock(Path contentsDir) {
    return contentsDir.replaceName(contentsDir.getBaseName() + ".lock");
  }

  private static Path recordedInputs(Path contentsDir) {
    return contentsDir.replaceName(
        contentsDir.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
  }

  /** Adds an old entry of the entry lock protocol. */
  private static Path addEntryLockLayoutEntry(Path cachePath, String name) throws IOException {
    var repo =
        cachePath.getRelative(ENTRY_LOCK_LAYOUT_DIR + "/" + hashOf("other") + "/" + uuidOf(name));
    repo.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(recordedInputs(repo), "inputs " + name);
    recordedInputs(repo).setLastModifiedTimeNanos(1);
    FileSystemUtils.writeContentAsLatin1(entryLock(repo), "");
    return repo;
  }

  /** Collects garbage as the entry lock protocol does, for entries older than its max age. */
  private static void collectAsTheEntryLockProtocol(Path cachePath) throws IOException {
    Path layout = cachePath.getChild(ENTRY_LOCK_LAYOUT_DIR);
    for (Path entryDir : layout.getDirectoryEntries()) {
      if (!entryDir.isDirectory() || entryDir.getBaseName().startsWith("_")) {
        continue;
      }
      for (Path file : entryDir.getDirectoryEntries()) {
        String name = file.getBaseName();
        if (!name.endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)) {
          continue;
        }
        Path contentsDir =
            file.replaceName(
                name.substring(
                    0, name.length() - LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX.length()));
        try (var lock = FileSystemLock.tryGet(entryLock(contentsDir), LockMode.EXCLUSIVE)) {
          file.delete();
          contentsDir.deleteTree();
        } catch (FileSystemLock.LockAlreadyHeldException e) {
          // A server uses the entry.
        }
      }
    }
  }

  @Test
  public void gc_sharesTheCachePathWithTheEntryLockProtocol() throws Exception {
    var cachePath = newCachePath();
    var theirs = addEntryLockLayoutEntry(cachePath, "theirs");
    var ours = addRepo(cachePath, "first", "ours");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", ours))).isTrue();

    // While a command of each protocol uses its entry, each protocol collects garbage.
    try (var theirCommand = ExternalFileSystemLock.getShared(entryLock(theirs))) {
      runGc(cache);
      collectAsTheEntryLockProtocol(cachePath);
    }

    assertThat(theirs.exists()).isTrue();
    assertThat(recordedInputs(theirs).exists()).isTrue();
    assertThat(ours.exists()).isTrue();
    assertThat(recordedInputs(ours).exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void endCommand_toleratesLeaseFilesThatCannotBeDeleted() throws Exception {
    var failDeletes = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public boolean delete(PathFragment path) throws IOException {
                // As on Windows while another process reads the file.
                if (failDeletes.get()
                    && path.getParentDirectory()
                        .getBaseName()
                        .equals(LocalRepoContentsCache.LEASES_PATH)) {
                  throw new IOException(path + " (Access is denied)");
                }
                return super.delete(path);
              }
            });
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", used))).isTrue();

    cache.endCommand();
    failDeletes.set(false);

    // The lease is left behind, but released, so garbage collection deletes it and the entry.
    assertThat(leases(cachePath).getDirectoryEntries()).hasSize(2);
    runGc(newCache(cachePath));
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    assertThat(used.exists()).isFalse();
  }

  private static Path addLeftover(Path cachePath, String hashLabel, String name, long mtimeNanos)
      throws IOException {
    var contents = root(cachePath).getRelative(hashOf(hashLabel)).getRelative(name);
    contents.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(contents.getChild("data"), "data");
    contents.setLastModifiedTimeNanos(mtimeNanos);
    return contents;
  }

  @Test
  public void gc_collectsOldUnleasedContentsWithoutRecordedInputs() throws Exception {
    var cachePath = newCachePath();
    var leftover = addLeftover(cachePath, "first", UUID.randomUUID().toString(), 1);
    // Too recent to be sure that no server is still moving it into the cache.
    var recent =
        addLeftover(cachePath, "first", UUID.randomUUID().toString(), Path.NOW_SENTINEL_TIME);
    // Not a directory the cache creates.
    var foreign = addLeftover(cachePath, "first", "foreign", 1);
    String leasedName = UUID.randomUUID().toString();
    var leased = addLeftover(cachePath, "first", leasedName, 1);
    leases(cachePath).createDirectoryAndParents();

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("other.entries"), hashOf("first") + "/" + leasedName + "\n");
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();
    }

    assertThat(leftover.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
    assertThat(foreign.exists()).isTrue();
    assertThat(leased.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_deletesEmptyEntryDirectoriesWithoutLeasedEntries() throws Exception {
    var cachePath = newCachePath();
    var empty = root(cachePath).getChild(hashOf("empty"));
    empty.createDirectoryAndParents();
    var leased = root(cachePath).getChild(hashOf("leased"));
    leased.createDirectoryAndParents();
    var used = addRepo(cachePath, "used", "repo");
    used.getParentDirectory()
        .getChild(used.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTimeNanos(Path.NOW_SENTINEL_TIME);
    leases(cachePath).createDirectoryAndParents();

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      // A command that is about to move a repo into the cache.
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("other.entries"),
          hashOf("leased") + "/" + UUID.randomUUID() + "\n");
      newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();
    }

    assertThat(empty.exists()).isFalse();
    assertThat(leased.exists()).isTrue();
    assertThat(used.exists()).isTrue();
  }

  @Test
  public void moveToCache_leavesNoContentsWithoutRecordedInputs() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (targetPath
                    .getBaseName()
                    .endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)) {
                  throw new IOException(targetPath + " (Too many open files)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.createDirectory();
    FileSystemUtils.writeContentAsLatin1(repoRoot.getChild("BUILD"), "");
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.startCommand();

    assertThrows(
        IOException.class, () -> cache.moveToCache("repo", repoRoot, marker, hashOf("first")));
    cache.endCommand();

    assertThat(root(cachePath).getChild(hashOf("first")).getDirectoryEntries()).isEmpty();
    assertThat(marker.exists()).isFalse();
  }

  @Test
  public void gc_deletesLayoutEntryWithReadOnlyContents() throws Exception {
    // Windows has no read-only directories.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    var repo = addContents(addRepo(cachePath, "first", "repo"), /* readOnly= */ true);

    runGc(newCache(cachePath));

    assertThat(repo.exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_continuesPastAnEntryItCannotMove() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // As for a directory owned by another user, which can't be made writable.
                if (sourcePath.getBaseName().equals(uuidOf("stuck"))) {
                  throw new IOException(sourcePath + " (Permission denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var stuck = addRepo(cachePath, "first", "stuck");
    var other = addRepo(cachePath, "first", "other");
    var next = addRepo(cachePath, "second", "next");

    runGc(newCache(cachePath));

    assertThat(stuck.exists()).isTrue();
    assertThat(other.exists()).isFalse();
    assertThat(next.exists()).isFalse();
  }

  private static Path addSizedRepo(Path cachePath, String hashLabel, int size, long mtimeNanos)
      throws IOException {
    var repo = addRepo(cachePath, hashLabel, "repo");
    FileSystemUtils.writeContent(repo.getRelative("data"), new byte[size]);
    repo.getParentDirectory()
        .getRelative(repo.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTimeNanos(mtimeNanos);
    return repo;
  }

  @Test
  public void gc_maxSizeDeletesLeastRecentlyUsedFirst() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeReadsTheLeasesOnceForTheEntriesItDeletesWithinTheHoldTime()
      throws Exception {
    var leaseReads = new AtomicInteger();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                if (path.getBaseName().equals(LocalRepoContentsCache.LEASES_PATH)) {
                  leaseReads.incrementAndGet();
                }
                return super.getDirectoryEntries(path);
              }
            });
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    var cache = new LocalRepoContentsCache(new ManualClock());
    cache.setPath(cachePath);
    cache.setGcLockHoldTime(Duration.ofHours(1));

    cache.createGcIdleTask(Duration.ZERO, 1, Duration.ZERO).run();

    // Once when collecting by age, once when collecting by size.
    assertThat(leaseReads.get()).isEqualTo(2);
    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isFalse();
  }

  @Test
  public void gc_maxSizeKeepsLeasedEntriesAndDeletesTheNextOnes() throws Exception {
    var cachePath = newCachePath();
    var oldestLeased = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();
    }

    assertThat(oldestLeased.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeZeroDoesNotLimitTheCache() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeToleratesAnEntryDeletedWhileMeasuring() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var vanishing = addSizedRepo(cachePath, "a", 1000, 100);
    var kept = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(vanishing.asFragment())) {
                throw new FileNotFoundException("deleted by another GC");
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getDirectoryEntries(any());

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    assertThat(kept.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  private static Path sizeFile(Path repo) {
    return repo.replaceName(repo.getBaseName() + LocalRepoContentsCache.SIZE_SUFFIX);
  }

  private static Path loadedFile(Path repo) {
    return repo.replaceName(repo.getBaseName() + ".loaded");
  }

  @Test
  public void gc_maxSizeMeasuresEntriesOnceAndThenUsesTheStoredSize() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var newest = addSizedRepo(cachePath, "b", 1000, 200);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(FileSystemUtils.readContent(sizeFile(oldest), ISO_8859_1)).isEqualTo("1000");
    assertThat(FileSystemUtils.readContent(sizeFile(newest), ISO_8859_1)).isEqualTo("1000");

    // The entries are not measured again.
    FileSystemUtils.writeContentAsLatin1(sizeFile(newest), "2000");
    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(sizeFile(oldest).exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void moveToCache_storesTheSize() throws Exception {
    var cachePath = newCachePath();
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.getChild("sub").createDirectoryAndParents();
    FileSystemUtils.writeContent(repoRoot.getChild("BUILD"), new byte[100]);
    FileSystemUtils.writeContent(repoRoot.getRelative("sub/file"), new byte[23]);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.setMeasureNewEntries(true);
    cache.startCommand();

    var entry = cache.moveToCache("repo", repoRoot, marker, hashOf("first"));
    cache.endCommand();

    assertThat(FileSystemUtils.readContent(sizeFile(entry.contentsDir()), ISO_8859_1))
        .isEqualTo("123");
  }

  @Test
  public void moveToCache_doesNotMeasureWithoutASizeLimit() throws Exception {
    var cachePath = newCachePath();
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoRoot.getChild("BUILD"), new byte[100]);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.startCommand();

    var entry = cache.moveToCache("repo", repoRoot, marker, hashOf("first"));
    cache.endCommand();

    assertThat(sizeFile(entry.contentsDir()).exists()).isFalse();
  }

  @Test
  public void gc_maxSizeLeavesNoSizeFileForAnEntryDeletedWhileMeasuring() throws Exception {
    var deleted = new AtomicReference<Path>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                Path repo = deleted.get();
                if (repo != null && path.equals(repo.asFragment())) {
                  // As another garbage collection does, which deletes the recorded inputs file
                  // first.
                  delete(
                      repo.replaceName(
                              uuidOf("repo") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                          .asFragment());
                }
                return super.getDirectoryEntries(path);
              }
            });
    deleted.set(addSizedRepo(cachePath, "a", 1000, 100));
    var kept = addSizedRepo(cachePath, "b", 1000, 200);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1_000_000, Duration.ZERO).run();

    assertThat(sizeFile(deleted.get()).exists()).isFalse();
    assertThat(FileSystemUtils.readContent(sizeFile(kept), ISO_8859_1)).isEqualTo("1000");
    // Nor a staged one.
    Path trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    assertThat(!trash.exists() || trash.getDirectoryEntries().isEmpty()).isTrue();
  }

  /**
   * Returns a file system that runs {@code action} once, the first time garbage collection reads
   * the leases after it has measured all {@code count} entries, which is just before it decides
   * whether to delete the least recently used one.
   */
  private static JavaIoFileSystem runAfterMeasuring(int count, Runnable action) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      private boolean done;

      @Override
      public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
        if (!done && path.getBaseName().equals(LocalRepoContentsCache.LEASES_PATH)) {
          var sizeFiles = new ArrayList<String>();
          for (String hash : super.getDirectoryEntries(path.getParentDirectory())) {
            var entryDir = path.getParentDirectory().getChild(hash);
            if (!hash.startsWith("_") && isDirectory(entryDir, /* followSymlinks= */ false)) {
              for (String name : super.getDirectoryEntries(entryDir)) {
                if (name.endsWith(LocalRepoContentsCache.SIZE_SUFFIX)) {
                  sizeFiles.add(name);
                }
              }
            }
          }
          if (sizeFiles.size() == count) {
            done = true;
            action.run();
          }
        }
        return super.getDirectoryEntries(path);
      }
    };
  }

  @Test
  public void gc_maxSizeCountsAnEntryAnotherGcDeletedAsGone() throws Exception {
    var oldest = new AtomicReference<Path>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            runAfterMeasuring(
                3,
                () -> {
                  try {
                    // As another garbage collection does.
                    oldest
                        .get()
                        .replaceName(uuidOf("repo") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                        .delete();
                    oldest.get().deleteTree();
                  } catch (IOException e) {
                    throw new UncheckedIOException(e);
                  }
                }));
    oldest.set(addSizedRepo(cachePath, "a", 1000, 100));
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldest.get().exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeKeepsAnEntryUsedSinceItWasMeasured() throws Exception {
    var oldest = new AtomicReference<Path>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            runAfterMeasuring(
                3,
                () -> {
                  try {
                    // As a command that uses the entry does.
                    oldest
                        .get()
                        .replaceName(uuidOf("repo") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                        .setLastModifiedTimeNanos(Path.NOW_SENTINEL_TIME);
                  } catch (IOException e) {
                    throw new UncheckedIOException(e);
                  }
                }));
    oldest.set(addSizedRepo(cachePath, "a", 1000, 100));
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldest.get().exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  /** Runs the free space check with 500 bytes free, which don't change as entries are deleted. */
  private static void freeSpace(Path cachePath, long minFreeSpace) throws Exception {
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.createFreeSpaceIdleTask(minFreeSpace).run();
  }

  @Test
  public void freeSpace_deletesLeastRecentlyUsedUntilEnoughIsFree() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    freeSpace(cachePath, 2000);

    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void freeSpace_keepsEntriesWhileEnoughIsFree() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    freeSpace(cachePath, 500);

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_keepsLeasedEntriesAndDeletesTheNextOnes() throws Exception {
    var cachePath = newCachePath();
    var oldestLeased = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      freeSpace(cachePath, 1000);
    }

    assertThat(oldestLeased.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void freeSpace_deletesTheTrashBeforeAnyEntry() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var trashed =
        root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getChild("gc-interrupted");
    addContents(trashed, /* readOnly= */ false);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> trashed.exists() ? 0 : 1000);

    cache.createFreeSpaceIdleTask(1000).run();

    assertThat(trashed.exists()).isFalse();
    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_freesTheSpaceOfEachEntryBeforeTheNext() throws Exception {
    var trashedEntries = new ArrayList<PathFragment>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                super.renameTo(sourcePath, targetPath);
                if (sourcePath.getBaseName().equals(uuidOf("repo"))) {
                  trashedEntries.add(targetPath);
                  if (trashedEntries.size() == 2) {
                    // As a new command does.
                    Thread.currentThread().interrupt();
                  }
                }
              }
            });
    addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);

    assertThrows(InterruptedException.class, () -> freeSpace(cachePath, 2500));

    assertThat(trashedEntries).hasSize(2);
    assertThat(cachePath.getFileSystem().getPath(trashedEntries.get(0)).exists()).isFalse();
  }

  @Test
  public void freeSpace_keepsRecentlyUsedEntriesEvenIfTooLittleIsFree() throws Exception {
    var cachePath = newCachePath();
    long now = System.currentTimeMillis() * 1_000_000;
    var old = addSizedRepo(cachePath, "a", 1000, now - Duration.ofHours(4).toNanos());
    var recent = addSizedRepo(cachePath, "b", 1000, now - Duration.ofHours(1).toNanos());

    freeSpace(cachePath, 1_000_000);

    assertThat(old.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
  }

  /** Makes the files that record the use of an entry older. */
  private static void letTimePass(CandidateRepo entry, Duration duration) throws IOException {
    for (Path file :
        new Path[] {
          entry.recordedInputsFile(), loadedFile(entry.contentsDir()), queryOnlyFile(entry)
        }) {
      if (file.exists()) {
        file.setLastModifiedTimeNanos(file.getLastModifiedTimeNanos() - duration.toNanos());
      }
    }
  }

  @Test
  public void freeSpace_keepsAnEntryForTwoHoursAfterTheLastCommandThatUsedIt() throws Exception {
    var cachePath = newCachePath();
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    // The longest command that doesn't mark the entry as used again when it ends.
    clock.advance(Duration.ofMinutes(59));
    letTimePass(entry, Duration.ofMinutes(59));
    cache.endCommand();

    letTimePass(entry, Duration.ofMinutes(119));
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isTrue();

    letTimePass(entry, Duration.ofHours(1));
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void freeSpace_keepsAnEntryForTwoHoursAfterTheLastQueryThatUsedIt() throws Exception {
    var cachePath = newCachePath();
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();

    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isTrue();
    // The check stopped before the entry, so it didn't measure it or take the lock for it.
    assertThat(sizeFile(entry.contentsDir()).exists()).isFalse();

    // Skyframe may reuse the repo without looking it up again.
    Path loadedFile = loadedFile(entry.contentsDir());
    long fourHoursNanos = Duration.ofHours(4).toNanos();
    loadedFile.setLastModifiedTimeNanos(loadedFile.getLastModifiedTimeNanos() - fourHoursNanos);
    clock.advance(Duration.ofHours(4));
    cache.startCommand();
    cache.endCommand();
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isTrue();
    // The limits on the age and the size don't count a query as a use.
    assertThat(recordedInputsMtime(entry)).isEqualTo(OLD_MTIME_NANOS);

    loadedFile.setLastModifiedTimeNanos(loadedFile.getLastModifiedTimeNanos() - fourHoursNanos);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().getParentDirectory().exists()).isFalse();
  }

  @Test
  public void freeSpace_ordersEntriesByTheirLastUseInAnyCommand() throws Exception {
    var cachePath = newCachePath();
    long now = System.currentTimeMillis() * 1_000_000;
    var queried = addSizedRepo(cachePath, "a", 1000, now - Duration.ofDays(10).toNanos());
    FileSystemUtils.createEmptyFile(loadedFile(queried));
    loadedFile(queried).setLastModifiedTimeNanos(now - Duration.ofHours(4).toNanos());
    var built = addSizedRepo(cachePath, "b", 1000, now - Duration.ofDays(5).toNanos());

    freeSpace(cachePath, 1000);

    assertThat(queried.exists()).isTrue();
    assertThat(built.exists()).isFalse();

    // The limit on the size only counts commands that analyze.
    var builtLater = addSizedRepo(cachePath, "c", 1000, now - Duration.ofDays(5).toNanos());
    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1000, Duration.ZERO).run();

    assertThat(queried.exists()).isFalse();
    assertThat(builtLater.exists()).isTrue();
  }

  @Test
  public void freeSpace_keepsAnEntryAQueryUsedSinceItWasListed() throws Exception {
    var repo = new AtomicReference<Path>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            runAfterMeasuring(
                1,
                () -> {
                  try {
                    FileSystemUtils.touchFile(loadedFile(repo.get()));
                  } catch (IOException e) {
                    throw new UncheckedIOException(e);
                  }
                }));
    repo.set(addSizedRepo(cachePath, "a", 1000, 100));

    freeSpace(cachePath, 1000);

    assertThat(loadedFile(repo.get()).exists()).isTrue();
    assertThat(repo.get().exists()).isTrue();
  }

  /**
   * Returns a file system on which the last use of an entry can't be recorded while {@code
   * failing}.
   */
  private static JavaIoFileSystem fileSystemFailingToRecordUse(AtomicBoolean failing) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public OutputStream getOutputStream(PathFragment path, boolean append, boolean internal)
          throws IOException {
        if (failing.get() && path.getBaseName().endsWith(".loaded")) {
          throw new IOException(path + " (No space left on device)");
        }
        return super.getOutputStream(path, append, internal);
      }

      @Override
      public void setLastModifiedTimeNanos(PathFragment path, long newTime) throws IOException {
        if (failing.get()
            && newTime == Path.NOW_SENTINEL_TIME
            && (path.getBaseName().endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                || path.getBaseName().endsWith(".loaded"))) {
          throw new IOException(path + " (No space left on device)");
        }
        super.setLastModifiedTimeNanos(path, newTime);
      }
    };
  }

  @Test
  public void startCommand_recordsAQueryAgainAfterThatFailed() throws Exception {
    var failing = new AtomicBoolean(true);
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemFailingToRecordUse(failing));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();
    Path loadedFile = loadedFile(entry.contentsDir());
    assertThat(loadedFile.exists()).isFalse();
    // The entry looks old, but this server knows better.
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isTrue();

    failing.set(false);
    cache.startCommand();

    assertThat(loadedFile.exists()).isTrue();
    cache.endCommand();
    // From now on the recorded use counts again.
    loadedFile.setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void startCommand_refreshesAnEntryAgainAfterThatFailed() throws Exception {
    var failing = new AtomicBoolean(true);
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemFailingToRecordUse(failing));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();
    assertThat(recordedInputsMtime(entry)).isEqualTo(OLD_MTIME_NANOS);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isTrue();

    failing.set(false);
    cache.startCommand();

    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
    cache.endCommand();
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void freeSpace_skipsAHashDirectoryItCannotRead() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                if (path.getBaseName().equals(hashOf("unreadable"))) {
                  throw new IOException(path + " (Permission denied)");
                }
                return super.getDirectoryEntries(path);
              }
            });
    var unreadable = addSizedRepo(cachePath, "unreadable", 1000, 100);
    var readable = addSizedRepo(cachePath, "readable", 1000, 200);

    freeSpace(cachePath, 1000);

    assertThat(unreadable.exists()).isTrue();
    assertThat(readable.exists()).isFalse();
  }

  /** Returns a file system on which the contents directory of {@link #addSizedRepo} is stuck. */
  private static JavaIoFileSystem fileSystemWithStuckRepo(String hashLabel) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
        // As on Windows while a process has a file in the directory open.
        if (sourcePath.endsWith(PathFragment.create(id(hashLabel, "repo")))) {
          throw new IOException(sourcePath + " (Permission denied)");
        }
        super.renameTo(sourcePath, targetPath);
      }
    };
  }

  private static void assertUsable(Path cachePath, String hashLabel, Path repo) throws Exception {
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, hashLabel, repo))).isTrue();
    cache.endCommand();
    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_keepsAnEntryItCannotMoveAndDeletesTheNextOne() throws Exception {
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithStuckRepo("a"));
    var stuck = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    freeSpace(cachePath, 1500);

    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertUsable(cachePath, "a", stuck);
  }

  @Test
  public void gc_maxSizeKeepsAnEntryItCannotMoveAndDeletesTheNextOne() throws Exception {
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithStuckRepo("a"));
    var stuck = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertUsable(cachePath, "a", stuck);
  }

  @Test
  public void gc_keepsAnEntryItCannotMoveWhileAnotherServerDeletesTheTrash() throws Exception {
    var otherServer = new AtomicReference<LocalRepoContentsCache>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (sourcePath.endsWith(PathFragment.create(id("a", "repo")))) {
                  try {
                    otherServer.get().createFreeSpaceIdleTask(1).run();
                  } catch (InterruptedException | IdleTaskException e) {
                    throw new AssertionError(e);
                  }
                  throw new IOException(sourcePath + " (Permission denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var stuck = addSizedRepo(cachePath, "a", 1000, 100);
    // The disk is low at first, so the other server deletes the trash, which frees enough.
    var freeSpaceReads = new AtomicInteger();
    var other = newCache(cachePath);
    other.setUsableSpace(path -> freeSpaceReads.getAndIncrement() == 0 ? 0 : 1);
    otherServer.set(other);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1, Duration.ZERO).run();

    assertThat(freeSpaceReads.get()).isEqualTo(2);
    assertUsable(cachePath, "a", stuck);
  }

  @Test
  public void freeSpace_keepsTheSpaceFreeWhileOtherProcessesUseIt() throws Exception {
    var cachePath = newCachePath();
    var repos = new ArrayList<Path>();
    for (int i = 0; i < 40; i++) {
      repos.add(addSizedRepo(cachePath, "repo" + i, 1000, 100 * (i + 1)));
    }
    var writtenBetweenChecks = new AtomicLong();
    // While an entry is deleted, others write 60% of its size.
    UsableSpace usableSpace =
        path -> {
          long usable = 5000 - writtenBetweenChecks.get();
          for (Path repo : repos) {
            usable += repo.exists() ? 0 : 400;
          }
          return usable;
        };
    var cache = newCache(cachePath);
    cache.setUsableSpace(usableSpace);

    for (int check = 0; check < 10; check++) {
      writtenBetweenChecks.addAndGet(1000);
      cache.createFreeSpaceIdleTask(5000).run();

      // Each check deletes what is missing, so what others write meanwhile doesn't add up.
      assertThat(usableSpace.of(cachePath)).isAtLeast(3500);
    }
  }

  /**
   * Checks for free space while other processes write, in MB.
   *
   * @param writePercent how much others write during a check, in percent of what it deletes
   * @param writingChecks during how many checks they do
   * @param writtenBetween how much they write between two checks
   * @param freeAtEnd how much must be free after the last check
   */
  private record ConcurrentWrites(
      String name,
      long writePercent,
      int writingChecks,
      long writtenBetween,
      int checks,
      long freeAtEnd) {}

  @Test
  public void missingSpace_doesNotErodeWithConcurrentWrites() {
    long minFreeSpace = 20_000;
    long entrySize = 500;
    for (var writes :
        ImmutableList.of(
            new ConcurrentWrites("none", 0, 0, 0, 1, 20_000),
            new ConcurrentWrites("one burst", 60, 1, 0, 2, 20_000),
            new ConcurrentWrites("30% of the deletion rate", 30, 100, 0, 100, 20_000),
            new ConcurrentWrites("60% of the deletion rate", 60, 100, 0, 100, 20_000),
            new ConcurrentWrites("90% of the deletion rate", 90, 100, 0, 100, 20_000),
            new ConcurrentWrites("60%, and between checks", 60, 100, 1000, 100, 18_500),
            new ConcurrentWrites("faster than the deletion", 150, 100, 0, 100, 0),
            new ConcurrentWrites("faster, then none", 150, 100, 0, 101, 20_000))) {
      long usable = 15_000;
      for (int check = 0; check < writes.checks(); check++) {
        long usableAtStart = usable;
        long deleted = 0;
        while (LocalRepoContentsCache.missingSpace(minFreeSpace, usableAtStart, usable, deleted)
            > 0) {
          deleted += entrySize;
          usable += entrySize;
          if (check < writes.writingChecks()) {
            usable = Math.max(0, usable - entrySize * writes.writePercent() / 100);
          }
        }
        long missingAtStart = Math.max(0, minFreeSpace - usableAtStart);
        // No less, or the free space erodes, and no more, or a file system that frees space late
        // loses the whole cache.
        assertWithMessage("%s: deleted by check %s", writes.name(), check)
            .that(deleted)
            .isIn(Range.closedOpen(missingAtStart, missingAtStart + entrySize));
        if (check < writes.checks() - 1) {
          usable = Math.max(0, usable - writes.writtenBetween());
        }
      }
      assertWithMessage("%s: free at the end", writes.name())
          .that(usable)
          .isAtLeast(writes.freeAtEnd());
    }
  }

  @Test
  public void missingSpace_isZeroOnceEnoughIsFree() {
    // The space of entries that an earlier check deleted can become free during this one.
    assertThat(LocalRepoContentsCache.missingSpace(1500, 500, 1500, 100)).isEqualTo(0);
    assertThat(LocalRepoContentsCache.missingSpace(1500, 500, 1499, 100)).isEqualTo(900);
  }

  @Test
  public void usableSpaceOf_tellsAFullDiskFromUnknownSpace() throws Exception {
    assertThat(LocalRepoContentsCache.usableSpaceOf(fileOnDisk(/* usable= */ 0, /* total= */ 9)))
        .isEqualTo(0);
    // As a full disk, this would delete every entry that isn't in use.
    var unknown = fileOnDisk(/* usable= */ 0, /* total= */ 0);
    assertThrows(IOException.class, () -> LocalRepoContentsCache.usableSpaceOf(unknown));
  }

  private static File fileOnDisk(long usable, long total) {
    return new File("file") {
      @Override
      public long getUsableSpace() {
        return usable;
      }

      @Override
      public long getTotalSpace() {
        return total;
      }
    };
  }

  @Test
  public void freeSpaceWarning_ifTheDiskIsSmallerThanTheLimit() throws Exception {
    var cache = newCache(newCachePath());

    assertThat(cache.freeSpaceWarning(1)).isNull();
    assertThat(cache.freeSpaceWarning(Long.MAX_VALUE)).contains("in total");
    // Not again in every command.
    assertThat(cache.freeSpaceWarning(Long.MAX_VALUE)).isNull();
  }

  @Test
  public void freeSpaceWarning_ifGarbageCollectionCannotFreeEnough() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var usable = new AtomicLong(500);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> usable.get());
    assertThat(cache.freeSpaceWarning(10_000)).isNull();

    cache.createFreeSpaceIdleTask(10_000).run();

    assertThat(repo.exists()).isFalse();
    // What another limit needs isn't known.
    assertThat(cache.freeSpaceWarning(9_000)).isNull();
    assertThat(cache.freeSpaceWarning(10_000)).contains("still missing");
    cache.createFreeSpaceIdleTask(10_000).run();
    assertThat(cache.freeSpaceWarning(10_000)).isNull();

    usable.set(10_000);
    cache.createFreeSpaceIdleTask(10_000).run();
    assertThat(cache.freeSpaceWarning(10_000)).isNull();

    // The disk filled up again.
    usable.set(500);
    cache.createFreeSpaceIdleTask(10_000).run();
    assertThat(cache.freeSpaceWarning(10_000)).contains("still missing");
  }

  @Test
  public void freeSpaceWarning_notIfGarbageCollectionFreedEnough() throws Exception {
    var cachePath = newCachePath();
    addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    // The free space doesn't change as entries are deleted, like on a slow file system.
    cache.setUsableSpace(path -> 500);

    cache.createFreeSpaceIdleTask(1000).run();

    assertThat(cache.freeSpaceWarning(1000)).isNull();
  }

  /** Sets the path like every command with {@code --repo_contents_cache} does. */
  private static void setPathLikeACommand(
      LocalRepoContentsCache cache, Path defaultPath, Path path) {
    cache.setPath(defaultPath);
    cache.setPath(path);
  }

  @Test
  public void freeSpaceWarning_customPath_isGivenByTheNextCommandOnly() throws Exception {
    var defaultPath = newCachePath();
    var cachePath = newCachePath();
    var cache = newCache(defaultPath);
    cache.setUsableSpace(path -> 500);

    setPathLikeACommand(cache, defaultPath, cachePath);
    assertThat(cache.freeSpaceWarning(10_000)).isNull();
    cache.createFreeSpaceIdleTask(10_000).run();

    setPathLikeACommand(cache, defaultPath, cachePath);
    assertThat(cache.freeSpaceWarning(10_000)).contains("still missing");
    cache.createFreeSpaceIdleTask(10_000).run();

    setPathLikeACommand(cache, defaultPath, cachePath);
    assertThat(cache.freeSpaceWarning(10_000)).isNull();

    assertThat(cache.freeSpaceWarning(Long.MAX_VALUE)).contains("in total");
    cache.createFreeSpaceIdleTask(Long.MAX_VALUE).run();

    setPathLikeACommand(cache, defaultPath, cachePath);
    assertThat(cache.freeSpaceWarning(Long.MAX_VALUE)).isNull();
  }

  @Test
  public void freeSpaceWarning_isAboutTheCurrentCache() throws Exception {
    var defaultPath = newCachePath();
    var cachePath = newCachePath();
    var cache = newCache(defaultPath);
    cache.setUsableSpace(path -> 500);
    cache.createFreeSpaceIdleTask(10_000).run();

    setPathLikeACommand(cache, defaultPath, cachePath);
    // No check has looked at the disk of this cache yet.
    assertThat(cache.freeSpaceWarning(10_000)).isNull();
    cache.createFreeSpaceIdleTask(10_000).run();
    assertThat(cache.freeSpaceWarning(10_000)).contains(cachePath.getPathString());

    // The warning about one cache doesn't replace that about another.
    cache.setPath(defaultPath);
    cache.createFreeSpaceIdleTask(10_000).run();
    assertThat(cache.freeSpaceWarning(10_000)).contains(defaultPath.getPathString());
  }

  @Test
  public void freeSpaceWarning_notIfTheUserHasFreedSpaceSince() throws Exception {
    var usable = new AtomicLong(500);
    var cache = newCache(newCachePath());
    cache.setUsableSpace(
        path -> {
          if (usable.get() < 0) {
            throw new IOException("unknown");
          }
          return usable.get();
        });
    cache.createFreeSpaceIdleTask(10_000).run();

    usable.set(10_000);
    assertThat(cache.freeSpaceWarning(10_000)).isNull();
    usable.set(-1);
    assertThat(cache.freeSpaceWarning(10_000)).isNull();
    usable.set(9_999);
    assertThat(cache.freeSpaceWarning(10_000)).contains("still missing");
  }

  @Test
  public void deletingTheTrash_isInterruptedWithinAnEntry() throws Exception {
    var interrupt = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public boolean delete(PathFragment path) throws IOException {
                boolean deleted = super.delete(path);
                if (path.getBaseName().equals("file") && interrupt.getAndSet(false)) {
                  // As a new command does.
                  Thread.currentThread().interrupt();
                }
                return deleted;
              }
            });
    Path trashed =
        root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getChild("gc-interrupted");
    var files = new ArrayList<Path>();
    for (int i = 0; i < 5; i++) {
      Path dir = trashed.getRelative("nested/dir" + i);
      dir.createDirectoryAndParents();
      Path file = dir.getChild("file");
      FileSystemUtils.writeContentAsLatin1(file, "contents");
      files.add(file);
    }
    var gc = newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO);

    assertThrows(InterruptedException.class, gc::run);
    int left = 0;
    for (Path file : files) {
      left += file.exists() ? 1 : 0;
    }
    assertThat(left).isEqualTo(4);

    gc.run();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void deletingTheTrash_deletesProtectedDirectoriesButNoSymlinkTargets() throws Exception {
    // Windows has no read-only directories.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    Path outside = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    Path outsideFile =
        addContents(outside.getChild("dir"), /* readOnly= */ false).getRelative("sub/file");
    Path trash = root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH);
    Path trashed = trash.getChild("gc-interrupted");
    addContents(trashed.getChild("readonly"), /* readOnly= */ false);
    trashed.getRelative("readonly/link").createSymbolicLink(outside.getChild("dir"));
    trashed.getRelative("readonly/sub").setWritable(false);
    trashed.getChild("readonly").setWritable(false);
    addContents(trashed.getChild("unreadable"), /* readOnly= */ false).chmod(0);
    trash.getChild("gc-link").createSymbolicLink(outside.getChild("dir"));

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertTrashIsEmpty(root(cachePath));
    assertThat(outsideFile.exists()).isTrue();
  }

  @Test
  public void freeSpace_leavesItToAServerThatIsFreeingSpace() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    try (var lock =
        ExternalFileSystemLock.getExclusive(
            root(cachePath).getChild(LocalRepoContentsCache.FREE_SPACE_LOCK_PATH))) {
      freeSpace(cachePath, 1000);
    }

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void gc_agesSizesAndOrphansTogether() throws Exception {
    var cachePath = newCachePath();
    long hourNanos = Duration.ofHours(1).toNanos();
    long now = System.currentTimeMillis() * 1_000_000;

    // The layout of older Bazel versions: an expired entry, an orphan, and a directory GC didn't
    // create.
    String oldName = uuid();
    var oldEntry =
        addContents(cachePath.getRelative(hash('a') + "/" + oldName), /* readOnly= */ false);
    var oldInputs = cachePath.getRelative(hash('a') + "/" + oldName + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(oldInputs, "old");
    oldInputs.setLastModifiedTimeNanos(1);
    var oldOrphan =
        addContents(cachePath.getRelative(hash('b') + "/" + uuid()), /* readOnly= */ false);
    oldOrphan.setLastModifiedTimeNanos(1);
    var notOurs = addContents(cachePath.getRelative("not-a-hash/" + uuid()), /* readOnly= */ false);
    notOurs.setLastModifiedTimeNanos(1);

    // Entries of the current layout, least recently used first. The leased one has expired and is
    // the least recently used, and has no size file yet.
    var leased = addSizedRepo(cachePath, "leased", 1000, 1);
    var lru = addSizedRepo(cachePath, "lru", 1000, now - 3 * hourNanos);
    var middle = addSizedRepo(cachePath, "middle", 1000, now - 2 * hourNanos);
    var newest = addSizedRepo(cachePath, "newest", 1000, now - hourNanos);
    for (Path repo : new Path[] {lru, middle, newest}) {
      FileSystemUtils.writeContentAsLatin1(sizeFile(repo), "1000");
    }
    // Left by a move into the cache that was interrupted after the size file was written.
    var interrupted = addLeftover(cachePath, "interrupted", uuid(), 1);
    FileSystemUtils.writeContentAsLatin1(sizeFile(interrupted), "4");
    // Left by a garbage collection that couldn't delete the other files of an entry it deleted.
    var deletedEntry = root(cachePath).getRelative(hashOf("orphaned") + "/" + uuid());
    deletedEntry.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(sizeFile(deletedEntry), "5");
    FileSystemUtils.createEmptyFile(loadedFile(deletedEntry));
    // Being moved into the cache by a running command.
    var moving = addLeftover(cachePath, "moving", uuid(), 1);
    FileSystemUtils.writeContentAsLatin1(sizeFile(moving), "6");

    leases(cachePath).createDirectoryAndParents();
    var leaseLock = leases(cachePath).getChild("x.lock");
    var leaseEntries = leases(cachePath).getChild("x.entries");
    try (var lease = ExternalFileSystemLock.getExclusive(leaseLock)) {
      FileSystemUtils.writeContentAsLatin1(
          leaseEntries,
          id("leased", "repo") + "\n" + hashOf("moving") + "/" + moving.getBaseName() + "\n");
      newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 3500, Duration.ZERO).run();

      assertThat(leaseLock.exists()).isTrue();
      assertThat(leaseEntries.exists()).isTrue();
    }

    assertThat(oldEntry.exists()).isFalse();
    assertThat(oldInputs.exists()).isFalse();
    assertThat(oldOrphan.exists()).isFalse();
    assertThat(notOurs.exists()).isTrue();
    assertTrashIsEmpty(cachePath);

    // The total was 4000 bytes, so only the least recently used unleased entry is deleted.
    assertThat(leased.exists()).isTrue();
    assertThat(FileSystemUtils.readContent(sizeFile(leased), ISO_8859_1)).isEqualTo("1000");
    assertThat(lru.exists()).isFalse();
    assertThat(sizeFile(lru).exists()).isFalse();
    assertThat(lru.getParentDirectory().exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();

    assertThat(interrupted.exists()).isFalse();
    assertThat(sizeFile(interrupted).exists()).isFalse();
    assertThat(interrupted.getParentDirectory().exists()).isFalse();
    assertThat(deletedEntry.getParentDirectory().exists()).isFalse();
    assertThat(moving.exists()).isTrue();
    assertThat(sizeFile(moving).exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  // Not 1: NTFS stores timestamps in 100ns ticks, so 1ns would read back as 0.
  private static final long OLD_MTIME_NANOS = Duration.ofSeconds(1).toNanos();

  private static long recordedInputsMtime(CandidateRepo entry) throws IOException {
    return entry.recordedInputsFile().getLastModifiedTimeNanos();
  }

  /** Adds an entry whose recorded inputs file is old and leases it, as a cache hit does. */
  private static CandidateRepo useOldEntry(
      LocalRepoContentsCache cache, Path cachePath, String hashLabel) throws Exception {
    var repoDir = addRepo(cachePath, hashLabel, "repo");
    var entry = candidate(cache, hashLabel, repoDir);
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    assertThat(cache.useEntry(entry)).isTrue();
    return entry;
  }

  @Test
  public void recordHit_inACommandThatAnalyzes_refreshesTheEntry() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(true);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");

    cache.recordHit("repo", entry);

    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
    cache.endCommand();
  }

  @Test
  public void recordHit_inAQuery_refreshesOnlyTheEntriesOfReposThatAnalysisUses()
      throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    // A query loads the repos of every select() branch.
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    CandidateRepo hostEntry = useOldEntry(cache, cachePath, "host");
    CandidateRepo otherEntry = useOldEntry(cache, cachePath, "other");
    cache.recordHit("host_tool", hostEntry);
    cache.recordHit("other_tool", otherEntry);
    cache.endCommand();

    assertThat(recordedInputsMtime(hostEntry)).isEqualTo(OLD_MTIME_NANOS);
    assertThat(recordedInputsMtime(otherEntry)).isEqualTo(OLD_MTIME_NANOS);

    // A later build of the same server only analyzes targets that depend on host_tool. Its lease
    // keeps both entries, but doesn't mark them as used.
    cache.setCommandAnalyzes(true);
    cache.startCommand();

    assertThat(leasedEntries(cachePath))
        .containsExactly(id("host", "repo"), id("other", "repo"));
    assertThat(recordedInputsMtime(hostEntry)).isEqualTo(OLD_MTIME_NANOS);
    assertThat(recordedInputsMtime(otherEntry)).isEqualTo(OLD_MTIME_NANOS);

    cache.refreshEntriesUsedBy("host_tool"::equals);
    cache.endCommand();

    assertThat(recordedInputsMtime(hostEntry)).isGreaterThan(OLD_MTIME_NANOS);
    assertThat(recordedInputsMtime(otherEntry)).isEqualTo(OLD_MTIME_NANOS);
  }

  @Test
  public void refreshEntriesUsedBy_skipsAnEntryTheRepoNoLongerLinks() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    CandidateRepo oldEntry = useOldEntry(cache, cachePath, "old");
    CandidateRepo newEntry = useOldEntry(cache, cachePath, "new");

    cache.recordHit("repo", oldEntry);
    // The repo's inputs changed, so a later command links another entry.
    cache.recordHit("repo", newEntry);
    cache.refreshEntriesUsedBy(repoName -> true);
    cache.endCommand();

    assertThat(recordedInputsMtime(oldEntry)).isEqualTo(OLD_MTIME_NANOS);
    assertThat(recordedInputsMtime(newEntry)).isGreaterThan(OLD_MTIME_NANOS);
  }

  @Test
  public void useLinkedEntry_inAQuery_leavesTheEntryToRefreshEntriesUsedBy() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var inputs = used.replaceName(uuidOf("used") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    inputs.setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(used);
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isEqualTo(OLD_MTIME_NANOS);

    cache.setCommandAnalyzes(true);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);

    assertThat(inputs.getLastModifiedTimeNanos()).isEqualTo(OLD_MTIME_NANOS);

    cache.refreshEntriesUsedBy("repo"::equals);
    cache.endCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isGreaterThan(OLD_MTIME_NANOS);
  }

  private static Path queryOnlyFile(CandidateRepo entry) {
    return entry
        .contentsDir()
        .replaceName(entry.contentsDir().getBaseName() + LocalRepoContentsCache.QUERY_ONLY_SUFFIX);
  }

  /** Runs a command of a new server that fetches a repo, and returns its new cache entry. */
  private static CandidateRepo fetchRepo(Path cachePath, boolean commandAnalyzes) throws Exception {
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = addContents(fetched.getChild("repo"), /* readOnly= */ false);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(commandAnalyzes);
    cache.startCommand();
    var entry = cache.moveToCache("repo", repoRoot, marker, hashOf("hash"));
    cache.recordHit("repo", entry);
    cache.endCommand();
    return entry;
  }

  /** Runs a command that gets an entry from the cache. */
  private static void hitEntry(
      LocalRepoContentsCache cache, CandidateRepo entry, boolean commandAnalyzes) throws Exception {
    cache.setCommandAnalyzes(commandAnalyzes);
    cache.startCommand();
    assertThat(cache.useEntry(entry)).isTrue();
    cache.recordHit("repo", entry);
    cache.endCommand();
  }

  private static void runGcWithDefaultMaxAge(Path cachePath) throws Exception {
    newCache(cachePath).createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();
  }

  @Test
  public void gc_deletesEntriesOnlyQueriesUsedAfterADay() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);

    letTimePass(entry, Duration.ofHours(23));
    runGcWithDefaultMaxAge(cachePath);
    assertThat(entry.contentsDir().exists()).isTrue();

    letTimePass(entry, Duration.ofHours(2));
    runGcWithDefaultMaxAge(cachePath);
    // Nothing is left of it, not even the directory of its predeclared inputs hash.
    assertThat(entry.contentsDir().getParentDirectory().exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_withoutMaxAge_keepsEntriesOnlyQueriesUsed() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesABuildFetchedForMaxAge() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    // A query that uses the entry later doesn't change that.
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesOfAQueryThatABuildOfAnotherServerUsed() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofHours(1));
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ true);
    letTimePass(entry, Duration.ofDays(2));

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesOfAQueryThatABuildUsedIfNoFileCanBeDeleted() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public boolean delete(PathFragment path) throws IOException {
                if (path.getBaseName().endsWith(LocalRepoContentsCache.QUERY_ONLY_SUFFIX)) {
                  throw new IOException(path + " (Permission denied)");
                }
                return super.delete(path);
              }
            });
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofHours(1));
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ true);
    letTimePass(entry, Duration.ofDays(2));

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesOfAQueryThatABuildOfTheSameServerUsed() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    var cache = newCache(cachePath);
    hitEntry(cache, entry, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofHours(1));
    cache.setCommandAnalyzes(true);
    cache.startCommand();
    cache.refreshEntriesUsedBy("repo"::equals);
    cache.endCommand();
    letTimePass(entry, Duration.ofDays(2));

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesALaterQueryUsedWithinADay() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(entry.contentsDir());

    // A cache hit.
    letTimePass(entry, Duration.ofDays(2));
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ false);
    runGcWithDefaultMaxAge(cachePath);
    assertThat(entry.contentsDir().exists()).isTrue();

    // A repo that an earlier server already linked.
    letTimePass(entry, Duration.ofDays(2));
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();
    runGcWithDefaultMaxAge(cachePath);
    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsEntriesOfAServerThatAnswersDailyQueriesFromMemory() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    var clock = new ManualClock();
    var cache = new LocalRepoContentsCache(clock);
    cache.setPath(cachePath);
    hitEntry(cache, entry, /* commandAnalyzes= */ false);

    for (int i = 0; i < 3; i++) {
      letTimePass(entry, Duration.ofHours(23));
      clock.advance(Duration.ofHours(23));
      // Skyframe reuses the repo without looking it up again.
      cache.startCommand();
      cache.endCommand();
      runGcWithDefaultMaxAge(cachePath);
      assertThat(entry.contentsDir().exists()).isTrue();
    }

    letTimePass(entry, Duration.ofHours(25));
    runGcWithDefaultMaxAge(cachePath);
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void gc_keepsEntriesOfAQueryWhoseUseCouldNotBeRecorded() throws Exception {
    var failing = new AtomicBoolean(false);
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemFailingToRecordUse(failing));
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));
    long lastRecordedUse = loadedFile(entry.contentsDir()).getLastModifiedTimeNanos();
    var cache = newCache(cachePath);
    failing.set(true);
    hitEntry(cache, entry, /* commandAnalyzes= */ false);
    assertThat(loadedFile(entry.contentsDir()).getLastModifiedTimeNanos())
        .isEqualTo(lastRecordedUse);

    // The entry looks old, but this server knows better.
    cache.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();
    assertThat(entry.contentsDir().exists()).isTrue();

    // Once a use is recorded, the entry's age counts again.
    failing.set(false);
    cache.startCommand();
    cache.endCommand();
    letTimePass(entry, Duration.ofDays(2));
    cache.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void gc_keepsEntriesOfAQueryARunningCommandUses() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(entry)).isTrue();

    cache.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();

    assertThat(entry.contentsDir().exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void gc_keepsTheEntryABuildUsedInsteadOfANewerIdenticalOneOfAQuery() throws Exception {
    var cachePath = newCachePath();
    var builtEntry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    letTimePass(builtEntry, Duration.ofHours(1));
    var queriedEntry = fetchRepo(cachePath, /* commandAnalyzes= */ false);

    runGcWithDefaultMaxAge(cachePath);

    assertThat(queriedEntry.contentsDir().exists()).isFalse();
    assertThat(builtEntry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_keepsAnEntryInUseInsteadOfAnIdenticalOneItDeletes() throws Exception {
    var cachePath = newCachePath();
    var usedEntry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(usedEntry, Duration.ofDays(3));
    var unusedEntry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(unusedEntry, Duration.ofDays(2));
    hitEntry(newCache(cachePath), usedEntry, /* commandAnalyzes= */ false);

    runGcWithDefaultMaxAge(cachePath);

    assertThat(unusedEntry.contentsDir().exists()).isFalse();
    assertThat(usedEntry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_sortsEntriesThatOtherServersTouchMeanwhile() throws Exception {
    // With this seed, sorting by mtimes that are read for each comparison throws.
    var random = new Random(12);
    long now = TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public long getLastModifiedTimeNanos(PathFragment path, boolean followSymlinks)
                  throws IOException {
                return path.getBaseName().endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                    ? now - random.nextInt(1000)
                    : super.getLastModifiedTimeNanos(path, followSymlinks);
              }
            });
    var repos = new ArrayList<Path>();
    for (int i = 0; i < 100; i++) {
      repos.add(addRepo(cachePath, "hash", "repo" + i));
    }

    runGcWithDefaultMaxAge(cachePath);

    for (Path repo : repos) {
      assertThat(repo.exists()).isTrue();
    }
  }

  @Test
  public void gc_deletesQueryOnlyFilesWithoutAnEntry() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    entry.recordedInputsFile().delete();
    entry.contentsDir().deleteTree();
    assertThat(queryOnlyFile(entry).exists()).isTrue();

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().getParentDirectory().exists()).isFalse();
  }

  @Test
  public void freeSpace_leavesNothingOfAnEntryThatOnlyAQueryUsed() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofHours(4));

    freeSpace(cachePath, 1000);

    assertThat(entry.contentsDir().getParentDirectory().exists()).isFalse();
  }
}
