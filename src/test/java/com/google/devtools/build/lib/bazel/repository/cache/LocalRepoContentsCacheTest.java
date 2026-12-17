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
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.events.EventKind;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.testutil.ExternalFileSystemLock;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.util.FileSystemLock.LockMode;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.JavaIoFileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link LocalRepoContentsCache}. */
@RunWith(JUnit4.class)
public final class LocalRepoContentsCacheTest {
  @Test
  public void gc_preservesMarkerCreatedAfterUnlocking() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    Path cacheDir = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = new LocalRepoContentsCache();
    cache.setPath(cacheDir);
    Path root = cacheDir.getChild(LocalRepoContentsCache.LAYOUT_DIR);
    Path trashDir = root.getChild(LocalRepoContentsCache.TRASH_PATH);
    Path oldRepo = trashDir.getChild(UUID.randomUUID().toString());
    oldRepo.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(oldRepo.getChild("file"), "old repo contents");
    Path abandonedMarker = trashDir.getChild(UUID.randomUUID().toString());
    FileSystemUtils.writeContentAsLatin1(abandonedMarker, "abandoned marker");
    Path liveMarker = trashDir.getChild(UUID.randomUUID().toString());
    var markerCreated = new AtomicBoolean();

    doAnswer(
            invocation -> {
              PathFragment dir = invocation.getArgument(0);
              if (dir.startsWith(trashDir.asFragment())
                  && markerCreated.compareAndSet(false, true)) {
                // Simulate another server staging a marker in moveToCache as deletion starts.
                // Acquiring the shared lock also checks that GC has released the exclusive lock.
                try (var lock =
                    FileSystemLock.tryGet(
                        root.getChild(LocalRepoContentsCache.LOCK_PATH), LockMode.SHARED)) {
                  FileSystemUtils.writeContentAsLatin1(liveMarker, "live marker");
                  return invocation.callRealMethod();
                }
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .deleteTreesBelow(any());

    cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(markerCreated.get()).isTrue();
    assertThat(oldRepo.exists()).isFalse();
    assertThat(abandonedMarker.exists()).isFalse();
    assertThat(new String(FileSystemUtils.readContentAsLatin1(liveMarker)))
        .isEqualTo("live marker");
  }

  private static Path root(Path cachePath) {
    return cachePath.getChild(LocalRepoContentsCache.LAYOUT_DIR);
  }

  private static Path addRepo(Path cachePath, String hash, String name) throws IOException {
    var entry = root(cachePath).getRelative(hash);
    var repo = entry.getRelative(name);
    repo.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(repo.getRelative("data"), "data");
    var inputs = entry.getRelative(name + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    FileSystemUtils.writeContentAsLatin1(inputs, hash + name);
    inputs.setLastModifiedTime(1);
    return repo;
  }

  private static LocalRepoContentsCache newCache(Path cachePath) {
    var cache = new LocalRepoContentsCache();
    cache.setPath(cachePath);
    return cache;
  }

  private static Path newCachePath() throws IOException {
    return TestUtils.createUniqueTmpDir(new JavaIoFileSystem(DigestHashFunction.SHA256));
  }

  @Test
  public void gc_collectsUnusedEntriesWhileOtherServersHoldTheCacheLock() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var other = addRepo(cachePath, "second", "other");
    // Another server is in the middle of a command, and uses one entry.
    try (var command =
            ExternalFileSystemLock.getShared(
                root(cachePath).getRelative(LocalRepoContentsCache.LOCK_PATH));
        var usedByServer =
            ExternalFileSystemLock.getShared(root(cachePath).getRelative("first/used.lock"))) {
      newCache(cachePath).createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();
    }

    assertThat(used.exists()).isTrue();
    assertThat(used.getParentDirectory().getRelative("used.recorded_inputs").exists()).isTrue();
    assertThat(unused.exists()).isFalse();
    assertThat(other.exists()).isFalse();
    // What the GC moved out is deleted although the cache lock is busy.
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  private static LocalRepoContentsCache.CandidateRepo candidate(
      LocalRepoContentsCache cache, String hash, Path repoDir) {
    return cache.getCandidateRepos(hash).stream()
        .filter(c -> c.contentsDir().equals(repoDir))
        .findFirst()
        .get();
  }

  @Test
  public void gc_keepsEntriesThisServerUses() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var cache = newCache(cachePath);
    assertThat(cache.useEntry("repo", candidate(cache, "first", used))).isTrue();

    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
  }

  @Test
  public void useEntry_failsForAnEntryThatWasCollected() throws Exception {
    var cachePath = newCachePath();
    addRepo(cachePath, "first", "repo");
    var cache = newCache(cachePath);
    var candidate = cache.getCandidateRepos("first").get(0);

    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(cache.useEntry("repo", candidate)).isFalse();
  }

  @Test
  public void useEntry_isACacheMissWhenTheLockCannotBeTaken() throws Exception {
    var cachePath = newCachePath();
    var repo = addRepo(cachePath, "first", "repo");
    // A directory cannot be opened as a lock file, like a process out of descriptors cannot open
    // any file.
    root(cachePath).getRelative("first/repo.lock").createDirectoryAndParents();
    var cache = newCache(cachePath);

    assertThat(cache.useEntry("repo", candidate(cache, "first", repo))).isFalse();
  }

  /** An entry of a Bazel without {@link LocalRepoContentsCache#LAYOUT_DIR}, next to the layout. */
  private static Path addOldLayoutEntry(Path cachePath, String name, long mtimeMillis)
      throws IOException {
    var repo = cachePath.getRelative("first/" + name);
    repo.createDirectoryAndParents();
    var inputs = cachePath.getRelative("first/" + name + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(inputs, "inputs " + name);
    inputs.setLastModifiedTime(mtimeMillis);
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
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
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

  /** Makes {@code dir} and the directories and files below it read-only, as a repo rule may. */
  private static void setTreeReadOnly(Path dir) throws IOException {
    for (Path child : dir.getDirectoryEntries()) {
      if (child.isDirectory(Symlinks.NOFOLLOW)) {
        setTreeReadOnly(child);
      } else {
        child.setWritable(false);
      }
    }
    dir.setWritable(false);
  }

  @Test
  public void gc_deletesReadOnlyEntries() throws Exception {
    // JavaIoFileSystem doesn't delete read-only files on Windows, unlike WindowsFileSystem.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    var repo = addRepo(cachePath, "first", "repo");
    repo.getRelative("sub").createDirectory();
    setTreeReadOnly(repo);
    var old = addOldLayoutEntry(cachePath, "old", 1);
    FileSystemUtils.writeContentAsLatin1(old.getRelative("data"), "data");
    setTreeReadOnly(old);
    var oldTrash = cachePath.getRelative(LocalRepoContentsCache.TRASH_PATH);
    var oldTrashEntry = oldTrash.getRelative("leftover");
    oldTrashEntry.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(oldTrashEntry.getRelative("data"), "data");
    setTreeReadOnly(oldTrashEntry);

    newCache(cachePath).createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(repo.exists()).isFalse();
    assertThat(old.exists()).isFalse();
    assertThat(oldTrash.getDirectoryEntries()).isEmpty();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_deletesOldContentsWithoutRecordedInputs() throws Exception {
    var cachePath = newCachePath();
    var entryDir = root(cachePath).getRelative("first");
    // Left behind by a GC that deleted the recorded inputs file but failed to move the read-only
    // directory to the trash.
    var orphan = entryDir.getRelative("orphan");
    orphan.getRelative("sub").createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(orphan.getRelative("sub/data"), "data");
    if (OS.getCurrent() != OS.WINDOWS) {
      setTreeReadOnly(orphan);
    }
    // JavaIoFileSystem reports the mtime as the ctime.
    orphan.setLastModifiedTime(1);
    // Too recent to be sure that no server is still moving it into the cache.
    var recentOrphan = entryDir.getRelative("recent");
    recentOrphan.createDirectoryAndParents();
    // A server that is moving the repo into the cache holds the lock.
    var lockedOrphan = entryDir.getRelative("locked");
    lockedOrphan.createDirectoryAndParents();
    lockedOrphan.setLastModifiedTime(1);
    var used = addRepo(cachePath, "first", "used");
    used.setLastModifiedTime(1);

    try (var movingServer = ExternalFileSystemLock.getShared(entryDir.getRelative("locked.lock"))) {
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();
    }

    assertThat(orphan.exists()).isFalse();
    assertThat(entryDir.getRelative("orphan.lock").exists()).isFalse();
    assertThat(recentOrphan.exists()).isTrue();
    assertThat(entryDir.getRelative("recent.lock").exists()).isFalse();
    assertThat(lockedOrphan.exists()).isTrue();
    assertThat(used.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  /** Root can read and write files and directories regardless of their permissions. */
  private static void assumeNotRoot() {
    assumeFalse(System.getProperty("user.name").equals("root"));
  }

  private static Path entryLockPath(LocalRepoContentsCache.CandidateRepo entry) {
    return entry.contentsDir().replaceName(entry.contentsDir().getBaseName() + ".lock");
  }

  /** Creates a fetched repo below {@code outputBase} with its marker file. */
  private static Path addFetchedRepo(Path outputBase) throws IOException {
    Path repoDir = outputBase.getRelative("external/repo");
    repoDir.getRelative("sub").createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(repoDir.getChild("BUILD"), "");
    FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), "data");
    Path tool = repoDir.getChild("tool.sh");
    FileSystemUtils.writeContentAsLatin1(tool, "#!/bin/sh");
    tool.setExecutable(true);
    FileSystemUtils.writeContentAsLatin1(outputBase.getRelative("external/@repo.marker"), "inputs");
    return repoDir;
  }

  private static LocalRepoContentsCache newCache(Path outputBase, boolean readOnly) {
    var cache = newCache(outputBase.getChild("cache"));
    cache.setReadOnly(readOnly);
    return cache;
  }

  private static LocalRepoContentsCache.CandidateRepo moveToCache(
      LocalRepoContentsCache cache, Path outputBase, StoredEventHandler eventHandler)
      throws IOException {
    return cache.moveToCache(
        "repo",
        outputBase.getRelative("external/repo"),
        outputBase.getRelative("external/@repo.marker"),
        "hash",
        eventHandler);
  }

  @Test
  public void moveToCache_readOnly_makesEntryReadOnly() throws Exception {
    // Windows has no link counts, so entries stay writable there.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    var eventHandler = new StoredEventHandler();

    Path contentsDir =
        moveToCache(newCache(outputBase, /* readOnly= */ true), outputBase, eventHandler)
            .contentsDir();

    assertThat(eventHandler.getEvents()).isEmpty();
    assertThat(repoDir.isSymbolicLink()).isTrue();
    assertThat(contentsDir.isWritable()).isFalse();
    assertThat(contentsDir.getChild("sub").isWritable()).isFalse();
    assertThat(contentsDir.getChild("BUILD").isWritable()).isFalse();
    assertThat(contentsDir.getRelative("sub/data").isWritable()).isFalse();
    assertThat(contentsDir.getChild("tool.sh").isWritable()).isFalse();
    assertThat(contentsDir.getChild("tool.sh").isExecutable()).isTrue();
    assertThat(FileSystemUtils.readContentAsLatin1(repoDir.getRelative("sub/data")))
        .isEqualTo("data".toCharArray());
  }

  @Test
  public void moveToCache_notReadOnly_leavesEntryWritable() throws Exception {
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);

    Path contentsDir =
        moveToCache(
                newCache(outputBase, /* readOnly= */ false), outputBase, new StoredEventHandler())
            .contentsDir();

    assertThat(contentsDir.isWritable()).isTrue();
    assertThat(contentsDir.getRelative("sub/data").isWritable()).isTrue();
  }

  @Test
  public void moveToCache_readOnly_leavesSymlinkTargetsWritable() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    Path outside = outputBase.getChild("outside");
    FileSystemUtils.writeContentAsLatin1(outside, "outside");
    repoDir.getChild("link").createSymbolicLink(outside);

    Path contentsDir =
        moveToCache(
                newCache(outputBase, /* readOnly= */ true), outputBase, new StoredEventHandler())
            .contentsDir();

    assertThat(contentsDir.getChild("link").isSymbolicLink()).isTrue();
    assertThat(outside.isWritable()).isTrue();
  }

  @Test
  public void moveToCache_readOnly_leavesHardlinkedFilesWritable() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    // As linked from the repository cache by --experimental_repository_cache_hardlinks.
    Path downloadCacheFile = outputBase.getChild("download_cache_file");
    FileSystemUtils.writeContentAsLatin1(downloadCacheFile, "downloaded");
    downloadCacheFile.createHardLink(repoDir.getChild("downloaded"));

    Path contentsDir =
        moveToCache(
                newCache(outputBase, /* readOnly= */ true), outputBase, new StoredEventHandler())
            .contentsDir();

    assertThat(downloadCacheFile.isWritable()).isTrue();
    assertThat(contentsDir.getChild("downloaded").isWritable()).isTrue();
    assertThat(FileSystemUtils.readContentAsLatin1(contentsDir.getChild("downloaded")))
        .isEqualTo("downloaded".toCharArray());
    assertThat(contentsDir.getChild("BUILD").isWritable()).isFalse();
  }

  @Test
  public void moveToCache_readOnlyFails_leavesEntryWritableAndWarns() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
    // Lists directories in name order, so that the other files are made read-only before the
    // unreadable directory is reached.
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            return ImmutableList.sortedCopyOf(super.getDirectoryEntries(path));
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path repoDir = addFetchedRepo(outputBase);
    Path unreadable = repoDir.getChild("z_unreadable");
    unreadable.createDirectory();
    unreadable.chmod(0300);
    var eventHandler = new StoredEventHandler();

    var entry = moveToCache(newCache(outputBase, /* readOnly= */ true), outputBase, eventHandler);

    Path contentsDir = entry.contentsDir();
    assertThat(entry.recordedInputsFile().exists()).isTrue();
    assertThat(repoDir.isSymbolicLink()).isTrue();
    assertThat(contentsDir.isWritable()).isTrue();
    assertThat(contentsDir.getChild("sub").isWritable()).isTrue();
    assertThat(contentsDir.getChild("BUILD").isWritable()).isTrue();
    assertThat(contentsDir.getRelative("sub/data").isWritable()).isTrue();
    assertThat(contentsDir.getChild("tool.sh").isWritable()).isTrue();
    assertThat(eventHandler.getEvents()).hasSize(1);
    assertThat(eventHandler.getEvents().get(0).getKind()).isEqualTo(EventKind.WARNING);
    assertThat(eventHandler.getEvents().get(0).getMessage()).contains("It stays writable.");
    contentsDir.getChild("z_unreadable").chmod(0700);
  }

  @Test
  public void gc_deletesReadOnlyEntryThatAnOlderGcFailedToDelete() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);
    var cache = newCache(outputBase, /* readOnly= */ true);
    var entry = moveToCache(cache, outputBase, new StoredEventHandler());
    Path contentsDir = entry.contentsDir();
    Path cachePath = outputBase.getChild("cache");
    // The repo switches to another entry, which releases this one, as when the server exits.
    var other = addRepo(cachePath, "other", "other");
    assertThat(cache.useEntry("repo", candidate(cache, "other", other))).isTrue();
    // A GC that doesn't make the directory writable first deletes the recorded inputs file, and
    // then fails to move the directory to the trash, at least on Linux.
    entry.recordedInputsFile().delete();
    if (OS.getCurrent() == OS.LINUX) {
      Path trashDir = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
      assertThrows(IOException.class, () -> contentsDir.renameTo(trashDir.getChild("old-gc")));
    }
    contentsDir.setLastModifiedTime(1);

    cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(contentsDir.exists()).isFalse();
    assertThat(entryLockPath(entry).exists()).isFalse();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_continuesPastAnOrphanItCannotMove() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // As for a directory owned by another user, which can't be made writable.
                if (sourcePath.getBaseName().equals("stuck")) {
                  throw new IOException(sourcePath + " (Permission denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var stuck = root(cachePath).getRelative("first/stuck");
    stuck.createDirectoryAndParents();
    stuck.setLastModifiedTime(1);
    var orphan = root(cachePath).getRelative("second/orphan");
    orphan.createDirectoryAndParents();
    orphan.setLastModifiedTime(1);
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var newest = addSizedRepo(cachePath, "b", 1000, 200);
    var leftover =
        root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getRelative("gc-leftover");
    leftover.createDirectoryAndParents();

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    assertThat(stuck.exists()).isTrue();
    assertThat(orphan.exists()).isFalse();
    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_keepsOldLayoutEntriesWithoutMaxAge() throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, "old", 1);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(old.exists()).isTrue();
  }

  @Test
  public void useEntry_releasesTheEntryARepoStopsUsing() throws Exception {
    var cachePath = newCachePath();
    var first = addRepo(cachePath, "hash", "first");
    var second = addRepo(cachePath, "hash", "second");
    var cache = newCache(cachePath);
    assertThat(cache.useEntry("repo", candidate(cache, "hash", first))).isTrue();
    // The repo was refetched or switched to another entry.
    assertThat(cache.useEntry("repo", candidate(cache, "hash", second))).isTrue();

    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isTrue();
  }

  @Test
  public void useEntry_keepsAnEntryWhileAnotherRepoStillUsesIt() throws Exception {
    var cachePath = newCachePath();
    var shared = addRepo(cachePath, "hash", "shared");
    var other = addRepo(cachePath, "hash", "other");
    var cache = newCache(cachePath);
    assertThat(cache.useEntry("a", candidate(cache, "hash", shared))).isTrue();
    assertThat(cache.useEntry("b", candidate(cache, "hash", shared))).isTrue();
    assertThat(cache.useEntry("a", candidate(cache, "hash", other))).isTrue();

    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(shared.exists()).isTrue();
    assertThat(other.exists()).isTrue();
  }

  private static long recordedInputsMtime(Path repoDir) throws IOException {
    return repoDir
        .replaceName(repoDir.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .getLastModifiedTime();
  }

  private static void hit(
      LocalRepoContentsCache cache, String repoName, String hash, Path repoDir) {
    var entry = candidate(cache, hash, repoDir);
    assertThat(cache.useEntry(repoName, entry)).isTrue();
    cache.recordHit(repoName, entry);
  }

  @Test
  public void recordHit_inACommandThatAnalyzes_refreshesTheEntry() throws Exception {
    var cachePath = newCachePath();
    var repo = addRepo(cachePath, "hash", "repo");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(true);

    hit(cache, "repo", "hash", repo);

    assertThat(recordedInputsMtime(repo)).isGreaterThan(1);
  }

  @Test
  public void recordHit_inAQuery_refreshesOnlyTheEntriesOfReposThatAnalysisUses()
      throws Exception {
    var cachePath = newCachePath();
    var hostTool = addRepo(cachePath, "host", "repo");
    var otherTool = addRepo(cachePath, "other", "repo");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);

    hit(cache, "host_tool", "host", hostTool);
    hit(cache, "other_tool", "other", otherTool);

    assertThat(recordedInputsMtime(hostTool)).isEqualTo(1);
    assertThat(recordedInputsMtime(otherTool)).isEqualTo(1);

    // A later command of the same server analyzes a target that depends on one of them.
    cache.setCommandAnalyzes(true);
    cache.refreshEntriesUsedBy("host_tool"::equals);

    assertThat(recordedInputsMtime(hostTool)).isGreaterThan(1);
    assertThat(recordedInputsMtime(otherTool)).isEqualTo(1);
  }

  @Test
  public void refreshEntriesUsedBy_skipsAnEntryTheRepoNoLongerLinks() throws Exception {
    var cachePath = newCachePath();
    var first = addRepo(cachePath, "hash", "first");
    var second = addRepo(cachePath, "hash", "second");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    hit(cache, "repo", "hash", first);
    cache.setCommandAnalyzes(true);
    hit(cache, "repo", "hash", second);
    second
        .replaceName("second" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTime(1);

    cache.refreshEntriesUsedBy(repoName -> true);

    assertThat(recordedInputsMtime(first)).isEqualTo(1);
    assertThat(recordedInputsMtime(second)).isEqualTo(1);
  }

  @Test
  public void releaseEntries_letsGcCollectEveryEntryTheServerLinked() throws Exception {
    var cachePath = newCachePath();
    var analyzed = addRepo(cachePath, "host", "repo");
    var loaded = addRepo(cachePath, "other", "repo");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(true);
    hit(cache, "host_tool", "host", analyzed);
    analyzed
        .replaceName("repo" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTime(1);
    cache.setCommandAnalyzes(false);
    hit(cache, "other_tool", "other", loaded);

    cache.releaseEntries();
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(analyzed.exists()).isFalse();
    assertThat(loaded.exists()).isFalse();
  }

  @Test
  public void releaseEntries_afterAnalysis_keepsTheEntriesAnalysisUsedLongest() throws Exception {
    var cachePath = newCachePath();
    var used = addSizedRepo(cachePath, "used", 1000, 100);
    var loaded = addSizedRepo(cachePath, "loaded", 1000, 300);
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    hit(cache, "other_tool", "loaded", loaded);
    cache.setCommandAnalyzes(true);
    hit(cache, "host_tool", "used", used);
    used.replaceName("repo" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTime(100);

    cache.refreshEntriesUsedBy("host_tool"::equals);
    cache.releaseEntries();
    enforceMaxSizeIfDue(cache, 1500, Instant.now());

    assertThat(used.exists()).isTrue();
    assertThat(loaded.exists()).isFalse();
  }

  @Test
  public void releaseEntries_releasesTheEntriesAQueryCreated() throws Exception {
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);
    var cache = newCache(outputBase, /* readOnly= */ false);
    cache.setCommandAnalyzes(false);
    var entry = moveToCache(cache, outputBase, new StoredEventHandler());
    entry.recordedInputsFile().setLastModifiedTime(1);

    cache.releaseEntries();
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void getRemoteHitsReadFromDisk_keepsTheHitsUntilForgotten() throws Exception {
    var cache = newCache(newCachePath());
    cache.recordRemoteHit("host_tool", "host_hash");
    cache.recordRemoteHit("other_tool", "other_hash");

    assertThat(cache.getRemoteHitsReadFromDisk("host_tool"::equals))
        .containsExactly("host_tool", "host_hash");
    assertThat(cache.getRemoteHitsReadFromDisk("host_tool"::equals))
        .containsExactly("host_tool", "host_hash");
    cache.forgetRemoteHit("host_tool");
    assertThat(cache.getRemoteHitsReadFromDisk(repoName -> true))
        .containsExactly("other_tool", "other_hash");
  }

  @Test
  public void readRemoteHits_returnsTheStoredHitsMostRecentFirst() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "old", "old".getBytes(UTF_8));
    cache.writeRemoteHit("hash", "new", "new".getBytes(UTF_8));
    cache.writeRemoteHit("other_hash", "other", "other".getBytes(UTF_8));
    cache.getEntriesPath().getRelative("hash/old.remote_hit").setLastModifiedTime(1000);
    cache.getEntriesPath().getRelative("hash/new.remote_hit").setLastModifiedTime(2000);

    assertThat(readRemoteHits(cache, "hash")).containsExactly("new=new", "old=old").inOrder();
    assertThat(readRemoteHits(cache, "missing_hash")).isEmpty();
  }

  @Test
  public void writeRemoteHit_replacesTheHitWithTheSameKey() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "key", "old".getBytes(UTF_8));
    cache.writeRemoteHit("hash", "key", "new".getBytes(UTF_8));

    assertThat(readRemoteHits(cache, "hash")).containsExactly("key=new");
  }

  @Test
  public void deleteRemoteHit_deletesOnlyTheHitWithTheKey() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "lost", "lost".getBytes(UTF_8));
    cache.writeRemoteHit("hash", "kept", "kept".getBytes(UTF_8));

    cache.deleteRemoteHit("hash", "lost");
    cache.deleteRemoteHit("hash", "lost");
    cache.deleteRemoteHit("missing_hash", "lost");

    assertThat(readRemoteHits(cache, "hash")).containsExactly("kept=kept");
  }

  @Test
  public void updateRemoteHit_replacesOnlyAnExistingHit() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "kept", "kept".getBytes(UTF_8));
    cache.writeRemoteHit("hash", "updated", "old".getBytes(UTF_8));

    cache.updateRemoteHit("hash", "kept", hit -> null);
    cache.updateRemoteHit(
        "hash", "updated", hit -> (new String(hit, UTF_8) + "+new").getBytes(UTF_8));
    cache.updateRemoteHit("hash", "missing", hit -> "new".getBytes(UTF_8));
    cache.updateRemoteHit("missing_hash", "missing", hit -> "new".getBytes(UTF_8));

    assertThat(readRemoteHits(cache, "hash")).containsExactly("updated=old+new", "kept=kept");
    assertThat(readRemoteHits(cache, "missing_hash")).isEmpty();
  }

  @Test
  public void updateRemoteHit_hitDeletedDuringTheUpdate_staysDeleted() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "key", "old".getBytes(UTF_8));
    var deleteFailure = new AtomicReference<IOException>();
    var deleter =
        new Thread(
            () -> {
              try {
                cache.deleteRemoteHit("hash", "key");
              } catch (IOException e) {
                deleteFailure.set(e);
              }
            });

    cache.updateRemoteHit(
        "hash",
        "key",
        hit -> {
          deleter.start();
          // The delete waits for the update. Without that, it would finish meanwhile and the
          // update would bring the hit back.
          try {
            deleter.join(200);
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          return "new".getBytes(UTF_8);
        });
    deleter.join();

    assertThat(deleteFailure.get()).isNull();
    assertThat(readRemoteHits(cache, "hash")).isEmpty();
  }

  @Test
  public void deleteRemoteHit_waitsForTheChangeOfAnotherServer() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.writeRemoteHit("hash", "key", "old".getBytes(UTF_8));
    var deleteFailure = new AtomicReference<IOException>();
    var deleter =
        new Thread(
            () -> {
              try {
                cache.deleteRemoteHit("hash", "key");
              } catch (IOException e) {
                deleteFailure.set(e);
              }
            });

    try (var otherServer =
        ExternalFileSystemLock.getExclusive(
            root(cachePath).getChild(LocalRepoContentsCache.REMOTE_HITS_LOCK))) {
      deleter.start();
      deleter.join(200);
      assertThat(deleter.isAlive()).isTrue();
      // The other server replaces the hit, as it does when it adds the contents of read files.
      FileSystemUtils.writeContent(
          root(cachePath).getRelative("hash/key.remote_hit"), "new".getBytes(UTF_8));
    }
    deleter.join();

    assertThat(deleteFailure.get()).isNull();
    assertThat(readRemoteHits(cache, "hash")).isEmpty();
  }

  @Test
  public void gc_deletesOldStoredRemoteHits() throws Exception {
    var cache = newCache(newCachePath());
    cache.writeRemoteHit("hash", "old", "old".getBytes(UTF_8));
    cache.writeRemoteHit("hash", "new", "new".getBytes(UTF_8));
    cache.getEntriesPath().getRelative("hash/old.remote_hit").setLastModifiedTime(1);

    cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(readRemoteHits(cache, "hash")).containsExactly("new=new");
  }

  @Test
  public void gc_waitsForTheRemoteHitChangeOfAnotherServer() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.writeRemoteHit("hash", "key", "old".getBytes(UTF_8));
    cache.getEntriesPath().getRelative("hash/key.remote_hit").setLastModifiedTime(1);
    var gcFailure = new AtomicReference<Exception>();
    var gc =
        new Thread(
            () -> {
              try {
                cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();
              } catch (Exception e) {
                gcFailure.set(e);
              }
            });

    try (var otherServer =
        ExternalFileSystemLock.getExclusive(
            root(cachePath).getChild(LocalRepoContentsCache.REMOTE_HITS_LOCK))) {
      gc.start();
      gc.join(200);
      assertThat(gc.isAlive()).isTrue();
      assertThat(readRemoteHits(cache, "hash")).containsExactly("key=old");
      FileSystemUtils.writeContent(
          root(cachePath).getRelative("hash/key.remote_hit"), "new".getBytes(UTF_8));
    }
    gc.join();

    assertThat(gcFailure.get()).isNull();
    assertThat(readRemoteHits(cache, "hash")).containsExactly("key=new");
  }

  @Test
  public void forgetRemoteHit_dropsTheHitOfARepoFetchedAgain() throws Exception {
    var cache = newCache(newCachePath());
    cache.recordRemoteHit("repo", "hash");
    cache.recordRemoteHit("other", "other_hash");

    cache.forgetRemoteHit("repo");

    assertThat(cache.getRemoteHitsReadFromDisk(repoName -> true))
        .containsExactly("other", "other_hash");
  }

  @Test
  public void recordRemoteHit_forgetsARepoMovedIntoTheCache() throws Exception {
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);
    var cache = newCache(outputBase, /* readOnly= */ false);
    cache.recordRemoteHit("repo", "hash");

    var unused = moveToCache(cache, outputBase, new StoredEventHandler());

    assertThat(cache.getRemoteHitsReadFromDisk(repoName -> true)).isEmpty();
  }

  /** Returns the stored hits as {@code key=contents}. */
  private static ImmutableList<String> readRemoteHits(
      LocalRepoContentsCache cache, String predeclaredInputHash) {
    return cache.readRemoteHits(predeclaredInputHash).entrySet().stream()
        .map(keyAndHit -> keyAndHit.getKey() + "=" + new String(keyAndHit.getValue(), UTF_8))
        .collect(toImmutableList());
  }

  private static void copyToCache(LocalRepoContentsCache cache, Path outputBase)
      throws IOException {
    cache.copyToCache(
        "repo",
        outputBase.getRelative("external/repo"),
        outputBase.getRelative("external/@repo.marker"),
        "hash",
        new StoredEventHandler());
  }

  @Test
  public void copyToCache_addsAnEntryAndLeavesTheRepo() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    repoDir.getChild("link").createSymbolicLink(PathFragment.create("sub/data"));
    var cache = newCache(outputBase, /* readOnly= */ false);

    copyToCache(cache, outputBase);

    assertThat(repoDir.isDirectory(Symlinks.NOFOLLOW)).isTrue();
    assertThat(FileSystemUtils.readContentAsLatin1(repoDir.getRelative("sub/data")))
        .isEqualTo("data".toCharArray());
    assertThat(outputBase.getRelative("external/@repo.marker").exists()).isTrue();
    var entry = cache.getCandidateRepos("hash").get(0);
    assertThat(FileSystemUtils.readContentAsLatin1(entry.recordedInputsFile()))
        .isEqualTo("inputs".toCharArray());
    Path contentsDir = entry.contentsDir();
    assertThat(contentsDir.getChild("BUILD").exists()).isTrue();
    assertThat(contentsDir.getChild("tool.sh").isExecutable()).isTrue();
    assertThat(contentsDir.getChild("link").readSymbolicLink())
        .isEqualTo(PathFragment.create("sub/data"));
    // Hard linked rather than copied.
    FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), "same");
    assertThat(FileSystemUtils.readContentAsLatin1(contentsDir.getRelative("sub/data")))
        .isEqualTo("same".toCharArray());
  }

  @Test
  public void copyToCache_leavesTheEntryToGarbageCollection() throws Exception {
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);
    var cache = newCache(outputBase, /* readOnly= */ false);
    copyToCache(cache, outputBase);
    var entry = cache.getCandidateRepos("hash").get(0);
    entry.recordedInputsFile().setLastModifiedTime(1);

    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(entry.contentsDir().exists()).isFalse();
    assertThat(outputBase.getRelative("external/repo/sub/data").exists()).isTrue();
  }

  @Test
  public void copyToCache_readOnly_leavesTheRepoWritable() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    var cache = newCache(outputBase, /* readOnly= */ true);

    copyToCache(cache, outputBase);

    Path contentsDir = cache.getCandidateRepos("hash").get(0).contentsDir();
    assertThat(contentsDir.isWritable()).isFalse();
    assertThat(contentsDir.getChild("sub").isWritable()).isFalse();
    assertThat(repoDir.isWritable()).isTrue();
    assertThat(repoDir.getChild("sub").isWritable()).isTrue();
    assertThat(repoDir.getRelative("sub/data").isWritable()).isTrue();
  }

  @Test
  public void reacquireReleasedEntries_keepsTheEntriesUntilTheNextCommandEnds() throws Exception {
    var cachePath = newCachePath();
    var repo = addRepo(cachePath, "hash", "repo");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    hit(cache, "repo", "hash", repo);
    cache.releaseEntries();

    assertThat(cache.reacquireReleasedEntries()).isEmpty();
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(repo.exists()).isTrue();
    // The next command analyzes a target that depends on it.
    cache.setCommandAnalyzes(true);
    cache.refreshEntriesUsedBy("repo"::equals);
    assertThat(recordedInputsMtime(repo)).isGreaterThan(1);
  }

  @Test
  public void reacquireReleasedEntries_locksTheEntriesAnalysisUsedAgain() throws Exception {
    var cachePath = newCachePath();
    var repo = addRepo(cachePath, "hash", "repo");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(true);
    hit(cache, "repo", "hash", repo);
    cache.releaseEntries();

    assertThat(cache.reacquireReleasedEntries()).isEmpty();
    repo.replaceName("repo" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX).setLastModifiedTime(1);
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void reacquireReleasedEntries_reportsTheReposWhoseEntryWasCollected() throws Exception {
    var cachePath = newCachePath();
    var collected = addRepo(cachePath, "hash", "collected");
    var kept = addRepo(cachePath, "hash", "kept");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    hit(cache, "collected_repo", "hash", collected);
    hit(cache, "kept_repo", "hash", kept);
    cache.releaseEntries();
    // Another server's garbage collection runs between the commands of this one.
    try (var usedByServer =
        ExternalFileSystemLock.getShared(root(cachePath).getRelative("hash/kept.lock"))) {
      newCache(cachePath).createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();
    }

    assertThat(cache.reacquireReleasedEntries()).containsExactly("collected_repo");
    assertThat(root(cachePath).getRelative("hash/collected.lock").exists()).isFalse();
    cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();
    assertThat(kept.exists()).isTrue();
  }

  @Test
  public void gc_toleratesEntriesDeletedByAnotherGc() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var vanishing = addRepo(cachePath, "first", "vanishing");
    var renamedAway = addRepo(cachePath, "first", "renamed");
    var ordinary = addRepo(cachePath, "second", "ordinary");
    var vanishingInputs =
        vanishing.getParentDirectory().getChild("vanishing.recorded_inputs").asFragment();
    // Another server's GC deletes the first entry after this one listed it, and the second one
    // after this one took its lock.
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(vanishingInputs)) {
                throw new FileNotFoundException("deleted by another GC");
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getLastModifiedTime(any(), anyBoolean());
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(renamedAway.asFragment())) {
                throw new FileNotFoundException("deleted by another GC");
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .renameTo(any(), any());

    newCache(cachePath).createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(ordinary.exists()).isFalse();
  }

  private static Path addSizedRepo(Path cachePath, String hash, int size, long mtimeMillis)
      throws IOException {
    var repo = addRepo(cachePath, hash, "repo");
    FileSystemUtils.writeContent(repo.getRelative("data"), new byte[size]);
    repo.getParentDirectory()
        .getRelative("repo" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTime(mtimeMillis);
    return repo;
  }

  @Test
  public void gc_maxSizeDeletesLeastRecentlyUsedFirst() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    // Zero max age keeps entries of any age, so only the size limit applies.
    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeKeepsEntriesInUseAndDeletesTheNextOnes() throws Exception {
    var cachePath = newCachePath();
    var oldestInUse = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    try (var usedByServer =
        ExternalFileSystemLock.getShared(root(cachePath).getRelative("a/repo.lock"))) {
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();
    }

    // The oldest is in use, so the next oldest goes, which is enough.
    assertThat(oldestInUse.exists()).isTrue();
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
    // Another server's GC deletes the oldest entry while this one walks it.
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

    // The vanished entry is not counted, so one more must go to fit the limit.
    assertThat(kept.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  private static Path addSizedOldLayoutEntry(
      Path cachePath, String name, int size, long mtimeMillis) throws IOException {
    var repo = addOldLayoutEntry(cachePath, name, mtimeMillis);
    FileSystemUtils.writeContent(repo.getRelative("data"), new byte[size]);
    return repo;
  }

  @Test
  public void gc_maxSizeCountsAndDeletesOldLayoutEntries() throws Exception {
    var cachePath = newCachePath();
    var old = addSizedOldLayoutEntry(cachePath, "old", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(old.exists()).isFalse();
    assertThat(old.getParentDirectory().getRelative("old.recorded_inputs").exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeDeletesOldLayoutEntriesInLeastRecentlyUsedOrder() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var recentOld = addSizedOldLayoutEntry(cachePath, "recent", 1000, 300);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(recentOld.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeLeavesOutOldLayoutEntriesWhileAnOldServerRunsACommand() throws Exception {
    var cachePath = newCachePath();
    var old = addSizedOldLayoutEntry(cachePath, "old", 1000, 100);
    var oldest = addSizedRepo(cachePath, "a", 1000, 200);
    var middle = addSizedRepo(cachePath, "b", 1000, 300);
    var newest = addSizedRepo(cachePath, "c", 1000, 400);

    try (var command =
        ExternalFileSystemLock.getShared(cachePath.getRelative(LocalRepoContentsCache.LOCK_PATH))) {
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();
    }

    // The old entry can't be deleted, and no newer entry is deleted in its place.
    assertThat(old.exists()).isTrue();
    assertThat(old.getParentDirectory().getRelative("old.recorded_inputs").exists()).isTrue();
    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeKeepsAnOldLayoutEntryUsedSinceItWasMeasured() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var touched = addSizedOldLayoutEntry(cachePath, "touched", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    var touchedInputs =
        touched.getParentDirectory().getChild("touched.recorded_inputs").asFragment();
    var reads = new AtomicInteger();
    // An old server uses the entry after it was measured.
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(touchedInputs) && reads.incrementAndGet() > 1) {
                return 150L;
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getLastModifiedTime(any(), anyBoolean());

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(touched.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  /** Claims the enforcement of the size limit at the end of a command, and runs it if due. */
  private static void enforceMaxSizeIfDue(LocalRepoContentsCache cache, long maxSize, Instant now)
      throws Exception {
    var enforcement = cache.claimMaxSizeEnforcementIfDue(maxSize, now);
    if (enforcement != null) {
      enforcement.run();
    }
  }

  @Test
  public void enforceMaxSizeIfDue_limitsTheSizeWithoutTheIdleTask() throws Exception {
    var cachePath = newCachePath();
    var old = addSizedOldLayoutEntry(cachePath, "old", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    enforceMaxSizeIfDue(newCache(cachePath), 1500, Instant.now());

    assertThat(old.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void enforceMaxSizeIfDue_measuresAtMostOncePerInterval() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    var now = Instant.now();
    enforceMaxSizeIfDue(cache, 1500, now);
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);

    assertThat(cache.claimMaxSizeEnforcementIfDue(1500, now)).isNull();

    enforceMaxSizeIfDue(
        cache, 1500, now.plus(LocalRepoContentsCache.SIZE_CHECK_INTERVAL).plusSeconds(60));

    assertThat(oldest.exists()).isFalse();
  }

  @Test
  public void enforceMaxSizeIfDue_waitsAfterTheIdleTaskLimitedTheSize() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();
    addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);

    assertThat(cache.claimMaxSizeEnforcementIfDue(1500, Instant.now())).isNull();
  }

  @Test
  public void enforceMaxSizeIfDue_keepsEntriesInUse() throws Exception {
    var cachePath = newCachePath();
    var oldestInUse = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    try (var usedByServer =
        ExternalFileSystemLock.getShared(root(cachePath).getRelative("a/repo.lock"))) {
      enforceMaxSizeIfDue(newCache(cachePath), 2500, Instant.now());
    }

    assertThat(oldestInUse.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_doesNothingWithoutMaxSize() throws Exception {
    var cachePath = newCachePath();
    addSizedRepo(cachePath, "a", 1000, 100);

    assertThat(newCache(cachePath).claimMaxSizeEnforcementIfDue(0, Instant.now())).isNull();
  }

  @Test
  public void enforceMaxSizeIfDue_runsWhileThisProcessRunsTheNextCommand() throws Exception {
    var cachePath = newCachePath();
    var oldestInUse = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    var cache = newCache(cachePath);
    var enforcement = cache.claimMaxSizeEnforcementIfDue(2500, Instant.now());
    // The next command has started and uses the oldest entry.
    cache.acquireSharedLock();
    assertThat(cache.useEntry("repo", candidate(cache, "a", oldestInUse))).isTrue();

    enforcement.run();

    assertThat(cache.holdsSharedLock()).isTrue();
    assertThat(oldestInUse.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
    cache.releaseSharedLock();
  }

  @Test
  public void enforceMaxSizeIfDue_limitsTheCacheOfTheCommandThatClaimedIt() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var newest = addSizedRepo(cachePath, "b", 1000, 200);
    var otherCachePath = newCachePath();
    var otherOldest = addSizedRepo(otherCachePath, "a", 1000, 100);
    var otherNewest = addSizedRepo(otherCachePath, "b", 1000, 200);
    var cache = newCache(cachePath);
    var enforcement = cache.claimMaxSizeEnforcementIfDue(1500, Instant.now());
    // The next command uses another cache.
    cache.setPath(otherCachePath);

    enforcement.run();

    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertThat(otherOldest.exists()).isTrue();
    assertThat(otherNewest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeKeepsEntriesUsedRecently() throws Exception {
    var cachePath = newCachePath();
    long now = System.currentTimeMillis();
    var old = addSizedRepo(cachePath, "a", 1000, now - Duration.ofHours(4).toMillis());
    var recent = addSizedRepo(cachePath, "b", 1000, now - Duration.ofHours(2).toMillis());
    var newest = addSizedRepo(cachePath, "c", 1000, now);
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 0);

    cache.createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    // Still over the limit, but deleting recent entries would only have them fetched again.
    assertThat(old.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_keepsEntriesUsedRecently() throws Exception {
    var cachePath = newCachePath();
    var now = Instant.now();
    var old = addSizedRepo(cachePath, "a", 1000, now.minus(Duration.ofHours(4)).toEpochMilli());
    var recent =
        addSizedRepo(cachePath, "b", 1000, now.minus(Duration.ofHours(2)).toEpochMilli());
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 0);

    enforceMaxSizeIfDue(cache, 500, now);

    assertThat(old.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
  }

  /** Reports as free space 1000 bytes for every repo of {@code repos} that no longer exists. */
  private static void freeSpaceIsDeletedRepos(LocalRepoContentsCache cache, Path... repos) {
    cache.setUsableSpaceForTesting(
        dir -> 1000L * Arrays.stream(repos).filter(repo -> !repo.exists()).count());
  }

  @Test
  public void gc_lowDiskDeletesRecentEntriesUntilEnoughIsFree() throws Exception {
    var cachePath = newCachePath();
    long now = System.currentTimeMillis();
    var oldest = addSizedRepo(cachePath, "a", 1000, now - 2000);
    var middle = addSizedRepo(cachePath, "b", 1000, now - 1000);
    var newest = addSizedRepo(cachePath, "c", 1000, now);
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 1500);
    freeSpaceIsDeletedRepos(cache, oldest, middle, newest);

    // No size limit: only the free space of the disk decides.
    cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
  }

  @Test
  public void gc_lowDiskKeepsEntriesInUse() throws Exception {
    var cachePath = newCachePath();
    long now = System.currentTimeMillis();
    var oldestInUse = addSizedRepo(cachePath, "a", 1000, now - 2000);
    var middle = addSizedRepo(cachePath, "b", 1000, now - 1000);
    var newest = addSizedRepo(cachePath, "c", 1000, now);
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 1000);
    freeSpaceIsDeletedRepos(cache, oldestInUse, middle, newest);

    try (var usedByServer =
        ExternalFileSystemLock.getShared(root(cachePath).getRelative("a/repo.lock"))) {
      cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();
    }

    assertThat(oldestInUse.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_enoughFreeSpaceKeepsEntriesWithoutMaxSize() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 1000);
    cache.setUsableSpaceForTesting(dir -> 1000);

    cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_lowDiskFreesSpaceWithinAMinute() throws Exception {
    var cachePath = newCachePath();
    var now = Instant.now();
    var cache = newCache(cachePath);
    enforceMaxSizeIfDue(cache, 1_000_000, now);
    cache.setRetention(Duration.ofHours(3), 1000);
    var oldest = addSizedRepo(cachePath, "a", 1000, now.toEpochMilli() - 1000);
    var newest = addSizedRepo(cachePath, "b", 1000, now.toEpochMilli());
    freeSpaceIsDeletedRepos(cache, oldest, newest);

    assertThat(cache.claimMaxSizeEnforcementIfDue(1_000_000, now.plusSeconds(30))).isNull();
    assertThat(oldest.exists()).isTrue();

    enforceMaxSizeIfDue(cache, 1_000_000, now.plusSeconds(90));

    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_doesNothingWithoutMaxSizeWhileEnoughIsFree() throws Exception {
    var cachePath = newCachePath();
    addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    cache.setRetention(Duration.ofHours(3), 1000);
    cache.setUsableSpaceForTesting(dir -> 1000);

    assertThat(cache.claimMaxSizeEnforcementIfDue(0, Instant.now())).isNull();
  }

  @Test
  public void gc_removesTheDirectoryOfAHashWhoseLastEntryItDeletes() throws Exception {
    var cachePath = newCachePath();
    var old = addRepo(cachePath, "first", "old");
    var kept = addRepo(cachePath, "second", "kept");
    kept.getParentDirectory()
        .getChild("kept" + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTime(Path.NOW_SENTINEL_TIME);

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(old.getParentDirectory().exists()).isFalse();
    assertThat(kept.exists()).isTrue();
  }

  @Test
  public void gc_removesEmptyDirectoriesThatEarlierCollectionsLeftBehind() throws Exception {
    var cachePath = newCachePath();
    var empty = root(cachePath).getChild("empty");
    empty.createDirectoryAndParents();
    // A server found the entry deleted after creating its lock file.
    var withOrphanLock = root(cachePath).getChild("orphan-lock");
    withOrphanLock.createDirectoryAndParents();
    FileSystemUtils.touchFile(withOrphanLock.getChild("gone.lock"));
    withOrphanLock.getChild("gone.lock").setLastModifiedTime(1);
    // A server is about to move a repo into the cache.
    var withNewLock = root(cachePath).getChild("new-lock");
    withNewLock.createDirectoryAndParents();
    FileSystemUtils.touchFile(withNewLock.getChild("new.lock"));
    var used = addRepo(cachePath, "used", "repo");

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(empty.exists()).isFalse();
    assertThat(withOrphanLock.exists()).isFalse();
    assertThat(withNewLock.getChild("new.lock").exists()).isTrue();
    assertThat(used.exists()).isTrue();
  }

  @Test
  public void gc_toleratesAHashDirectoryRemovedByAnotherGc() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var removed = root(cachePath).getChild("removed");
    removed.createDirectoryAndParents();
    var old = addRepo(cachePath, "second", "old");
    // Another server's GC removes the empty directory after this one listed it.
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(removed.asFragment())) {
                removed.delete();
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getDirectoryEntries(any());

    newCache(cachePath).createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO).run();

    assertThat(old.getParentDirectory().exists()).isFalse();
  }

  @Test
  public void enforceMaxSizeIfDue_removesTheDirectoryOfAHashWhoseLastEntryItDeletes()
      throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var newest = addSizedRepo(cachePath, "b", 1000, 200);

    enforceMaxSizeIfDue(newCache(cachePath), 1500, Instant.now());

    assertThat(oldest.getParentDirectory().exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_toleratesAHashDirectoryRemovedByAnotherGc() throws Exception {
    var fileSystem = spy(new JavaIoFileSystem(DigestHashFunction.SHA256));
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var removed = root(cachePath).getChild("removed");
    removed.createDirectoryAndParents();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var newest = addSizedRepo(cachePath, "b", 1000, 200);
    // Another server's GC removes the empty directory after this one listed it.
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(removed.asFragment())) {
                removed.delete();
              }
              return invocation.callRealMethod();
            })
        .when(fileSystem)
        .getDirectoryEntries(any());

    enforceMaxSizeIfDue(newCache(cachePath), 1500, Instant.now());

    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void moveToCache_createsTheEntryDirectoryAgainIfAnotherGcRemovesIt() throws Exception {
    var removals = new AtomicInteger();
    var otherServerGc = new AtomicReference<IdleTask>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createDirectoryAndParents(PathFragment path) throws IOException {
            super.createDirectoryAndParents(path);
            // Another server's GC removes the entry directory right after each of the first two
            // times it is created, the second of which is right before its lock file is.
            if (path.getBaseName().equals("hash") && removals.get() < 2) {
              try {
                otherServerGc.get().run();
              } catch (InterruptedException | IdleTaskException e) {
                throw new IOException(e);
              }
              if (!getIoFile(path).exists()) {
                removals.incrementAndGet();
              }
            }
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path repoDir = addFetchedRepo(outputBase);
    otherServerGc.set(
        newCache(outputBase.getChild("cache")).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO));
    var cache = newCache(outputBase, /* readOnly= */ false);

    var entry = moveToCache(cache, outputBase, new StoredEventHandler());

    assertThat(removals.get()).isEqualTo(2);
    assertThat(entry.recordedInputsFile().exists()).isTrue();
    assertThat(repoDir.isSymbolicLink()).isTrue();
    assertThat(FileSystemUtils.readContentAsLatin1(repoDir.getRelative("sub/data")))
        .isEqualTo("data".toCharArray());
  }
}
