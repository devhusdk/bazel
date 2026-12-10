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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assume.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

  @Test
  public void enforceMaxSizeIfDue_limitsTheSizeWithoutTheIdleTask() throws Exception {
    var cachePath = newCachePath();
    var old = addSizedOldLayoutEntry(cachePath, "old", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).enforceMaxSizeIfDue(1500, Instant.now());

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
    cache.enforceMaxSizeIfDue(1500, now);
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);

    cache.enforceMaxSizeIfDue(1500, now);

    assertThat(oldest.exists()).isTrue();

    cache.enforceMaxSizeIfDue(
        1500, now.plus(LocalRepoContentsCache.SIZE_CHECK_INTERVAL).plusSeconds(60));

    assertThat(oldest.exists()).isFalse();
  }

  @Test
  public void enforceMaxSizeIfDue_waitsAfterTheIdleTaskLimitedTheSize() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);

    cache.enforceMaxSizeIfDue(1500, Instant.now());

    assertThat(oldest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_keepsEntriesInUse() throws Exception {
    var cachePath = newCachePath();
    var oldestInUse = addSizedRepo(cachePath, "a", 1000, 100);
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    try (var usedByServer =
        ExternalFileSystemLock.getShared(root(cachePath).getRelative("a/repo.lock"))) {
      newCache(cachePath).enforceMaxSizeIfDue(2500, Instant.now());
    }

    assertThat(oldestInUse.exists()).isTrue();
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void enforceMaxSizeIfDue_doesNothingWithoutMaxSize() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    newCache(cachePath).enforceMaxSizeIfDue(0, Instant.now());

    assertThat(repo.exists()).isTrue();
  }
}
