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
import static java.util.Comparator.comparingLong;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Range;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.CandidateRepo;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.LinkedEntry;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.UsableSpace;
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
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileAccessException;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.JavaIoFileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.lib.vfs.util.FileSystems;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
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

  /** Like {@link #newCachePath}, but the repos can't be listed while {@code isUnreadable}. */
  private static Path newCachePathWithUnreadableRepos(AtomicBoolean isUnreadable)
      throws IOException {
    return TestUtils.createUniqueTmpDir(
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            if (isUnreadable.get() && path.getBaseName().equals("external")) {
              // As on Windows.
              throw new FileNotFoundException(path + " (Access is denied)");
            }
            return super.getDirectoryEntries(path);
          }
        });
  }

  private static LocalRepoContentsCache newCache(Path cachePath) {
    var cache = new LocalRepoContentsCache();
    cache.setPath(cachePath);
    if (cachePath != null) {
      cache.setExternalRepoDir(externalRepoDir(cachePath));
    }
    return cache;
  }

  private static Path externalRepoDir(Path cachePath) {
    return cachePath.getChild("external");
  }

  /** Links a repo to an entry, as an earlier server with the same output base did. */
  private static Path linkRepo(Path cachePath, String repoName, Path target) throws IOException {
    Path repo = externalRepoDir(cachePath).getChild(repoName);
    externalRepoDir(cachePath).createDirectoryAndParents();
    repo.createSymbolicLink(target);
    return repo;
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
  public void gc_deletesContentsWithoutRecordedInputs() throws Exception {
    Path cachePath = newCachePath();
    Path entryDir = cachePath.getChild(hash('a'));
    // Left behind by a GC that deleted the recorded inputs file, but couldn't move the read-only
    // directory to the trash.
    Path orphan =
        addContents(entryDir.getChild(uuid()), /* readOnly= */ OS.getCurrent() != OS.WINDOWS);
    orphan.setLastModifiedTimeNanos(1);
    // Left behind just now by a server that died while it moved a repo into the cache.
    Path recentOrphan = addContents(entryDir.getChild(uuid()), /* readOnly= */ false);
    String usedName = uuid();
    Path used = addContents(entryDir.getChild(usedName), /* readOnly= */ false);
    used.setLastModifiedTimeNanos(1);
    FileSystemUtils.writeContentAsLatin1(entryDir.getChild(usedName + ".recorded_inputs"), "");

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(orphan.exists()).isFalse();
    assertThat(recentOrphan.exists()).isFalse();
    assertThat(used.exists()).isTrue();
    assertTrashIsEmpty(cachePath);
  }

  /** Root can read and write files and directories regardless of their permissions. */
  private static void assumeNotRoot() {
    assumeFalse(System.getProperty("user.name").equals("root"));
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

  private static LocalRepoContentsCache.CandidateRepo moveToCache(
      Path outputBase, boolean readOnly, StoredEventHandler eventHandler)
      throws IOException, InterruptedException {
    var cache = newCache(outputBase.getChild("cache"));
    cache.setReadOnly(readOnly);
    return cache.moveToCache(
        "repo",
        outputBase.getRelative("external/repo"),
        outputBase.getRelative("external/@repo.marker"),
        hash('a'),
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

    Path contentsDir = moveToCache(outputBase, /* readOnly= */ true, eventHandler).contentsDir();

    assertThat(eventHandler.getEvents()).isEmpty();
    assertThat(repoDir.isSymbolicLink()).isTrue();
    assertThat(contentsDir.isWritable()).isFalse();
    assertThat(contentsDir.getChild("sub").isWritable()).isFalse();
    assertThat(contentsDir.getChild("BUILD").isWritable()).isFalse();
    assertThat(contentsDir.getRelative("sub/data").isWritable()).isFalse();
    assertThat(contentsDir.getChild("tool.sh").isWritable()).isFalse();
    assertThat(contentsDir.getChild("tool.sh").isExecutable()).isTrue();
    assertThat(FileSystemUtils.readContent(repoDir.getRelative("sub/data"), ISO_8859_1))
        .isEqualTo("data");
  }

  @Test
  public void moveToCache_readOnly_clearsTheWriteBitsOfGroupAndOthers() throws Exception {
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path outputBase = newCachePath();
    makeWritableByAll(addFetchedRepo(outputBase));
    var eventHandler = new StoredEventHandler();

    Path contentsDir = moveToCache(outputBase, /* readOnly= */ true, eventHandler).contentsDir();

    assertThat(eventHandler.getEvents()).isEmpty();
    assertThat(getMode(contentsDir)).isEqualTo(0555);
    assertThat(getMode(contentsDir.getChild("sub"))).isEqualTo(0555);
    assertThat(getMode(contentsDir.getChild("BUILD"))).isEqualTo(0444);
    assertThat(getMode(contentsDir.getRelative("sub/data"))).isEqualTo(0444);
    assertThat(getMode(contentsDir.getChild("tool.sh"))).isEqualTo(0555);
  }

  @Test
  public void readOnlyWithoutUnixPermissions_usesWritableEntries() throws Exception {
    // Its paths have no java.nio.file.Path, so there are no Unix permissions or link counts, as on
    // Windows.
    var fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    Path cachePath = fs.getPath("/cache");
    Path recordedInputsFile =
        root(cachePath).getRelative(hash('a') + "/" + uuid() + ".recorded_inputs");
    recordedInputsFile.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(recordedInputsFile, "inputs");
    var cache = newCache(cachePath);
    cache.setReadOnly(true);

    // The same entries as without the flag, so turning it on doesn't refetch repos.
    assertThat(cache.getCandidateRepos(hash('a'))).hasSize(1);
  }

  @Test
  public void moveToCache_notReadOnly_leavesEntryWritable() throws Exception {
    Path outputBase = newCachePath();
    addFetchedRepo(outputBase);

    Path contentsDir =
        moveToCache(outputBase, /* readOnly= */ false, new StoredEventHandler()).contentsDir();

    assertThat(contentsDir.isWritable()).isTrue();
    assertThat(contentsDir.getRelative("sub/data").isWritable()).isTrue();
  }

  @Test
  public void moveToCache_readOnlyAndWritableEntriesAreSeparate() throws Exception {
    // Without Unix permissions, as on Windows, there are no read-only entries.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path root = newCachePath();
    Path cachePath = root.getChild("cache");
    var readOnlyCache = newCache(cachePath);
    readOnlyCache.setReadOnly(true);
    var writableCache = newCache(cachePath);
    Path readOnlyOutputBase = root.getChild("read_only_output_base");
    addFetchedRepo(readOnlyOutputBase);
    Path writableOutputBase = root.getChild("writable_output_base");
    addFetchedRepo(writableOutputBase);

    var readOnlyEntry =
        readOnlyCache.moveToCache(
            "repo",
            readOnlyOutputBase.getRelative("external/repo"),
            readOnlyOutputBase.getRelative("external/@repo.marker"),
            hash('a'),
            new StoredEventHandler());
    // A workspace without the flag doesn't see the read-only entry, so it fetches the repo and
    // adds a writable entry.
    assertThat(writableCache.getCandidateRepos(hash('a'))).isEmpty();
    var writableEntry =
        writableCache.moveToCache(
            "repo",
            writableOutputBase.getRelative("external/repo"),
            writableOutputBase.getRelative("external/@repo.marker"),
            hash('a'),
            new StoredEventHandler());

    assertThat(readOnlyCache.getCandidateRepos(hash('a'))).containsExactly(readOnlyEntry);
    assertThat(writableCache.getCandidateRepos(hash('a'))).containsExactly(writableEntry);
    assertThat(writableEntry.contentsDir().isWritable()).isTrue();
    assertThat(writableEntry.contentsDir().getRelative("sub/data").isWritable()).isTrue();

    // GC deletes both, including the read-only one.
    readOnlyEntry.recordedInputsFile().setLastModifiedTimeNanos(1);
    writableEntry.recordedInputsFile().setLastModifiedTimeNanos(1);
    writableCache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(readOnlyEntry.contentsDir().exists()).isFalse();
    assertThat(writableEntry.contentsDir().exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void isLinkedToEntryWithOtherReadOnlySetting() throws Exception {
    // Without Unix permissions, as on Windows, there are no read-only entries.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    var cache = newCache(outputBase.getChild("cache"));
    cache.setReadOnly(true);

    assertThat(cache.isLinkedToEntryWithOtherReadOnlySetting(repoDir, hash('a'))).isFalse();
    cache.moveToCache(
        "repo",
        repoDir,
        outputBase.getRelative("external/@repo.marker"),
        hash('a'),
        new StoredEventHandler());

    assertThat(cache.isLinkedToEntryWithOtherReadOnlySetting(repoDir, hash('a'))).isFalse();
    assertThat(cache.isLinkedToEntryWithOtherReadOnlySetting(repoDir, hash('b'))).isFalse();
    cache.setReadOnly(false);
    assertThat(cache.isLinkedToEntryWithOtherReadOnlySetting(repoDir, hash('a'))).isTrue();
    assertThat(cache.isLinkedToEntryWithOtherReadOnlySetting(repoDir, hash('b'))).isFalse();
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
        moveToCache(outputBase, /* readOnly= */ true, new StoredEventHandler()).contentsDir();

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
        moveToCache(outputBase, /* readOnly= */ true, new StoredEventHandler()).contentsDir();

    assertThat(downloadCacheFile.isWritable()).isTrue();
    assertThat(contentsDir.getChild("downloaded").isWritable()).isTrue();
    assertThat(FileSystemUtils.readContent(contentsDir.getChild("downloaded"), ISO_8859_1))
        .isEqualTo("downloaded");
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
    makeWritableByAll(repoDir);
    var eventHandler = new StoredEventHandler();

    var entry = moveToCache(outputBase, /* readOnly= */ true, eventHandler);

    Path contentsDir = entry.contentsDir();
    assertThat(entry.recordedInputsFile().exists()).isTrue();
    assertThat(repoDir.isSymbolicLink()).isTrue();
    assertThat(contentsDir.isWritable()).isTrue();
    assertThat(getMode(contentsDir.getChild("sub"))).isEqualTo(0777);
    assertThat(getMode(contentsDir.getChild("BUILD"))).isEqualTo(0666);
    assertThat(getMode(contentsDir.getRelative("sub/data"))).isEqualTo(0666);
    assertThat(getMode(contentsDir.getChild("tool.sh"))).isEqualTo(0777);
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
    var entry = moveToCache(outputBase, /* readOnly= */ true, new StoredEventHandler());
    Path contentsDir = entry.contentsDir();
    Path cachePath = outputBase.getChild("cache");
    // A GC that doesn't make the directory writable first deletes the recorded inputs file, and
    // then fails to move the directory to the trash, at least on Linux.
    entry.recordedInputsFile().delete();
    if (OS.getCurrent() == OS.LINUX) {
      Path trashDir = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
      assertThrows(IOException.class, () -> contentsDir.renameTo(trashDir.getChild("old-gc")));
    }
    contentsDir.setLastModifiedTimeNanos(1);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();

    assertThat(contentsDir.exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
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
    assertThat(stuckInputs.exists()).isTrue();
    assertThat(stuck2.exists()).isTrue();
    assertThat(orphan.exists()).isFalse();
    assertThat(old.exists()).isFalse();
    assertTrashIsEmpty(cachePath);
  }

  private static Path newCachePath() throws IOException {
    return TestUtils.createUniqueTmpDir(new JavaIoFileSystem(DigestHashFunction.SHA256));
  }

  private static CandidateRepo candidate(
      LocalRepoContentsCache cache, String hashLabel, Path repoDir)
      throws InterruptedException {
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

  /** Collects what the cache logs until it is closed, from {@link Level#INFO} on. */
  private static final class LogCapture extends Handler implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(LocalRepoContentsCache.class.getName());

    final List<LogRecord> records = new ArrayList<>();
    private final Level previousLevel = LOGGER.getLevel();

    LogCapture() {
      // The test suite turns off everything below warnings.
      LOGGER.setLevel(Level.INFO);
      LOGGER.addHandler(this);
    }

    @Override
    public void publish(LogRecord record) {
      records.add(record);
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
      LOGGER.removeHandler(this);
      LOGGER.setLevel(previousLevel);
    }
  }

  /**
   * Checks that an entry whose contents can't be moved is kept, retried by the next run and logged
   * as a warning only once, with the entries in the directory {@code entriesDir} returns for the
   * cache directory.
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
    Path entryDir = entriesDir.apply(cachePath).getChild(hash('a'));
    Path stuck = addContents(entryDir.getChild(stuckName), /* readOnly= */ false);
    Path stuckInputs = entryDir.getChild(stuckName + ".recorded_inputs");
    FileSystemUtils.writeContentAsLatin1(stuckInputs, "stuck");
    stuckInputs.setLastModifiedTimeNanos(1);
    try (var log = new LogCapture()) {
      var cache = newCache(cachePath);
      cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

      assertThat(stuckInputs.exists()).isTrue();
      assertThat(renames.get()).isEqualTo(1);

      cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

      assertThat(renames.get()).isEqualTo(2);
      assertThat(
              log.records.stream()
                  .filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue()))
          .hasSize(1);
      assertThat(stuck.exists()).isTrue();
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
    runGc(cache);

    assertThat(sharedLocksAcquired.get()).isEqualTo(2);
    assertThat(first.getParentDirectory().exists()).isFalse();
    assertThat(second.getParentDirectory().exists()).isFalse();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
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

    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();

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

  /** Returns a cache in which {@code name} can't be opened or listed, as on Windows. */
  private static Path newCachePathWithInaccessible(String name) throws IOException {
    return TestUtils.createUniqueTmpDir(
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            checkAccess(path);
            return super.getInputStream(path);
          }

          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            checkAccess(path);
            return super.getDirectoryEntries(path);
          }

          private void checkAccess(PathFragment path) throws IOException {
            if (path.getBaseName().equals(name)) {
              throw new FileNotFoundException(path + " (Access is denied)");
            }
          }
        });
  }

  @Test
  public void allLimits_keepTheEntriesOfALeaseThatCannotBeOpened() throws Exception {
    for (String inaccessible : ImmutableList.of("x.entries", LocalRepoContentsCache.LEASES_PATH)) {
      var cachePath = newCachePathWithInaccessible(inaccessible);
      var used = addSizedRepo(cachePath, "a", 1000, 100);
      leases(cachePath).createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");

      try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
        for (var task :
            ImmutableList.of(
                newCache(cachePath).createFreeSpaceIdleTask(Long.MAX_VALUE),
                newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 500, Duration.ZERO))) {
          try {
            task.run();
          } catch (IdleTaskException e) {
            assertThat(inaccessible).isEqualTo(LocalRepoContentsCache.LEASES_PATH);
          }
        }
      }

      assertThat(used.exists()).isTrue();
    }
  }

  @Test
  public void gc_collectsEntriesWhileACommandThatDeletedItsEntriesFileEnds() throws Exception {
    var cachePath = newCachePath();
    var unused = addRepo(cachePath, "first", "unused");
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      runGc(newCache(cachePath));
    }

    assertThat(unused.exists()).isFalse();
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
    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();

    runGc(cache);

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();

    cache.endCommand();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    runGc(cache);

    assertThat(used.exists()).isFalse();
  }

  @Test
  public void gc_keepsEntriesOfAHandedOverLeaseUntilNobodyLocksIt() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();
    var execLock = cache.handOverLeases().stream().collect(onlyElement());
    cache.endCommand();

    // This server still holds the lock.
    runGc(cache);

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
    assertThrows(
        IOException.class, () -> ExternalFileSystemLock.getExclusive(execLock.file()).close());

    // The client locks the file before this server releases it.
    try (var clientLock = ExternalFileSystemLock.getShared(execLock.file())) {
      execLock.release();
      runGc(cache);
      runGc(newCache(cachePath));

      assertThat(used.exists()).isTrue();
    }

    // The program has exited.
    runGc(cache);

    assertThat(used.exists()).isFalse();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void startCommand_worksWhileALeaseIsHandedOver() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var usedLater = addRepo(cachePath, "second", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();
    var execLock = cache.handOverLeases().stream().collect(onlyElement());
    cache.endCommand();

    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "second", usedLater))).isEmpty();
    runGc(cache);

    assertThat(used.exists()).isTrue();
    assertThat(usedLater.exists()).isTrue();

    cache.endCommand();
    runGc(cache);

    assertThat(used.exists()).isTrue();
    assertThat(usedLater.exists()).isFalse();
    execLock.release();
  }

  @Test
  public void handOverLeases_returnsNothingWithoutALease() throws Exception {
    assertThat(newCache(newCachePath()).handOverLeases()).isEmpty();
  }

  @Test
  public void startCommand_leasesEntriesLinkedInEarlierCommands() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.startCommand();
    var candidate = candidate(cache, "first", used);
    assertThat(cache.useEntry(candidate)).isEmpty();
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
    assertThat(cache.useEntry(candidate)).isEmpty();
    cache.recordHit("repo", candidate);
    cache.endCommand();

    // As BazelRepositoryModule does when --repo_contents_cache is set: the default path first.
    cache.setPath(otherPath);
    cache.setPath(cachePath);
    cache.startCommand();

    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    cache.endCommand();

    // A command with another cache leases the entry where it is.
    cache.setPath(otherPath);
    cache.startCommand();

    assertThat(leasedEntries(otherPath)).isEmpty();
    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    cache.endCommand();
    assertThat(leases(otherPath).getDirectoryEntries()).isEmpty();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();

    cache.setPath(null);
    cache.startCommand();
    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    cache.endCommand();

    // A cache that was deleted isn't created again.
    cachePath.deleteTree();
    cache.startCommand();
    cache.endCommand();
    assertThat(cachePath.exists()).isFalse();
  }

  @Test
  public void startCommand_ignoresAnEarlierCacheThatCannotBeLocked() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.recordHit("repo", candidate(cache, "first", used));
    // As in a read-only cache, but this also fails for root and on Windows.
    root(cachePath).getChild(LocalRepoContentsCache.LOCK_PATH).createDirectory();

    var otherPath = newCachePath();
    cache.setPath(otherPath);
    cache.startCommand();

    assertThat(leasedEntries(otherPath)).isEmpty();
    cache.endCommand();
  }

  @Test
  public void startCommand_leasesLinkedEntriesInTheCacheOfAnEarlierPath() throws Exception {
    var cachePath = newCachePath();
    var otherPath = newCachePath();
    var cache = newCache(cachePath);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();

    // Without --experimental_check_external_repository_files, Skyframe keeps the repo as it is.
    cache.setPath(otherPath);
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    cache.startCommand();

    assertThat(leasedEntries(otherPath)).isEmpty();
    assertThat(leasedEntries(cachePath)).containsExactly(id("hash", "repo"));
    cache.endCommand();
    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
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
  public void useLinkedEntry_rejectsAMissingEntryInAnotherCacheThatCannotBeLocked()
      throws Exception {
    var cachePath = newCachePath();
    var collected = addRepo(cachePath, "first", "collected");
    collected.deleteTree();
    root(cachePath).getChild(LocalRepoContentsCache.LOCK_PATH).createDirectory();
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("collected");
    link.createSymbolicLink(collected);
    var cache = newCache(newCachePath());
    cache.startCommand();

    assertThat(cache.useLinkedEntry("collected", link)).isEqualTo(LinkedEntry.UNUSABLE);
    cache.endCommand();
  }

  /** Another server that puts contents it set aside back before it releases the lock. */
  private static JavaIoFileSystem sharingInOtherServer(AtomicReference<Path> contents) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public void createDirectoryAndParents(PathFragment path) throws IOException {
        super.createDirectoryAndParents(path);
        // The first step of taking the lock.
        if (contents.get() != null && path.equals(entriesPathOf(contents.get()).asFragment())) {
          Path used = contents.getAndSet(null);
          aside(used).renameTo(used);
          stagedInputs(used).renameTo(recordedInputs(used));
        }
      }
    };
  }

  private static void setAside(Path used, AtomicReference<Path> contents) throws IOException {
    recordedInputs(used).renameTo(stagedInputs(used));
    used.renameTo(aside(used));
    contents.set(used);
  }

  @Test
  public void useLinkedEntryWithoutFetching_waitsForGcThatSetTheContentsAside() throws Exception {
    var contents = new AtomicReference<Path>();
    var cachePath = TestUtils.createUniqueTmpDir(sharingInOtherServer(contents));
    var used = addRepo(cachePath, "first", "used");
    var link = linkRepo(cachePath, "repo", used);
    var cache = newCache(cachePath);
    cache.startCommand();
    setAside(used, contents);

    assertThat(cache.useLinkedEntryWithoutFetching("repo", link)).isTrue();

    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    cache.endCommand();
  }

  @Test
  public void getCandidateRepos_waitsForGcThatSetTheRecordedInputsAside() throws Exception {
    var contents = new AtomicReference<Path>();
    var cachePath = TestUtils.createUniqueTmpDir(sharingInOtherServer(contents));
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    setAside(used, contents);

    assertThat(cache.getCandidateRepos(hashOf("first")))
        .containsExactly(new CandidateRepo(recordedInputs(used), used));
  }

  private static Path entriesPathOf(Path contentsDir) {
    return contentsDir.getParentDirectory().getParentDirectory();
  }

  private static Path aside(Path contentsDir) {
    return contentsDir.replaceName(contentsDir.getBaseName() + ".unshared");
  }

  private static Path stagedInputs(Path contentsDir) {
    Path inputs = recordedInputs(contentsDir);
    return inputs.replaceName(inputs.getBaseName() + ".staged");
  }

  @Test
  public void useLinkedEntryWithoutFetching_rejectsAMissingRepo() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.startCommand();
    var missing = externalRepoDir(cachePath).getChild("missing");
    var dangling = linkRepo(cachePath, "dangling", cachePath.getChild("gone"));

    assertThat(cache.useLinkedEntryWithoutFetching("missing", missing)).isFalse();
    assertThat(cache.useLinkedEntryWithoutFetching("dangling", dangling)).isFalse();
    cache.endCommand();
  }

  @Test
  public void useLinkedEntry_doesNotCreateAnotherCacheThatWasDeleted() throws Exception {
    var cachePath = newCachePath();
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("used");
    link.createSymbolicLink(addRepo(cachePath, "first", "used"));
    cachePath.deleteTree();
    var cache = newCache(newCachePath());
    cache.startCommand();

    assertThat(cache.useLinkedEntry("used", link)).isEqualTo(LinkedEntry.UNUSABLE);

    assertThat(cachePath.exists()).isFalse();
    cache.endCommand();
  }

  @Test
  public void useLinkedEntry_leasesAnEntryInACacheInsideThisOne() throws Exception {
    var cachePath = newCachePath();
    var innerPath = cachePath.getChild("contents");
    var used = addRepo(innerPath, "first", "used");
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("used");
    link.createSymbolicLink(used);
    var cache = newCache(cachePath);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("used", link)).isEqualTo(LinkedEntry.USABLE);

    assertThat(leasedEntries(innerPath)).containsExactly(id("first", "used"));
    cache.endCommand();
    assertThat(leases(innerPath).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void useLinkedEntry_rejectsOldLayoutEntriesIfThePathEndsInTheLayoutDir()
      throws Exception {
    var outerPath = newCachePath();
    var old = addRepo(outerPath, "first", "old");
    var link = TestUtils.createUniqueTmpDir(outerPath.getFileSystem()).getChild("old");
    link.createSymbolicLink(old);
    var cache = newCache(root(outerPath));
    cache.startCommand();

    assertThat(cache.useLinkedEntry("old", link)).isEqualTo(LinkedEntry.OLD_LAYOUT);

    assertThat(leases(outerPath).exists()).isFalse();
    cache.endCommand();
  }

  @Test
  public void endCommand_endsALeaseInACacheWhoseOldLayoutTheCommandLocked() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("used");
    link.createSymbolicLink(used);
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("used", link)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();

    // The entries of the earlier cache are now in the place of this one's old layout.
    cache.setPath(root(cachePath));
    cache.startCommand();
    assertThat(cache.useLinkedEntryWithoutFetching("used", link)).isTrue();
    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    assertOldLayoutIsInUse(root(cachePath));
    cache.endCommand();

    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    assertOldLayoutIsNotInUse(root(cachePath));
  }

  @Test
  public void startCommand_leasesEntriesThatWereInTheOldLayoutOfTheEarlierPath() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("used");
    link.createSymbolicLink(used);
    var cache = newCache(root(cachePath));
    cache.startCommand();
    assertThat(cache.useLinkedEntryWithoutFetching("used", link)).isTrue();
    cache.endCommand();

    cache.setPath(cachePath);
    cache.startCommand();

    assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
    assertOldLayoutIsNotInUse(root(cachePath));
    assertThat(cache.useLinkedEntry("used", link)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void gc_keepsTheLeaseInAnEarlierCacheThatIsThisOneUnderAnotherName() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var cache = newCache(cachePath);
    cache.recordHit("repo", candidate(cache, "first", used));
    var otherName = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("cache");
    otherName.createSymbolicLink(cachePath);

    cache.setPath(otherName);
    cache.startCommand();
    runGc(cache);

    assertThat(used.exists()).isTrue();
    var lockFiles =
        leases(cachePath).getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(".lock"))
            .toList();
    assertThat(lockFiles).isNotEmpty();
    for (Path lockFile : lockFiles) {
      assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(lockFile).close());
    }
    cache.endCommand();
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
    assertThat(cache.useEntry(candidate)).isEmpty();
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
    assertThat(cache.useEntry(candidate)).isEmpty();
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

    assertThat(cache.useEntry(candidate))
        .hasValue("the recorded inputs of an entry are missing");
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
  public void useLinkedEntry_acceptsAnotherSpellingOfTheCachePath() throws Exception {
    var cachePath = newCachePath();
    var used = addSizedRepo(cachePath, "a", 1000, 100);
    var alias = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("alias");
    alias.createSymbolicLink(cachePath);
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(alias.getRelative(used.relativeTo(cachePath)));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    // Each spelling of the path has its own lease.
    var leased = new ArrayList<String>();
    for (Path file : leases(cachePath).getDirectoryEntries()) {
      if (file.getBaseName().endsWith(".entries")) {
        leased.addAll(entriesIn(file));
      }
    }
    assertThat(leased).containsExactly(id("a", "repo"));
    cache.endCommand();
    assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    cache.createFreeSpaceIdleTask(1_000_000).run();
    assertThat(used.exists()).isTrue();

    used.deleteTree();
    cache.startCommand();
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.UNUSABLE);
    cache.endCommand();
  }

  @Test
  public void endCommand_marksLinkedEntriesAsUsed() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var inputs = used.replaceName(uuidOf("used") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    var repoRoot = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("repo");
    repoRoot.createSymbolicLink(used);
    // Not 1: NTFS stores timestamps in 100ns ticks, so 1ns would read back as 0.
    long oldMtimeNanos = Duration.ofSeconds(1).toNanos();
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    inputs.setLastModifiedTimeNanos(oldMtimeNanos);

    cache.endCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isGreaterThan(oldMtimeNanos);

    // Skyframe may reuse the repo in later commands without looking it up again.
    for (Path laterPath : Arrays.asList(cachePath, newCachePath(), null)) {
      inputs.setLastModifiedTimeNanos(oldMtimeNanos);
      cache.setPath(laterPath);
      cache.startCommand();
      cache.endCommand();

      assertThat(inputs.getLastModifiedTimeNanos()).isGreaterThan(oldMtimeNanos);
    }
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

    // Garbage collection only spares the entry while the lock of older versions is held, which this
    // server only does if fetching is disabled, so the repo must be fetched again.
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
  public void useLinkedEntryWithoutFetching_keepsOldLayoutEntriesLinkedByAnotherName()
      throws Exception {
    var cachePath = newCachePath();
    var old = cachePath.getRelative(id("first", "old"));
    addContents(old, /* readOnly= */ false);
    FileSystemUtils.writeContentAsLatin1(
        old.replaceName(old.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX), "old");
    var tmpDir = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var otherName = tmpDir.getChild("other-name");
    otherName.createSymbolicLink(cachePath);
    var link = tmpDir.getChild("old");
    link.createSymbolicLink(otherName.getRelative(id("first", "old")));
    var cache = newCache(cachePath);
    var oldLock = cachePath.getChild(LocalRepoContentsCache.LOCK_PATH);
    cache.startCommand();

    assertThat(cache.useLinkedEntry("old", link)).isEqualTo(LinkedEntry.OLD_LAYOUT);
    assertThat(cache.useLinkedEntryWithoutFetching("old", link)).isTrue();

    assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(oldLock).close());
    cache.endCommand();
  }

  @Test
  public void startCommand_leasesAnOldLayoutEntryThatIsInTheCurrentLayoutOfAnotherPath()
      throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("used");
    link.createSymbolicLink(used);
    var cache = newCache(root(cachePath));
    cache.startCommand();
    assertThat(cache.useLinkedEntryWithoutFetching("used", link)).isTrue();
    cache.endCommand();

    for (Path laterPath : Arrays.asList(cachePath, newCachePath(), null)) {
      cache.setPath(laterPath);
      cache.startCommand();
      assertThat(leasedEntries(cachePath)).containsExactly(id("first", "used"));
      cache.endCommand();
    }
  }

  @Test
  public void useLinkedEntryWithoutFetching_locksTheOldLayoutOnceForDifferentPaths()
      throws Exception {
    // The real paths differ too, as with a bind mount.
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Path resolveSymbolicLinks(PathFragment path) {
                return getPath(path);
              }
            });
    var first = addRepo(cachePath, "first", "repo");
    addRepo(cachePath, "second", "repo");
    var tmpDir = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var otherName = tmpDir.getChild("other-name");
    otherName.createSymbolicLink(cachePath);
    tmpDir.getChild("first").createSymbolicLink(first);
    tmpDir.getChild("second").createSymbolicLink(root(otherName).getRelative(id("second", "repo")));
    var cache = newCache(root(cachePath));
    var oldLock = root(cachePath).getChild(LocalRepoContentsCache.LOCK_PATH);

    cache.startCommand();
    for (String name : ImmutableList.of("first", "second")) {
      assertThat(cache.useLinkedEntryWithoutFetching(name, tmpDir.getChild(name))).isTrue();
      assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(oldLock).close());
    }
    cache.endCommand();

    cache.forgetLink("first");
    cache.startCommand();
    assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(oldLock).close());
    cache.endCommand();
  }

  /** Asserts that no server can collect the old layout, since a command holds its lock. */
  private static void assertOldLayoutIsInUse(Path cachePath) {
    var oldLock = cachePath.getChild(LocalRepoContentsCache.LOCK_PATH);
    assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(oldLock).close());
  }

  private static void assertOldLayoutIsNotInUse(Path cachePath) throws Exception {
    ExternalFileSystemLock.getExclusive(cachePath.getChild(LocalRepoContentsCache.LOCK_PATH))
        .close();
  }

  @Test
  public void useLinkedEntryWithoutFetching_keepsOldLayoutEntriesDuringCommands()
      throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, hashOf("a"), uuidOf("a"), 1);
    var collected = addOldLayoutEntry(cachePath, hashOf("b"), uuidOf("b"), 1);
    recordedInputs(collected).delete();
    var repoRoots = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var oldLink = repoRoots.getChild("old");
    oldLink.createSymbolicLink(old);
    var collectedLink = repoRoots.getChild("collected");
    collectedLink.createSymbolicLink(collected);

    // The entry can also be in the cache of an earlier path.
    for (Path currentPath : Arrays.asList(cachePath, newCachePath(), null)) {
      recordedInputs(old).setLastModifiedTimeNanos(1);
      var cache = newCache(currentPath);
      cache.startCommand();
      assertThat(cache.useLinkedEntryWithoutFetching("old", oldLink)).isTrue();
      assertThat(cache.useLinkedEntryWithoutFetching("collected", collectedLink)).isFalse();
      assertOldLayoutIsInUse(cachePath);
      cache.endCommand();
      assertThat(recordedInputs(old).getLastModifiedTimeNanos()).isGreaterThan(1);
      assertOldLayoutIsNotInUse(cachePath);

      // A later command can use the repo without looking at its link again.
      cache.startCommand();
      assertOldLayoutIsInUse(cachePath);
      cache.endCommand();

      cache.forgetLink("old");
      cache.startCommand();
      assertOldLayoutIsNotInUse(cachePath);
      cache.endCommand();
    }
  }

  @Test
  public void useLinkedEntryWithoutFetching_locksAnOldLayoutWithSeveralPathsOnce()
      throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, hashOf("a"), uuidOf("a"), 1);
    var otherPath = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("cache");
    otherPath.createSymbolicLink(cachePath);
    var repoRoots = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var link = repoRoots.getChild("link");
    link.createSymbolicLink(old);
    var otherLink = repoRoots.getChild("other_link");
    otherLink.createSymbolicLink(otherPath.getRelative(old.relativeTo(cachePath)));
    var cache = newCache(cachePath);

    cache.startCommand();
    assertThat(cache.useLinkedEntryWithoutFetching("link", link)).isTrue();
    assertThat(cache.useLinkedEntryWithoutFetching("other_link", otherLink)).isTrue();
    assertOldLayoutIsInUse(cachePath);
    cache.endCommand();
    assertOldLayoutIsNotInUse(cachePath);

    // A later command locks the caches of all links at its start.
    cache.startCommand();
    assertOldLayoutIsInUse(cachePath);
    cache.endCommand();
    assertOldLayoutIsNotInUse(cachePath);
  }

  @Test
  public void useLinkedEntryWithoutFetching_usesAnOldLayoutEntryThatCannotBeLocked()
      throws Exception {
    var cachePath = newCachePath();
    var old = addOldLayoutEntry(cachePath, hashOf("a"), uuidOf("a"), 1);
    // As in a read-only cache, but this also fails for root and on Windows.
    cachePath.getChild(LocalRepoContentsCache.LOCK_PATH).createDirectory();
    var link = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("old");
    link.createSymbolicLink(old);
    var cache = newCache(cachePath);

    cache.startCommand();
    assertThat(cache.useLinkedEntryWithoutFetching("old", link)).isTrue();
    cache.endCommand();
    // Nor does the entry fail a later command.
    cache.startCommand();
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
    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();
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

    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf("first"), new StoredEventHandler());
    entry.recordedInputsFile().setLastModifiedTimeNanos(1);
    runGc(cache);

    assertThat(entry.contentsDir().exists()).isTrue();
    assertThat(repoRoot.resolveSymbolicLinks()).isEqualTo(entry.contentsDir());
    cache.endCommand();
  }

  @Test
  public void moveToCache_leasesTheNewEntryIfTheLeaseWasDeleted() throws Exception {
    // Windows can't delete the open lock file of the lease.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    for (boolean onlyLeaseFiles : new boolean[] {true, false}) {
      var cachePath = newCachePath();
      var used = addRepo(cachePath, "first", "used");
      var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
      var repoRoot = fetched.getChild("repo");
      repoRoot.createDirectory();
      var marker = fetched.getChild("@repo.marker");
      FileSystemUtils.writeContentAsLatin1(marker, "inputs");
      var cache = newCache(cachePath);
      cache.startCommand();
      assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();
      if (onlyLeaseFiles) {
        leases(cachePath).deleteTreesBelow();
      } else {
        cachePath.deleteTree();
      }

      var entry =
          cache.moveToCache("repo", repoRoot, marker, hashOf("second"), new StoredEventHandler());

      assertThat(entry.contentsDir().exists()).isTrue();
      assertThat(leasedEntries(cachePath))
          .containsExactly(
              id("first", "used"), hashOf("second") + "/" + entry.contentsDir().getBaseName());
      var lockFile =
          leases(cachePath).getDirectoryEntries().stream()
              .filter(file -> file.getBaseName().endsWith(".lock"))
              .collect(onlyElement());
      assertThrows(IOException.class, () -> ExternalFileSystemLock.getExclusive(lockFile).close());
      cache.endCommand();
      assertThat(leases(cachePath).getDirectoryEntries()).isEmpty();
    }
  }

  /** A repo that a server fetched, but hasn't moved into the cache yet. */
  private record FetchedRepo(Path dir, Path markerFile) {
    static FetchedRepo create(Path cachePath, String recordedInputs) throws IOException {
      Path outputBase = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
      Path dir = outputBase.getChild("repo");
      dir.createDirectory();
      FileSystemUtils.writeContentAsLatin1(dir.getChild("data"), "data");
      Path markerFile = outputBase.getChild("@repo.marker");
      FileSystemUtils.writeContentAsLatin1(markerFile, recordedInputs);
      return new FetchedRepo(dir, markerFile);
    }

    void assertUnchanged() throws IOException {
      assertThat(dir.isDirectory(Symlinks.NOFOLLOW)).isTrue();
      assertThat(dir.getChild("data").exists()).isTrue();
      assertThat(markerFile.exists()).isTrue();
    }
  }

  @Test
  public void useIdenticalEntry_linksAndLeasesTheEntry() throws Exception {
    var cachePath = newCachePath();
    var existing = addRepo(cachePath, "first", "existing");
    addRepo(cachePath, "first", "other");
    var fetched = FetchedRepo.create(cachePath, "firstexisting");
    var cache = newCache(cachePath);
    cache.startCommand();

    var entry = cache.useIdenticalEntry(fetched.dir(), fetched.markerFile(), hashOf("first"));
    runGc(cache);

    assertThat(entry.contentsDir()).isEqualTo(existing);
    assertThat(fetched.dir().readSymbolicLink()).isEqualTo(existing.asFragment());
    assertThat(fetched.dir().getChild("data").exists()).isTrue();
    assertThat(fetched.markerFile().exists()).isFalse();
    cache.endCommand();
  }

  @Test
  public void useIdenticalEntry_keepsTheFetchedRepoIfNoEntryIsUsable() throws Exception {
    var cachePath = newCachePath();
    addRepo(cachePath, "first", "other");
    addRepo(cachePath, "first", "withoutContents").deleteTree();
    var fetched = FetchedRepo.create(cachePath, "firstwithoutContents");
    var cache = newCache(cachePath);
    cache.startCommand();

    assertThat(cache.useIdenticalEntry(fetched.dir(), fetched.markerFile(), hashOf("first")))
        .isNull();
    assertThat(cache.useIdenticalEntry(fetched.dir(), fetched.markerFile(), hashOf("missing")))
        .isNull();

    fetched.assertUnchanged();
    cache.endCommand();
  }

  @Test
  public void useIdenticalEntry_keepsTheFetchedRepoIfTheEntryIsCollectedBeforeTheLease()
      throws Exception {
    var gcAfterRead = new AtomicReference<LocalRepoContentsCache>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public InputStream getInputStream(PathFragment path) throws IOException {
                InputStream in = super.getInputStream(path);
                if (!path.getBaseName().endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)) {
                  return in;
                }
                LocalRepoContentsCache cache = gcAfterRead.getAndSet(null);
                return new FilterInputStream(in) {
                  @Override
                  public void close() throws IOException {
                    super.close();
                    if (cache != null) {
                      try {
                        runGc(cache);
                      } catch (Exception e) {
                        throw new IOException(e);
                      }
                    }
                  }
                };
              }
            });
    var existing = addRepo(cachePath, "first", "existing");
    var fetched = FetchedRepo.create(cachePath, "firstexisting");
    var cache = newCache(cachePath);
    cache.startCommand();
    gcAfterRead.set(cache);

    assertThat(cache.useIdenticalEntry(fetched.dir(), fetched.markerFile(), hashOf("first")))
        .isNull();

    assertThat(existing.exists()).isFalse();
    fetched.assertUnchanged();
    var entry =
        cache.moveToCache(
            "repo",
            fetched.dir(),
            fetched.markerFile(),
            hashOf("first"),
            new StoredEventHandler());
    assertThat(fetched.dir().resolveSymbolicLinks()).isEqualTo(entry.contentsDir());
    assertThat(entry.contentsDir().getChild("data").exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void moveToCache_keepsTheStagedMarkerDuringGc() throws Exception {
    var gc = new AtomicReference<IdleTask>();
    var gcRan = new AtomicBoolean();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // The last step of the move: the contents and the marker have no recorded inputs
                // file yet.
                if (targetPath
                        .getBaseName()
                        .endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
                    && gcRan.compareAndSet(false, true)) {
                  try {
                    gc.get().run();
                  } catch (InterruptedException | IdleTaskException e) {
                    throw new IOException(e);
                  }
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
    gc.set(cache.createGcIdleTask(Duration.ofMillis(1), 0, Duration.ZERO));
    cache.startCommand();

    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf("first"), new StoredEventHandler());
    cache.endCommand();

    assertThat(gcRan.get()).isTrue();
    assertThat(FileSystemUtils.readContent(entry.recordedInputsFile(), ISO_8859_1))
        .isEqualTo("inputs");
    assertThat(entry.contentsDir().getChild("BUILD").exists()).isTrue();
  }

  @Test
  public void gc_deletesStagedFilesWithoutALeaseAndEverythingInTheTrash() throws Exception {
    var cachePath = newCachePath();
    var trashed = root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH + "/any-name");
    trashed.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(trashed.getChild("file"), "old repo contents");
    // Left behind just now by a server that died before it moved the contents.
    var abandoned = root(cachePath).getRelative(id("a", "repo") + ".recorded_inputs.staged");
    var staged = root(cachePath).getRelative(id("b", "repo") + ".recorded_inputs.staged");
    var foreign = root(cachePath).getRelative(hashOf("b") + "/foreign.staged");
    for (Path file : ImmutableList.of(abandoned, staged, foreign)) {
      file.getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(file, "inputs");
    }
    leases(cachePath).createDirectoryAndParents();

    try (var lease =
        ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("other.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("other.entries"), id("b", "repo") + "\n");
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();
    }

    assertThat(abandoned.getParentDirectory().exists()).isFalse();
    assertThat(staged.exists()).isTrue();
    assertThat(foreign.exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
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
    return addOldLayoutEntry(cachePath, "first", name, mtimeNanos);
  }

  private static Path addOldLayoutEntry(
      Path cachePath, String entryDir, String name, long mtimeNanos) throws IOException {
    var repo = cachePath.getChild(entryDir).getChild(name);
    repo.createDirectoryAndParents();
    var inputs = repo.replaceName(name + ".recorded_inputs");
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
  public void gc_keepsLeasedEntriesOfTheCacheInTheParentDirectory() throws Exception {
    var cachePath = newCachePath();
    var used = addRepo(cachePath, "first", "used");
    var unused = addRepo(cachePath, "first", "unused");
    // Another server is moving a repo into the cache.
    var moving = root(cachePath).getRelative(id("first", "moving"));
    moving.createDirectoryAndParents();
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"),
          id("first", "used") + "\n" + id("first", "moving") + "\n");
      runGc(newCache(root(cachePath)));
    }

    assertThat(used.exists()).isTrue();
    assertThat(moving.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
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
  public void gc_collectsTheOldLayoutExceptForADirectoryItCannotRead() throws Exception {
    var unreadable = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            // The first of the two that garbage collection reads, so that it has to go on.
            if (path.getBaseName().startsWith("old-")
                && (unreadable.compareAndSet(null, path) || path.equals(unreadable.get()))) {
              throw new IOException(path + " (Permission denied)");
            }
            return super.getDirectoryEntries(path);
          }
        };
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var first = addOldLayoutEntry(cachePath, "old-first", "repo", 1);
    var second = addOldLayoutEntry(cachePath, "old-second", "repo", 1);

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(unreadable.get()).isNotNull();
    var firstIsUnreadable = first.getParentDirectory().asFragment().equals(unreadable.get());
    assertThat(first.exists()).isEqualTo(firstIsUnreadable);
    assertThat(second.exists()).isEqualTo(!firstIsUnreadable);
  }

  @Test
  public void gc_logsOnceThatTheOldLockCannotBeOpened() throws Exception {
    var cachePath = newCachePath();
    var first = addOldLayoutEntry(cachePath, "old-first", "repo", 1);
    var second = addOldLayoutEntry(cachePath, "old-second", "repo", 1);
    // Can't be opened, like the lock of another user.
    cachePath.getChild(LocalRepoContentsCache.LOCK_PATH).createDirectoryAndParents();

    try (var log = new LogCapture()) {
      newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

      assertThat(log.records.stream().filter(record -> record.getThrown() != null)).hasSize(1);
    }

    // An older server may be using them.
    assertThat(first.exists()).isTrue();
    assertThat(second.exists()).isTrue();
  }

  @Test
  public void gc_deletesTheOldTrashExceptForWhatItCannotDelete() throws Exception {
    var oldTrash = new AtomicReference<PathFragment>();
    var stuck = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void deleteTree(PathFragment path) throws IOException {
            // The first of the two that garbage collection deletes, so that it has to go on.
            if (path.getParentDirectory().equals(oldTrash.get())
                && (stuck.compareAndSet(null, path) || path.equals(stuck.get()))) {
              throw new IOException(path + " (Permission denied)");
            }
            super.deleteTree(path);
          }
        };
    var cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    var trash = cachePath.getChild(LocalRepoContentsCache.TRASH_PATH);
    trash.getChild("first").createDirectoryAndParents();
    trash.getChild("second").createDirectoryAndParents();
    oldTrash.set(trash.asFragment());

    newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(stuck.get()).isNotNull();
    assertThat(trash.getDirectoryEntries()).containsExactly(fileSystem.getPath(stuck.get()));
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
    assertThat(cache.useEntry(candidate(cache, "first", ours))).isEmpty();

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
    assertThat(cache.useEntry(candidate(cache, "first", used))).isEmpty();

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
  public void gc_collectsUnleasedContentsWithoutRecordedInputs() throws Exception {
    var cachePath = newCachePath();
    var leftover = addLeftover(cachePath, "first", UUID.randomUUID().toString(), 1);
    // Left behind just now by a server that died while it moved a repo into the cache.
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
    assertThat(recent.exists()).isFalse();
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
        IOException.class,
        () ->
            cache.moveToCache("repo", repoRoot, marker, hashOf("first"), new StoredEventHandler()));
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

  /** Returns a cache path where the contents "stuck" are read-only and can't be moved. */
  private static Path newCachePathWithStuckReadOnlyContents(AtomicBoolean isStuck)
      throws IOException {
    var isWritable = new AtomicBoolean();
    return TestUtils.createUniqueTmpDir(
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public boolean isWritable(PathFragment path) throws IOException {
            return isStuck(path) ? isWritable.get() : super.isWritable(path);
          }

          @Override
          public void setWritable(PathFragment path, boolean writable) throws IOException {
            if (!isStuck(path)) {
              super.setWritable(path, writable);
            } else if (writable) {
              isWritable.set(true);
            } else {
              throw new IOException("restore");
            }
          }

          @Override
          public void renameTo(PathFragment sourcePath, PathFragment targetPath)
              throws IOException {
            if (isStuck(sourcePath)) {
              throw new IOException("move");
            }
            super.renameTo(sourcePath, targetPath);
          }

          private boolean isStuck(PathFragment path) {
            return isStuck.get() && path.getBaseName().equals(uuidOf("stuck"));
          }
        });
  }

  @Test
  public void gc_logsWhyItCannotMoveAnEntryIfItStaysWritableToo() throws Exception {
    var cachePath = newCachePathWithStuckReadOnlyContents(new AtomicBoolean(true));
    addRepo(cachePath, "first", "stuck");
    var failures = new ArrayList<Throwable>();
    Logger logger = Logger.getLogger(LocalRepoContentsCache.class.getName());
    Handler handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
              failures.add(record.getThrown());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try {
      runGc(newCache(cachePath));
    } finally {
      logger.removeHandler(handler);
    }

    assertThat(failures).hasSize(1);
    assertThat(failures.get(0)).hasMessageThat().isEqualTo("move");
    assertThat(failures.get(0).getSuppressed()).hasLength(1);
    assertThat(failures.get(0).getSuppressed()[0]).hasMessageThat().isEqualTo("restore");
  }

  @Test
  public void gc_deletesAReadOnlyEntryThatStaysWritableAsAnOrphan() throws Exception {
    var isStuck = new AtomicBoolean(true);
    var cachePath = newCachePathWithStuckReadOnlyContents(isStuck);
    var stuck = addRepo(cachePath, "first", "stuck");

    runGc(newCache(cachePath));

    assertThat(stuck.exists()).isTrue();
    assertThat(newCache(cachePath).getCandidateRepos(hashOf("first"))).isEmpty();

    isStuck.set(false);
    runGc(newCache(cachePath));

    assertThat(stuck.exists()).isFalse();
  }

  /** Returns the time {@code duration} ago as an mtime. */
  private static long mtimeBefore(Duration duration) {
    return Duration.ofMillis(System.currentTimeMillis()).minus(duration).toNanos();
  }

  @Test
  public void gc_continuesPastAnEntryItCannotDelete() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              // As in a directory of another user, or on Windows while a process has it open.
              private void failIfStuck(PathFragment path) throws IOException {
                if (path.getBaseName().startsWith(uuidOf("stuck"))) {
                  throw new IOException(path + " (Permission denied)");
                }
              }

              @Override
              public boolean delete(PathFragment path) throws IOException {
                failIfStuck(path);
                return super.delete(path);
              }

              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                failIfStuck(sourcePath);
                super.renameTo(sourcePath, targetPath);
              }
            });
    var stuck = addRepo(cachePath, "first", "stuck");
    // The newest entry of a directory is the first that garbage collection looks at.
    recordedInputs(stuck).setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    var neighbor = addRepo(cachePath, "first", "neighbor");
    var next = addRepo(cachePath, "second", "next");
    var leastRecent = addSizedRepo(cachePath, "a", 1000, mtimeBefore(Duration.ofHours(2)));
    var recent = addSizedRepo(cachePath, "b", 1000, mtimeBefore(Duration.ofHours(1)));
    var cache = newCache(cachePath);

    cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(neighbor.exists()).isFalse();
    assertThat(next.exists()).isFalse();
    assertThat(leastRecent.exists()).isTrue();

    cache.createGcIdleTask(Duration.ofDays(1), 1500, Duration.ZERO).run();

    assertThat(leastRecent.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
    assertUsable(cachePath, "first", stuck);
  }

  /** Returns a file system on which the entries of {@code hashLabel} can't be listed. */
  private static JavaIoFileSystem fileSystemWithUnreadableHash(String hashLabel) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
        // As if another user created it without read permission for others.
        if (path.getBaseName().equals(hashOf(hashLabel))) {
          throw new IOException(path + " (Permission denied)");
        }
        return super.getDirectoryEntries(path);
      }
    };
  }

  @Test
  public void gc_continuesPastADirectoryItCannotRead() throws Exception {
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithUnreadableHash("unreadable"));
    var unreadable = addRepo(cachePath, "unreadable", "repo");
    var first = addRepo(cachePath, "first", "repo");
    var second = addRepo(cachePath, "second", "repo");
    var leastRecent = addSizedRepo(cachePath, "a", 1000, mtimeBefore(Duration.ofHours(2)));
    var recent = addSizedRepo(cachePath, "b", 1000, mtimeBefore(Duration.ofHours(1)));
    var cache = newCache(cachePath);

    cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(unreadable.exists()).isTrue();
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isFalse();
    assertThat(leastRecent.exists()).isTrue();

    cache.createGcIdleTask(Duration.ofDays(1), 1500, Duration.ZERO).run();

    assertThat(leastRecent.exists()).isFalse();
    assertThat(recent.exists()).isTrue();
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
  public void gc_maxSizeKeepsLeasedEntriesOfTheCacheInTheParentDirectory() throws Exception {
    var cachePath = newCachePath();
    var leased = addSizedRepo(cachePath, "a", 1000, 100);
    var unused = addSizedRepo(cachePath, "b", 1000, 200);
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      newCache(root(cachePath)).createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();
    }

    assertThat(leased.exists()).isTrue();
    assertThat(unused.exists()).isFalse();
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

    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf("first"), new StoredEventHandler());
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

    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf("first"), new StoredEventHandler());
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
    for (Path file : deleted.get().getParentDirectory().getDirectoryEntries()) {
      assertThat(file.getBaseName()).doesNotContain(LocalRepoContentsCache.SIZE_SUFFIX);
    }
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
  public void gc_maxSizeKeepsOlderEntriesIfTheOneThatDoesNotFitIsGone() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var gone = addSizedRepo(cachePath, "b", 0, 200);
    FileSystemUtils.writeContentAsLatin1(sizeFile(gone), "5000");
    gone.deleteTree();
    var newest = addSizedRepo(cachePath, "c", 1000, 300);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(sizeFile(gone).exists()).isFalse();
    assertThat(oldest.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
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

  @Test
  public void gc_maxSizeDoesNotMarkAnEntryAsUsedThatItKeepsForItsLink() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, Duration.ofSeconds(1).toNanos());
    linkRepo(cachePath, "repo", linked);
    var inputs = linked.replaceName(uuidOf("repo") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    long mtimeNanos = inputs.getLastModifiedTimeNanos();
    var cache = newCache(cachePath);

    cache.startCommand();
    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linked.exists()).isTrue();
    assertThat(inputs.getLastModifiedTimeNanos()).isEqualTo(mtimeNanos);
    // Garbage collection by age doesn't look at the links.
    runGc(cache);
    assertThat(linked.exists()).isFalse();
  }

  @Test
  public void gc_maxSizeKeepsTheLinkedEntriesOfEachCachePath() throws Exception {
    var dir = newCachePath();
    var cachePath = dir.getChild("cache");
    var otherCachePath = dir.getChild("other");
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var linkedInOther = addSizedRepo(otherCachePath, "b", 1000, 100);
    linkRepo(cachePath, "repo", linked);
    linkRepo(cachePath, "repo_in_other", linkedInOther);
    var cache = newCache(cachePath);

    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();
    cache.setPath(otherCachePath);
    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linked.exists()).isTrue();
    assertThat(linkedInOther.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeKeepsEntriesLinkedByAnotherNameOfTheCache() throws Exception {
    var cachePath = newCachePath();
    var linkedEarlier = addSizedRepo(cachePath, "a", 1000, 100);
    var linkedNow = addSizedRepo(cachePath, "b", 1000, 200);
    var unlinked = addSizedRepo(cachePath, "c", 1000, 300);
    var tmpDir = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var otherName = tmpDir.getChild("other-name");
    otherName.createSymbolicLink(cachePath);
    linkRepo(cachePath, "earlier", otherName.getRelative(linkedEarlier.relativeTo(cachePath)));
    var link = tmpDir.getChild("now");
    link.createSymbolicLink(otherName.getRelative(linkedNow.relativeTo(cachePath)));
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("now", link)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();

    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linkedEarlier.exists()).isTrue();
    assertThat(linkedNow.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
  }

  private static Path addSizedOldLayoutEntry(
      Path cachePath, String hashLabel, int size, long mtimeNanos) throws IOException {
    var repo = addOldLayoutEntry(cachePath, hashOf(hashLabel), uuidOf(hashLabel), mtimeNanos);
    FileSystemUtils.writeContent(repo.getRelative("data"), new byte[size]);
    return repo;
  }

  @Test
  public void gc_maxSizeDeletesTheLeastRecentlyUsedOfBothLayouts() throws Exception {
    var cachePath = newCachePath();
    var oldLayoutOldest = addSizedOldLayoutEntry(cachePath, "a", 1000, 100);
    var second = addSizedRepo(cachePath, "b", 1000, 200);
    var oldLayoutThird = addSizedOldLayoutEntry(cachePath, "c", 1000, 300);
    var newest = addSizedRepo(cachePath, "d", 1000, 400);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();

    assertThat(oldLayoutOldest.getParentDirectory().exists()).isFalse();
    assertThat(second.exists()).isFalse();
    assertThat(oldLayoutThird.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_maxSizeLeavesOutTheOldLayoutWhileAnOldServerRunsACommand() throws Exception {
    var cachePath = newCachePath();
    var oldLayout = addSizedOldLayoutEntry(cachePath, "a", 1000, 100);
    var oldest = addSizedRepo(cachePath, "b", 1000, 200);
    var oldLayoutRecent = addSizedOldLayoutEntry(cachePath, "c", 1000, 300);
    var middle = addSizedRepo(cachePath, "d", 1000, 400);
    var newest = addSizedRepo(cachePath, "e", 1000, 500);

    try (var command =
        ExternalFileSystemLock.getShared(cachePath.getRelative(LocalRepoContentsCache.LOCK_PATH))) {
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();
    }

    assertThat(oldLayout.exists()).isTrue();
    assertThat(oldLayoutRecent.exists()).isTrue();
    assertThat(oldest.exists()).isFalse();
    assertThat(middle.exists()).isTrue();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeDeletesNoEntryBecauseOfNewerOnesInTheOldLayoutInUse() throws Exception {
    var cachePath = newCachePath();
    var older = addSizedRepo(cachePath, "a", 1000, 100);
    var oldLayout = addSizedOldLayoutEntry(cachePath, "b", 5000, 200);
    var smallOldLayout = addSizedOldLayoutEntry(cachePath, "c", 2000, 300);

    try (var command =
        ExternalFileSystemLock.getShared(cachePath.getChild(LocalRepoContentsCache.LOCK_PATH))) {
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 2500, Duration.ZERO).run();
    }

    assertThat(older.exists()).isTrue();
    assertThat(oldLayout.exists()).isTrue();
    assertThat(smallOldLayout.exists()).isTrue();
  }

  @Test
  public void gc_maxSizeLimitsTheCurrentLayoutIfTheOldOneCannotBeLocked() throws Exception {
    var cachePath = newCachePath();
    var oldLayout = addSizedOldLayoutEntry(cachePath, "a", 1000, 100);
    var oldest = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    // As if another user owns the lock, but this also fails for root and on Windows.
    cachePath.getChild(LocalRepoContentsCache.LOCK_PATH).createDirectory();

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    assertThat(oldLayout.exists()).isTrue();
    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  /** Fetches a repo of 1000 bytes and moves it into the cache, as a command does. */
  private static Path addFetchedRepo(LocalRepoContentsCache cache, Path cachePath, String hashLabel)
      throws Exception {
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoRoot.getChild("data"), new byte[1000]);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    cache.startCommand();
    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf(hashLabel), new StoredEventHandler());
    cache.endCommand();
    return entry.contentsDir();
  }

  @Test
  public void sizeLimit_runsRightAfterACommandThatAddedAnEntry() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    var fetched = addFetchedRepo(cache, cachePath, "b");

    var task = cache.createSizeLimitIdleTask(1500);
    assertThat(task.delay()).isEqualTo(Duration.ZERO);
    task.run();

    assertThat(oldest.exists()).isFalse();
    assertThat(fetched.exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void sizeLimit_doesNotAccessTheCacheAfterACommandThatAddedNothing() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    addFetchedRepo(cache, cachePath, "b");
    cache.createSizeLimitIdleTask(1500).run();
    assertThat(oldest.exists()).isFalse();
    // Any access to the cache, even one that only checks whether there is something to do, fails.
    root(cachePath).deleteTree();
    FileSystemUtils.writeContentAsLatin1(root(cachePath), "not a directory");

    cache.createSizeLimitIdleTask(1500).run();
    newCache(cachePath).createSizeLimitIdleTask(1500).run();

    assertThat(root(cachePath).isFile()).isTrue();
  }

  @Test
  public void sizeLimit_runsAgainAfterAnInterruption() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    addFetchedRepo(cache, cachePath, "b");

    Thread.currentThread().interrupt();
    assertThrows(InterruptedException.class, () -> cache.createSizeLimitIdleTask(1500).run());
    assertThat(oldest.exists()).isTrue();

    cache.createSizeLimitIdleTask(1500).run();
    assertThat(oldest.exists()).isFalse();
  }

  /** Runs the free space check with 500 bytes free, which don't change as entries are deleted. */
  private static void freeSpace(Path cachePath, long minFreeSpace) throws Exception {
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.createFreeSpaceIdleTask(minFreeSpace).run();
  }

  @Test
  public void sizeLimit_runsAgainAfterTheEntriesItKeptAreNoLongerUsed() throws Exception {
    checkRunsAgainAfterTheLeaseEnds(newCachePath());
  }

  @Test
  public void sizeLimit_runsAgainAfterALeaseItCouldNotReadIsGone() throws Exception {
    checkRunsAgainAfterTheLeaseEnds(newCachePathWithInaccessible("x.entries"));
  }

  private static void checkRunsAgainAfterTheLeaseEnds(Path cachePath) throws Exception {
    var used = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    leases(cachePath).createDirectoryAndParents();
    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      var fetched = addFetchedRepo(cache, cachePath, "b");

      cache.createSizeLimitIdleTask(500).run();

      assertThat(used.exists()).isTrue();
      // The server links what it fetched.
      assertThat(fetched.exists()).isTrue();
    }
    // A command that adds nothing.
    cache.startCommand();
    cache.endCommand();

    cache.createSizeLimitIdleTask(500).run();

    assertThat(used.exists()).isFalse();
  }

  @Test
  public void sizeLimit_runsAgainAfterTheProgramOfARunCommandExited() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = fetched.getChild("repo");
    repoRoot.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoRoot.getChild("data"), new byte[1000]);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    cache.startCommand();
    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf("a"), new StoredEventHandler());
    var programLock = Iterables.getOnlyElement(cache.handOverLeases());
    cache.endCommand();

    cache.createSizeLimitIdleTask(500).run();

    assertThat(entry.contentsDir().exists()).isTrue();

    programLock.release();
    cache.forgetLink("repo");
    cache.createSizeLimitIdleTask(500).run();

    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void sizeLimit_keepsTheEntriesTheReposOfThisServerLinkAndWarnsOnce() throws Exception {
    var cachePath = newCachePath();
    var unlinked = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    var fetched = addFetchedRepo(cache, cachePath, "b");
    assertThat(cache.sizeLimitWarning(500)).isNull();

    cache.createSizeLimitIdleTask(500).run();

    assertThat(unlinked.exists()).isFalse();
    assertThat(fetched.exists()).isTrue();
    assertThat(cache.sizeLimitWarning(500)).contains("--repo_contents_cache_gc_max_size");
    assertThat(cache.sizeLimitWarning(500)).isNull();
    assertThat(cache.sizeLimitWarning(600)).isNull();
  }

  @Test
  public void sizeLimit_doesNotWarnIfEntriesOfAnotherServerAreTheReason() throws Exception {
    var cachePath = newCachePath();
    var used = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    leases(cachePath).createDirectoryAndParents();
    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      var linked = addFetchedRepo(cache, cachePath, "b");

      cache.createSizeLimitIdleTask(1500).run();

      assertThat(used.exists()).isTrue();
      assertThat(linked.exists()).isTrue();
      assertThat(cache.sizeLimitWarning(1500)).isNull();
    }
  }

  @Test
  public void sizeLimit_keepsTheEntriesTheReposOfAnEarlierServerLink() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "linked", linked);
    linkRepo(cachePath, "dangling", linked.replaceName(uuid()));
    linkRepo(cachePath, "in_entry", unlinked.getChild("data"));
    linkRepo(cachePath, "not_an_entry", unlinked.getParentDirectory());
    linkRepo(cachePath, "outside", cachePath.getChild("elsewhere"));
    externalRepoDir(cachePath).getChild("not_cached").createDirectory();
    FileSystemUtils.writeContentAsLatin1(
        externalRepoDir(cachePath).getChild("@linked.marker"), "marker");
    var cache = newCache(cachePath);
    var fetched = addFetchedRepo(cache, cachePath, "c");

    cache.createSizeLimitIdleTask(1500).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
    assertThat(fetched.exists()).isTrue();
    assertThat(cache.getReposWithLinks()).containsExactly("linked", "dangling", "repo");
    assertThat(cache.sizeLimitWarning(1500)).contains("--repo_contents_cache_gc_max_size");

    cache.forgetLinkOnDisk("linked");
    cache.forgetLinkOnDisk("dangling");
    assertThat(cache.getReposWithLinks()).containsExactly("repo");
    cache.createSizeLimitIdleTask(1500).run();

    assertThat(linked.exists()).isFalse();
    assertThat(fetched.exists()).isTrue();
    assertThat(cache.sizeLimitWarning(1500)).isNull();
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
    // It isn't measured in vain.
    assertThat(sizeFile(oldestLeased).exists()).isFalse();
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
  public void freeSpace_duringACommandKeepsItsEntries() throws Exception {
    Path outputBase = newCachePath();
    var cachePath = outputBase.getChild("cache");
    var unused = addSizedRepo(cachePath, "a", 1000, 100);
    addFetchedRepo(outputBase);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    var cheaperCacheRequests = new ArrayList<Long>();
    cache.setMinFreeSpace(1_000_000, cheaperCacheRequests::add);
    cache.startCommand();

    Path added =
        cache
            .moveToCache(
                "repo",
                outputBase.getRelative("external/repo"),
                outputBase.getRelative("external/@repo.marker"),
                hash('b'),
                new StoredEventHandler())
            .contentsDir();

    assertThat(cheaperCacheRequests).containsExactly(1_000_000L);
    assertThat(unused.exists()).isFalse();
    assertThat(added.exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void freeSpaceDuringCommand_deletesEntriesBeforeAnyIsAdded() throws Exception {
    var cachePath = newCachePath();
    var older = addSizedRepo(cachePath, "a", 1000, 100);
    var newer = addSizedRepo(cachePath, "b", 1000, 200);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> older.exists() ? 0 : 1000);
    cache.setMinFreeSpace(1000, minFreeSpace -> {});
    cache.startCommand();

    cache.freeSpaceDuringCommand();

    assertThat(older.exists()).isFalse();
    assertThat(newer.exists()).isTrue();
    cache.endCommand();
  }

  @Test
  public void freeSpaceDuringCommand_keepsTheEntryOfARepoThatIsAboutToBeReused() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var repo = linkRepo(cachePath, "repo", linked);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.setMinFreeSpace(1_000_000, minFreeSpace -> {});
    cache.startCommand();

    // Another repo is fetched while this one is checked.
    cache.forgetLink("repo");
    cache.freeSpaceDuringCommand();

    assertThat(cache.useLinkedEntry("repo", repo)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();
  }

  @Test
  public void freeSpaceDuringCommand_deletesTheEntryOfAnEarlierServerOnceItsRepoIsReplaced()
      throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    linkRepo(cachePath, "repo", linked);
    linkRepo(cachePath, "same_entry", linked);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.setMinFreeSpace(1_000_000, minFreeSpace -> {});
    cache.startCommand();
    cache.freeSpaceDuringCommand();

    cache.forgetLinkOnDisk("repo");
    cache.freeSpaceDuringCommand();
    assertThat(linked.exists()).isTrue();

    cache.forgetLinkOnDisk("same_entry");
    cache.freeSpaceDuringCommand();
    assertThat(linked.exists()).isFalse();
    cache.endCommand();
  }

  @Test
  public void freeSpaceDuringCommand_deletesTheEntryOfAnEarlierServerOnceItsRepoLinksAnother()
      throws Exception {
    var cachePath = newCachePath();
    var earlier = addSizedRepo(cachePath, "a", 1000, 100);
    linkRepo(cachePath, "repo", earlier);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.setMinFreeSpace(1_000_000, minFreeSpace -> {});
    cache.freeSpaceDuringCommand();
    var linked = addSizedRepo(cachePath, "b", 1000, 200);

    cache.recordHit("repo", candidate(cache, "b", linked));
    cache.forgetLinkOnDisk("repo");
    cache.freeSpaceDuringCommand();

    assertThat(earlier.exists()).isFalse();
    assertThat(linked.exists()).isTrue();
  }

  @Test
  public void freeSpaceDuringCommand_givesUpUntilTheNextCommandIfNothingIsLeft()
      throws Exception {
    var cachePath = newCachePath();
    var reused = linkRepo(cachePath, "reused", addSizedRepo(cachePath, "b", 1000, 100));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.setMinFreeSpace(1000, minFreeSpace -> {});
    cache.freeSpaceDuringCommand();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    assertThat(cache.useLinkedEntry("reused", reused)).isEqualTo(LinkedEntry.USABLE);
    cache.forgetLinkOnDisk("reused");
    cache.freeSpaceDuringCommand();
    assertThat(repo.exists()).isTrue();

    cache.setMinFreeSpace(1000, minFreeSpace -> {});
    cache.freeSpaceDuringCommand();
    assertThat(repo.exists()).isFalse();
  }

  @Test
  public void freeSpaceDuringCommand_checksAgainOnceAnotherCommandEnds() throws Exception {
    var listings = new AtomicInteger();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                if (path.getBaseName().equals(hashOf("a"))) {
                  listings.incrementAndGet();
                }
                return super.getDirectoryEntries(path);
              }
            });
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    leases(cachePath).createDirectoryAndParents();
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);
    cache.setMinFreeSpace(1000, minFreeSpace -> {});
    cache.startCommand();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("a", "repo") + "\n");
      cache.freeSpaceDuringCommand();
      int listingsOfOneCheck = listings.get();
      cache.freeSpaceDuringCommand();
      assertThat(listings.get()).isEqualTo(listingsOfOneCheck);
      assertThat(repo.exists()).isTrue();
    }

    cache.freeSpaceDuringCommand();
    assertThat(repo.exists()).isFalse();
    cache.endCommand();
  }

  /** Returns a cache with a directory that stays in the trash, as any with a file "open" does. */
  private static Path newCachePathWithStuckTrash() throws IOException {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public boolean delete(PathFragment path) throws IOException {
                if (path.getBaseName().equals("open")) {
                  throw new IOException(path + " (in use)");
                }
                return super.delete(path);
              }
            });
    var trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    addContents(trash.getChild("earlier"), /* readOnly= */ false);
    FileSystemUtils.writeContentAsLatin1(trash.getRelative("earlier/open"), "");
    return cachePath;
  }

  @Test
  public void freeSpace_countsAnEntryAlthoughOtherFilesStayInTheTrash() throws Exception {
    var cachePath = newCachePathWithStuckTrash();
    var older = addSizedRepo(cachePath, "a", 1000, 100);
    var newer = addSizedRepo(cachePath, "b", 1000, 200);

    freeSpace(cachePath, 1000);

    assertThat(older.exists()).isFalse();
    assertThat(newer.exists()).isTrue();
  }

  @Test
  public void freeSpace_doesNotCountAnEntryThatStaysInTheTrash() throws Exception {
    var cachePath = newCachePathWithStuckTrash();
    var stuck = addSizedRepo(cachePath, "a", 1000, 100);
    FileSystemUtils.writeContentAsLatin1(stuck.getChild("open"), "");
    var second = addSizedRepo(cachePath, "b", 1000, 200);
    var third = addSizedRepo(cachePath, "c", 1000, 300);

    freeSpace(cachePath, 1000);

    assertThat(stuck.exists()).isFalse();
    assertThat(second.exists()).isFalse();
    assertThat(third.exists()).isTrue();
  }

  @Test
  public void freeSpace_deletesAnEmptyEntryFromTheTrash() throws Exception {
    var cachePath = newCachePath();
    var empty = addSizedRepo(cachePath, "a", 0, 100);
    for (Path file : empty.getDirectoryEntries()) {
      file.deleteTree();
    }

    freeSpace(cachePath, 1000);

    assertThat(empty.exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void freeSpace_deletesEntriesAndOrphansIfNoFileCanBeCreated() throws Exception {
    var isFull = new AtomicBoolean();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              private void checkSpace(PathFragment path) throws IOException {
                if (isFull.get() && !exists(path, /* followSymlinks= */ false)) {
                  throw new IOException(path + " (No space left on device)");
                }
              }

              @Override
              public boolean createDirectory(PathFragment path) throws IOException {
                checkSpace(path);
                return super.createDirectory(path);
              }

              @Override
              public void createDirectoryAndParents(PathFragment path) throws IOException {
                checkSpace(path);
                super.createDirectoryAndParents(path);
              }

              @Override
              public OutputStream getOutputStream(
                  PathFragment path, boolean append, boolean internal) throws IOException {
                checkSpace(path);
                return super.getOutputStream(path, append, internal);
              }
            });
    var orphan =
        addContents(root(cachePath).getRelative(id("a", "orphan")), /* readOnly= */ false);
    var repo = addSizedRepo(cachePath, "b", 1000, 100);
    var cache = newCache(cachePath);
    cache.startCommand();
    cache.endCommand();
    var usable = new AtomicLong(1000);
    cache.setUsableSpace(path -> usable.get());
    var task = cache.createFreeSpaceIdleTask(1000);
    task.run();
    assertThat(repo.exists()).isTrue();
    assertThat(root(cachePath).getChild(LocalRepoContentsCache.FREE_SPACE_LOCK_PATH).exists())
        .isTrue();

    isFull.set(true);
    usable.set(0);
    task.run();

    assertThat(orphan.exists()).isFalse();
    assertThat(repo.exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  /** Returns a cache in which the file or directory with this name can't be created. */
  private static Path newCachePathWithout(String name) throws IOException {
    return TestUtils.createUniqueTmpDir(
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          private void check(PathFragment path) throws IOException {
            if (path.getBaseName().equals(name)) {
              throw new IOException(path + " (No space left on device)");
            }
          }

          @Override
          public void createDirectoryAndParents(PathFragment path) throws IOException {
            check(path);
            super.createDirectoryAndParents(path);
          }

          @Override
          public OutputStream getOutputStream(PathFragment path, boolean append, boolean internal)
              throws IOException {
            check(path);
            return super.getOutputStream(path, append, internal);
          }
        });
  }

  @Test
  public void freeSpace_failsWithoutTheTrashOnlyIfSpaceIsMissing() throws Exception {
    var cachePath = newCachePathWithout(LocalRepoContentsCache.TRASH_PATH);
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.setMinFreeSpace(1000, minFreeSpace -> {});

    cache.createFreeSpaceIdleTask(500).run();
    cache.freeSpaceDuringCommand();
    assertThrows(IdleTaskException.class, () -> cache.createFreeSpaceIdleTask(1000).run());

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_createsTheLockFileAgainWhenSpaceIsMissing() throws Exception {
    var cachePath = newCachePathWithout(LocalRepoContentsCache.FREE_SPACE_LOCK_PATH);
    var repo = addSizedRepo(cachePath, "a", 1000, 100);

    freeSpace(cachePath, 500);
    assertThat(repo.exists()).isTrue();

    freeSpace(cachePath, 1000);
    assertThat(repo.exists()).isFalse();
  }

  @Test
  public void freeSpace_deletesNothingWithoutTheLockFile() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    root(cachePath)
        .getChild(LocalRepoContentsCache.FREE_SPACE_LOCK_PATH)
        .createDirectoryAndParents();

    assertThrows(IdleTaskException.class, () -> freeSpace(cachePath, 1000));

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_deletesNothingIfTheTrashIsAFile() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    FileSystemUtils.writeContentAsLatin1(
        root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH), "");

    freeSpace(cachePath, 1000);

    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpaceDuringCommand_doesNotDeleteAgainForSpaceThatIsFreedLate()
      throws Exception {
    var cachePath = newCachePath();
    var first = addSizedRepo(cachePath, "a", 1000, 100);
    var second = addSizedRepo(cachePath, "b", 1000, 200);
    var third = addSizedRepo(cachePath, "c", 1000, 300);
    var cache = newCache(cachePath);
    var usable = new AtomicLong(1000);
    cache.setUsableSpace(path -> usable.get());
    cache.setMinFreeSpace(2000, minFreeSpace -> {});

    cache.freeSpaceDuringCommand();
    cache.freeSpaceDuringCommand();
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isTrue();

    // The command used up more space.
    usable.set(500);
    cache.freeSpaceDuringCommand();
    cache.createFreeSpaceIdleTask(2000).run();
    assertThat(second.exists()).isFalse();
    assertThat(third.exists()).isTrue();

    // The next command starts over.
    cache.setMinFreeSpace(2000, minFreeSpace -> {});
    cache.freeSpaceDuringCommand();
    assertThat(third.exists()).isFalse();
  }

  @Test
  public void freeSpaceDuringCommand_doesNotDeleteAgainIfLessThanHalfOfTheSpaceIsFree()
      throws Exception {
    var cachePath = newCachePath();
    addSizedRepo(cachePath, "a", 1000, 100);
    addSizedRepo(cachePath, "b", 1000, 200);
    addSizedRepo(cachePath, "c", 1000, 300);
    var fourth = addSizedRepo(cachePath, "d", 1000, 400);
    var fifth = addSizedRepo(cachePath, "e", 1000, 500);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 1000);
    cache.setMinFreeSpace(5000, minFreeSpace -> {});

    cache.freeSpaceDuringCommand();
    cache.freeSpaceDuringCommand();

    assertThat(fourth.exists()).isFalse();
    assertThat(fifth.exists()).isTrue();
  }

  @Test
  public void freeSpaceDuringCommand_deletesMoreIfTheSpaceIsFreedAtOnceButUsedUp()
      throws Exception {
    var cachePath = newCachePath();
    var first = addSizedRepo(cachePath, "a", 1000, 100);
    var second = addSizedRepo(cachePath, "b", 1000, 200);
    var third = addSizedRepo(cachePath, "c", 1000, 300);
    var fourth = addSizedRepo(cachePath, "d", 1000, 400);
    var cache = newCache(cachePath);
    // The space of the first two is free at once, but another process writes 1000 bytes meanwhile.
    cache.setUsableSpace(path -> second.exists() ? 8000 : 9000);
    cache.setMinFreeSpace(10_000, minFreeSpace -> {});

    cache.freeSpaceDuringCommand();
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isFalse();
    assertThat(third.exists()).isTrue();

    cache.freeSpaceDuringCommand();
    assertThat(third.exists()).isFalse();
    assertThat(fourth.exists()).isTrue();
  }

  @Test
  public void freeSpaceDuringCommand_deletesMoreForWhatWasWrittenDuringTheLastCheck()
      throws Exception {
    var cachePath = newCachePath();
    var first = addSizedRepo(cachePath, "a", 1000, 100);
    var second = addSizedRepo(cachePath, "b", 1000, 200);
    var third = addSizedRepo(cachePath, "c", 1000, 300);
    var fourth = addSizedRepo(cachePath, "d", 1000, 400);
    var cache = newCache(cachePath);
    // Another process writes 3000 bytes while the first entry is deleted.
    cache.setUsableSpace(path -> first.exists() ? 9000 : 7000);
    cache.setMinFreeSpace(10_000, minFreeSpace -> {});

    cache.freeSpaceDuringCommand();
    assertThat(first.exists()).isFalse();
    assertThat(second.exists()).isTrue();

    cache.freeSpaceDuringCommand();
    assertThat(second.exists()).isFalse();
    assertThat(third.exists()).isFalse();
    assertThat(fourth.exists()).isTrue();
  }

  @Test
  public void freeSpace_checksTheCheaperCacheOnAnotherDisk() throws Exception {
    var cachePath = newCachePath();
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 1000);
    var cheaperCacheRequests = new ArrayList<Long>();
    cache.setMinFreeSpace(1000, cheaperCacheRequests::add);

    cache.freeSpaceDuringCommand();
    assertThat(cheaperCacheRequests).containsExactly(1000L);
    cache.createFreeSpaceIdleTask(1000).run();
    assertThat(cheaperCacheRequests).containsExactly(1000L, 1000L);
    assertThat(repo.exists()).isTrue();
  }

  @Test
  public void freeSpace_keepsTheEntriesOfAProgramHoweverLongItRuns() throws Exception {
    var cachePath = newCachePath();
    var used = addSizedRepo(cachePath, "a", 1000, 100);
    // Only a lease keeps an entry, not that it was used just now.
    var unused = addSizedRepo(cachePath, "b", 1000, System.currentTimeMillis() * 1_000_000);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, "a", used))).isEmpty();
    var execLock = cache.handOverLeases().stream().collect(onlyElement());
    cache.endCommand();
    // As if the program had been running for years.
    used.replaceName(used.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)
        .setLastModifiedTimeNanos(100);

    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(used.exists()).isTrue();
    assertThat(unused.exists()).isFalse();

    execLock.release();
    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(used.exists()).isFalse();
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
  public void endCommand_marksLinkedEntriesThatOnlyAQueryUsedAsLoaded() throws Exception {
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(false);
    cache.startCommand();
    CandidateRepo entry = useOldEntry(cache, cachePath, "hash");
    cache.recordHit("repo", entry);
    cache.endCommand();
    Path loadedFile = loadedFile(entry.contentsDir());
    loadedFile.setLastModifiedTimeNanos(OLD_MTIME_NANOS);

    // Skyframe may reuse the repo without looking it up again.
    cache.startCommand();
    cache.endCommand();

    assertThat(loadedFile.getLastModifiedTimeNanos()).isGreaterThan(OLD_MTIME_NANOS);
    // The limits on the age and the size don't count a query as a use.
    assertThat(recordedInputsMtime(entry)).isEqualTo(OLD_MTIME_NANOS);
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
  public void endCommand_recordsAQueryAgainAfterThatFailed() throws Exception {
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
    cache.endCommand();

    assertThat(loadedFile.exists()).isTrue();
    // From now on the recorded use counts again.
    linkAnotherEntry(cache, cachePath, "repo");
    loadedFile.setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void endCommand_refreshesAnEntryAgainAfterThatFailed() throws Exception {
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
    cache.endCommand();

    assertThat(recordedInputsMtime(entry)).isGreaterThan(OLD_MTIME_NANOS);
    linkAnotherEntry(cache, cachePath, "repo");
    entry.recordedInputsFile().setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    cache.createFreeSpaceIdleTask(1).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  private void linkAnotherEntry(LocalRepoContentsCache cache, Path cachePath, String repoName)
      throws Exception {
    cache.startCommand();
    cache.recordHit(repoName, useOldEntry(cache, cachePath, "other"));
    cache.endCommand();
  }

  @Test
  public void freeSpace_keepsTheEntriesTheReposOfThisServerLink() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.startCommand();
    cache.recordHit("repo", candidate(cache, "a", linked));
    cache.endCommand();

    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();

    cache.forgetLink("repo");
    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isFalse();
  }

  @Test
  public void freeSpace_keepsTheEntriesTheReposOfAnEarlierServerLink() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "linked", linked);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);

    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isTrue();
    // It isn't measured in vain.
    assertThat(sizeFile(linked).exists()).isFalse();
    assertThat(unlinked.exists()).isFalse();

    cache.forgetLinkOnDisk("linked");
    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isFalse();
  }

  @Test
  public void freeSpace_doesNotMarkAnEntryAsUsedThatItKeepsForItsLink() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, Duration.ofSeconds(1).toNanos());
    linkRepo(cachePath, "repo", linked);
    var entryDir = linked.getParentDirectory();
    var inputs = entryDir.getChild(uuidOf("repo") + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    long mtimeNanos = inputs.getLastModifiedTimeNanos();
    var files = entryDir.getDirectoryEntries();
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    cache.setMinFreeSpace(1_000_000, minFreeSpace -> {});

    cache.startCommand();
    cache.freeSpaceDuringCommand();
    assertThat(leasedEntries(cachePath)).isEmpty();
    cache.endCommand();
    cache.startCommand();
    cache.endCommand();

    assertThat(inputs.getLastModifiedTimeNanos()).isEqualTo(mtimeNanos);
    assertThat(entryDir.getDirectoryEntries()).containsExactlyElementsIn(files);
    // Garbage collection by age doesn't look at the links.
    runGc(cache);
    assertThat(linked.exists()).isFalse();
  }

  @Test
  public void freeSpace_readsTheLinksIntoEachCachePath() throws Exception {
    var dir = newCachePath();
    var cachePath = dir.getChild("cache");
    var otherCachePath = dir.getChild("other");
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var linkedInOther = addSizedRepo(otherCachePath, "a", 1000, 100);
    linkRepo(cachePath, "repo", linked);
    linkRepo(cachePath, "repo_in_other", linkedInOther);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);

    cache.createFreeSpaceIdleTask(1_000_000).run();
    cache.setPath(otherCachePath);
    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isTrue();
    assertThat(linkedInOther.exists()).isTrue();
  }

  @Test
  public void freeSpace_keepsTheEntryOfALinkWithAnotherSpellingOfTheCachePath() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    var alias = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("alias");
    alias.createSymbolicLink(cachePath);
    linkRepo(cachePath, "repo", alias.getRelative(linked.relativeTo(cachePath)));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);

    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
  }

  @Test
  public void limits_keepAnEntryLinkedBeforeTheCacheGotAnotherName() throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var repoRoot = linkRepo(cachePath, "repo", linked);
    var alias = TestUtils.createUniqueTmpDir(cachePath.getFileSystem()).getChild("alias");
    alias.createSymbolicLink(cachePath);
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("repo", repoRoot)).isEqualTo(LinkedEntry.USABLE);
    cache.endCommand();
    cache.setPath(alias);
    cache.setUsableSpace(path -> 500);
    cache.setMinFreeSpace(1_000_000, minFreeSpace -> {});

    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    cache.startCommand();
    cache.freeSpaceDuringCommand();
    cache.endCommand();
    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();

    unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    cache.createFreeSpaceIdleTask(1_000_000).run();
    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();

    unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();
    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
  }

  @Test
  public void gc_deletesOldEntriesButIgnoresTheSizeLimitIfTheReposCannotBeListed()
      throws Exception {
    var isUnreadable = new AtomicBoolean(true);
    var cachePath = newCachePathWithUnreadableRepos(isUnreadable);
    var old = addSizedRepo(cachePath, "a", 1000, 100);
    var oldLayout = addSizedOldLayoutEntry(cachePath, "b", 1000, 100);
    long now = Instant.now().toEpochMilli() * 1_000_000;
    var linked = addSizedRepo(cachePath, "c", 1000, now);
    var unlinked = addSizedRepo(cachePath, "d", 1000, now);
    linkRepo(cachePath, "repo", linked);
    var task = newCache(cachePath).createGcIdleTask(Duration.ofDays(1), 500, Duration.ZERO);

    task.run();

    assertThat(old.exists()).isFalse();
    assertThat(oldLayout.exists()).isFalse();
    assertThat(root(cachePath).getRelative(LocalRepoContentsCache.TRASH_PATH).getDirectoryEntries())
        .isEmpty();
    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isTrue();

    isUnreadable.set(false);
    task.run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
  }

  @Test
  public void gc_maxSizeKeepsTheEntriesOfTheOldLayoutTheReposOfAnEarlierServerLink()
      throws Exception {
    var cachePath = newCachePath();
    var linked = addSizedOldLayoutEntry(cachePath, "a", 1000, 100);
    var unlinked = addSizedOldLayoutEntry(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "repo", linked);
    var cache = newCache(cachePath);

    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();

    cache.forgetLinkOnDisk("repo");
    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linked.exists()).isFalse();
  }

  @Test
  public void gc_maxSizeSkipsOnlyALinkThatCannotBeRead() throws Exception {
    var isUnreadable = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public PathFragment readSymbolicLink(PathFragment path) throws IOException {
                if (isUnreadable.get() && path.getBaseName().equals("unreadable")) {
                  throw new IOException(path + " (Permission denied)");
                }
                return super.readSymbolicLink(path);
              }
            });
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "repo", linked);
    var unreadable = linkRepo(cachePath, "unreadable", addSizedRepo(cachePath, "c", 1000, 300));
    var cache = newCache(cachePath);

    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
    // Its repo is fetched again.
    isUnreadable.set(false);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("unreadable", unreadable)).isEqualTo(LinkedEntry.UNUSABLE);
    cache.endCommand();
  }

  @Test
  public void freeSpace_deletesNothingIfTheReposCannotBeListed() throws Exception {
    var isUnreadable = new AtomicBoolean(true);
    var cachePath = newCachePathWithUnreadableRepos(isUnreadable);
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "repo", linked);
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);
    var task = cache.createFreeSpaceIdleTask(1_000_000);

    cache.startCommand();
    cache.endCommand();
    assertThrows(IdleTaskException.class, task::run);

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isTrue();

    isUnreadable.set(false);
    task.run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
  }

  @Test
  public void freeSpace_skipsOnlyALinkThatCannotBeRead() throws Exception {
    var isUnreadable = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public PathFragment readSymbolicLink(PathFragment path) throws IOException {
                if (isUnreadable.get() && path.getBaseName().equals("unreadable")) {
                  throw new IOException(path + " (Permission denied)");
                }
                return super.readSymbolicLink(path);
              }
            });
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var unlinked = addSizedRepo(cachePath, "b", 1000, 200);
    linkRepo(cachePath, "repo", linked);
    var unreadable = linkRepo(cachePath, "unreadable", addSizedRepo(cachePath, "c", 1000, 300));
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 500);

    cache.createFreeSpaceIdleTask(1_000_000).run();

    assertThat(linked.exists()).isTrue();
    assertThat(unlinked.exists()).isFalse();
    // Its repo is fetched again.
    isUnreadable.set(false);
    cache.startCommand();
    assertThat(cache.useLinkedEntry("unreadable", unreadable)).isEqualTo(LinkedEntry.UNUSABLE);
    cache.endCommand();
  }

  @Test
  public void startCommand_readsTheLinksOnce() throws Exception {
    var listings = new AtomicInteger();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                if (path.getBaseName().equals("external")) {
                  listings.incrementAndGet();
                }
                return super.getDirectoryEntries(path);
              }
            });
    linkRepo(cachePath, "repo", addSizedRepo(cachePath, "a", 1000, 100));
    var cache = newCache(cachePath);

    cache.startCommand();
    assertThat(cache.getReposWithLinks()).containsExactly("repo");
    cache.endCommand();
    cache.createGcIdleTask(Duration.ZERO, 500, Duration.ZERO).run();
    cache.startCommand();
    cache.endCommand();

    assertThat(listings.get()).isEqualTo(1);
  }

  @Test
  public void freeSpace_countsOnlyWhatDeletingHardLinkedFilesFrees() throws Exception {
    // Windows has no link counts.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    var linked = addSizedRepo(cachePath, "a", 1000, 100);
    var partlyLinked = addSizedRepo(cachePath, "b", 1000, 200);
    var oldest = addSizedRepo(cachePath, "c", 1000, 300);
    var newest = addSizedRepo(cachePath, "d", 1000, 400);
    // The files of repos in output bases, which stay on disk.
    var outputBase = cachePath.getParentDirectory().getChild(cachePath.getBaseName() + "_repos");
    outputBase.createDirectory();
    linked.getChild("data").createHardLink(outputBase.getChild("a"));
    linked.getChild("symlink").createSymbolicLink(PathFragment.create("data"));
    partlyLinked.getChild("data").createHardLink(outputBase.getChild("b"));
    // Links within an entry go away with it.
    oldest.getChild("data").createHardLink(oldest.getChild("data2"));
    FileSystemUtils.writeContent(partlyLinked.getChild("own"), new byte[10]);

    // 500 bytes are missing.
    freeSpace(cachePath, 1000);

    // Deleting it would free nothing.
    assertThat(linked.exists()).isTrue();
    assertThat(partlyLinked.exists()).isFalse();
    assertThat(oldest.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void linkIntoCache_linksOnlyTheGivenPaths() throws Exception {
    Path outputBase = newCachePath();
    Path repoDir = addFetchedRepo(outputBase);
    repoDir.getChild("link").createSymbolicLink(PathFragment.create("sub/data"));
    // Written by an action that isn't sandboxed.
    repoDir.getChild("__pycache__").createDirectory();
    FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/added"), "added");
    var cache = newCache(outputBase.getChild("cache"));

    cache.linkIntoCache(
        repoDir,
        ImmutableList.of(
            PathFragment.create("link"),
            PathFragment.create("sub"),
            PathFragment.create("sub/data")),
        outputBase.getRelative("external/@repo.marker"),
        hash('a'),
        new StoredEventHandler());

    Path entry = cache.getCandidateRepos(hash('a')).get(0).contentsDir();
    assertThat(entry.getDirectoryEntries())
        .containsExactly(entry.getChild("link"), entry.getChild("sub"));
    assertThat(entry.getChild("sub").getDirectoryEntries())
        .containsExactly(entry.getRelative("sub/data"));
    assertThat(FileSystemUtils.readContent(entry.getChild("link"), ISO_8859_1)).isEqualTo("data");
    assertThat(repoDir.getRelative("sub/added").exists()).isTrue();
  }

  @Test
  public void freeSpace_skipsAHashDirectoryItCannotRead() throws Exception {
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithUnreadableHash("unreadable"));
    var unreadable = addSizedRepo(cachePath, "unreadable", 1000, 100);
    var readable = addSizedRepo(cachePath, "readable", 1000, 200);

    freeSpace(cachePath, 1000);

    assertThat(unreadable.exists()).isTrue();
    assertThat(readable.exists()).isFalse();
  }

  /** Returns a file system on which the contents directory of {@link #addSizedRepo} is stuck. */
  private static JavaIoFileSystem fileSystemWithStuckRepo(String hashLabel) {
    return fileSystemWithStuckRepo(hashLabel, new AtomicBoolean(true));
  }

  private static JavaIoFileSystem fileSystemWithStuckRepo(String hashLabel, AtomicBoolean isStuck) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
        // As on Windows while a process has a file in the directory open.
        if (isStuck.get() && sourcePath.endsWith(PathFragment.create(id(hashLabel, "repo")))) {
          throw new IOException(sourcePath + " (Permission denied)");
        }
        super.renameTo(sourcePath, targetPath);
      }
    };
  }

  private static void assertUsable(Path cachePath, String hashLabel, Path repo) throws Exception {
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(candidate(cache, hashLabel, repo))).isEmpty();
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

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 1500, Duration.ZERO).run();

    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
    assertUsable(cachePath, "a", stuck);
  }

  @Test
  public void sizeLimit_leavesWhatItCouldNotDeleteToTheNextAddedEntry() throws Exception {
    var fileIsOpen = new AtomicBoolean(true);
    var accesses = new AtomicInteger();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
                accesses.incrementAndGet();
                return super.getDirectoryEntries(path);
              }

              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (fileIsOpen.get() && isUnused(sourcePath)) {
                  throw new IOException("in use");
                }
                super.renameTo(sourcePath, targetPath);
              }

              private boolean isUnused(PathFragment path) {
                return path.getBaseName().equals(uuidOf("orphan"))
                    || path.getBaseName().equals(hashOf("shared"));
              }

              @Override
              public void deleteTree(PathFragment path) throws IOException {
                if (fileIsOpen.get() && path.getBaseName().equals("leftover")) {
                  throw new IOException("in use");
                }
                super.deleteTree(path);
              }
            });
    var orphan =
        addContents(root(cachePath).getRelative(id("a", "orphan")), /* readOnly= */ false);
    var shared =
        addContents(
            root(cachePath)
                .getRelative(LocalRepoContentsCache.SHARED_CONTENTS_DIR + "/" + hashOf("shared")),
            /* readOnly= */ false);
    // Linked longer ago than the resolution of file times.
    shared.setLastModifiedTimeNanos(1);
    var trash = root(cachePath).getChild(LocalRepoContentsCache.TRASH_PATH);
    trash.getChild("leftover").createDirectoryAndParents();
    var cache = newCache(cachePath);
    addFetchedRepo(cache, cachePath, "b");
    cache.createSizeLimitIdleTask(5000).run();
    assertThat(orphan.exists()).isTrue();
    assertThat(shared.exists()).isTrue();
    assertThat(trash.getDirectoryEntries()).hasSize(1);

    // Otherwise each command would cause a full pass for as long as they are there.
    accesses.set(0);
    cache.createSizeLimitIdleTask(5000).run();

    assertThat(accesses.get()).isEqualTo(0);

    fileIsOpen.set(false);
    addFetchedRepo(cache, cachePath, "c");
    cache.createSizeLimitIdleTask(5000).run();

    assertThat(orphan.exists()).isFalse();
    assertThat(shared.exists()).isFalse();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void sizeLimit_keepsNewerEntriesThanOneItCannotMove() throws Exception {
    var isStuck = new AtomicBoolean(true);
    var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithStuckRepo("a", isStuck));
    var stuck = addSizedRepo(cachePath, "a", 5000, 100);
    if (OS.getCurrent() != OS.WINDOWS) {
      stuck.setWritable(false);
    }
    boolean writable = stuck.isWritable();
    var middle = addSizedRepo(cachePath, "b", 1000, 200);
    var newest = addSizedRepo(cachePath, "c", 1000, 300);
    var cache = newCache(cachePath);
    var unused = addFetchedRepo(cache, cachePath, "d");

    cache.createSizeLimitIdleTask(2500).run();

    assertThat(stuck.exists()).isTrue();
    assertThat(stuck.isWritable()).isEqualTo(writable);
    assertThat(middle.exists()).isFalse();
    assertThat(newest.exists()).isTrue();

    isStuck.set(false);
    cache.createSizeLimitIdleTask(2500).run();

    assertThat(stuck.exists()).isFalse();
    assertThat(newest.exists()).isTrue();
  }

  @Test
  public void sizeLimit_deletesNoEntryBecauseOfOneItCannotMove() throws Exception {
    for (long mtimeNanos : new long[] {100, 300, 500}) {
      var cachePath = TestUtils.createUniqueTmpDir(fileSystemWithStuckRepo("a"));
      var inUse = addSizedRepo(cachePath, "a", 5000, mtimeNanos);
      var older = addSizedRepo(cachePath, "b", 1000, 200);
      var newer = addSizedRepo(cachePath, "c", 1000, 400);
      var cache = newCache(cachePath);
      var added = addFetchedRepo(cache, cachePath, "d");

      cache.createSizeLimitIdleTask(3500).run();

      assertThat(older.exists()).isTrue();

      for (int i = 0; i < 2; i++) {
        cache.createSizeLimitIdleTask(2500).run();

        assertThat(inUse.exists()).isTrue();
        assertThat(older.exists()).isFalse();
        assertThat(newer.exists()).isTrue();
        assertThat(added.exists()).isTrue();
      }
    }
  }

  @Test
  public void sizeLimit_deletesAllEntriesOlderThanTheFirstOneThatDoesNotFit() throws Exception {
    var cachePath = newCachePath();
    var oldest = addSizedRepo(cachePath, "a", 500, 100);
    var large = addSizedRepo(cachePath, "b", 2000, 200);
    var cache = newCache(cachePath);
    var added = addFetchedRepo(cache, cachePath, "c");

    cache.createSizeLimitIdleTask(2500).run();

    assertThat(oldest.exists()).isFalse();
    assertThat(large.exists()).isFalse();
    assertThat(added.exists()).isTrue();
  }

  @Test
  public void sizeLimit_doesNotCountContentsThatADeadServerDeleted() throws Exception {
    var cachePath = newCachePath();
    var older = addSizedRepo(cachePath, "a", 1000, 100);
    var deleted = addSizedRepo(cachePath, "b", 1000, 200);
    var cache = newCache(cachePath);
    var added = addFetchedRepo(cache, cachePath, "c");
    FileSystemUtils.writeContentAsLatin1(sizeFile(deleted), "1000");
    deleted.deleteTree();

    cache.createSizeLimitIdleTask(2500).run();

    assertThat(older.exists()).isTrue();
    assertThat(added.exists()).isTrue();
  }

  /** Adds two entries that share contents of the given size, and returns their links to them. */
  private static ImmutableList<Path> addSharedContents(
      Path cachePath, String label, int size, long mtimeNanos) throws IOException {
    var shared =
        root(cachePath)
            .getRelative(LocalRepoContentsCache.SHARED_CONTENTS_DIR)
            .getChild(hashOf(label));
    shared.createDirectoryAndParents();
    FileSystemUtils.writeContent(shared.getChild("data"), new byte[size]);
    shared.setLastModifiedTimeNanos(1);
    var links =
        ImmutableList.of(
            addSizedRepo(cachePath, label + "x", 0, mtimeNanos),
            addSizedRepo(cachePath, label + "y", 0, 1));
    for (Path link : links) {
      link.deleteTree();
      link.createSymbolicLink(
          PathFragment.create("../" + LocalRepoContentsCache.SHARED_CONTENTS_DIR)
              .getRelative(shared.getBaseName()));
    }
    return links;
  }

  @Test
  public void sizeLimit_finishesAfterAnInterruptionAtEachDeletion() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                super.renameTo(sourcePath, targetPath);
                if (sourcePath.getBaseName().equals(uuidOf("repo"))) {
                  // As a new command does.
                  Thread.currentThread().interrupt();
                }
              }
            });
    var repos = new ArrayList<Path>();
    for (int i = 1; i <= 3; i++) {
      repos.add(addSizedRepo(cachePath, "" + i, 1000, 100 * i));
    }
    var cache = newCache(cachePath);
    addFetchedRepo(cache, cachePath, "added");

    // Each run deletes the newest of these, which doesn't fit.
    for (var repo : Lists.reverse(repos)) {
      assertThat(repo.exists()).isTrue();
      assertThrows(InterruptedException.class, () -> cache.createSizeLimitIdleTask(1500).run());
      assertThat(repo.exists()).isFalse();
    }
    cache.createSizeLimitIdleTask(1500).run();

    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void sizeLimit_deletesTheFirstThatDoesNotFitAndThenAllOlderOnes() throws Exception {
    for (int seed = 0; seed < 300; seed++) {
      var test = new RandomSizeLimitTest(seed);
      try {
        test.run();
      } catch (Exception | AssertionError e) {
        throw new AssertionError("seed " + seed + ", " + test, e);
      }
    }
  }

  private static final class RandomSizeLimitTest extends JavaIoFileSystem {
    private static final class Entry {
      Path contentsDir;
      List<Path> links;
      int size;
      long lastUse;

      boolean open;
      boolean deleted;

      // These only hold for the current run.
      long lastUseAtStart;
      boolean foundOpen;
      boolean inUse;
      boolean deletedByThisRun;

      static Path recordedInputsFile(Path link) {
        return link.replaceName(link.getBaseName() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
      }

      @Override
      public String toString() {
        return "%d@%d%s%s%s"
            .formatted(
                size,
                lastUse,
                open ? " open" : "",
                inUse ? " in use" : "",
                deleted ? " deleted" : "");
      }
    }

    private final Random random;
    private final int limit;
    private final ArrayList<Entry> entries = new ArrayList<>();
    private Path cachePath;
    private long now;
    private boolean running;

    RandomSizeLimitTest(int seed) {
      super(DigestHashFunction.SHA256);
      random = new Random(seed);
      limit = 1000 + 100 * random.nextInt(50);
    }

    void run() throws Exception {
      cachePath = TestUtils.createUniqueTmpDir(this);
      int count = 2 + random.nextInt(6);
      for (int i = 0; i < count; i++) {
        var entry = new Entry();
        entry.size = 100 * (1 + random.nextInt(25));
        entry.lastUse = now += 100;
        entry.open = random.nextInt(4) == 0;
        if (OS.getCurrent() != OS.WINDOWS && random.nextInt(4) == 0) {
          entry.links = addSharedContents(cachePath, "" + i, entry.size, entry.lastUse);
          entry.contentsDir =
              root(cachePath)
                  .getRelative(LocalRepoContentsCache.SHARED_CONTENTS_DIR)
                  .getChild(hashOf("" + i));
        } else {
          entry.contentsDir =
              random.nextInt(4) == 0
                  ? addSizedOldLayoutEntry(cachePath, "" + i, entry.size, entry.lastUse)
                  : addSizedRepo(cachePath, "" + i, entry.size, entry.lastUse);
          entry.links = ImmutableList.of(entry.contentsDir);
        }
        entries.add(entry);
      }
      var cache = newCache(cachePath);
      var linked = new Entry();
      linked.contentsDir = addFetchedRepo(cache, cachePath, "linked");
      linked.links = ImmutableList.of(linked.contentsDir);
      linked.size = 1000;
      linked.lastUse = Long.MAX_VALUE;
      entries.add(linked);

      boolean interrupted;
      do {
        for (Entry entry : entries) {
          entry.lastUseAtStart = entry.lastUse;
          entry.foundOpen = false;
          entry.inUse = entry == linked;
          entry.deletedByThisRun = false;
        }
        running = true;
        try {
          cache.createSizeLimitIdleTask(limit).run();
          interrupted = false;
        } catch (InterruptedException e) {
          interrupted = true;
        }
        // The run doesn't notice an interruption after its last deletion.
        Thread.interrupted();
        running = false;
        for (Entry entry : entries) {
          assertThat(entry.contentsDir.exists()).isEqualTo(!entry.deleted);
          for (Path link : entry.links) {
            assertThat(link.exists()).isEqualTo(!entry.deleted);
            assertThat(Entry.recordedInputsFile(link).exists()).isEqualTo(!entry.deleted);
            if (!entry.deleted) {
              // The contents, the recorded inputs and maybe the size.
              assertThat(link.getParentDirectory().getDirectoryEntries().size()).isAtMost(3);
            }
          }
        }
      } while (interrupted);
      assertThat(entries.stream().filter(entry -> !entry.foundOpen && isOlderThanADeleted(entry)))
          .isEmpty();
      if (countedSize() > limit) {
        assertThat(entries.stream().filter(entry -> !entry.foundOpen && canGo(entry))).isEmpty();
      }
    }

    private static boolean canGo(Entry entry) {
      return !entry.deleted && !entry.inUse;
    }

    private boolean isOlderThanADeleted(Entry entry) {
      return canGo(entry)
          && entries.stream()
              .anyMatch(
                  other ->
                      other.deletedByThisRun && other.lastUseAtStart > entry.lastUseAtStart);
    }

    private long countedSize() {
      return countedSize(entry -> true);
    }

    private long countedSize(Predicate<Entry> filter) {
      return entries.stream()
          .filter(entry -> !entry.deleted && !entry.foundOpen)
          .filter(filter)
          .mapToLong(entry -> entry.size)
          .sum();
    }

    private void checkIsNextToDelete(Entry entry) {
      if (isOlderThanADeleted(entry)) {
        for (Entry other : entries) {
          if (other.lastUseAtStart < entry.lastUseAtStart && canGo(other)) {
            assertThat(other.foundOpen).isTrue();
          }
        }
        return;
      }
      assertThat(
              countedSize(
                  other -> other.inUse || other.lastUseAtStart >= entry.lastUseAtStart))
          .isGreaterThan(limit);
      for (Entry newer : entries) {
        if (newer.lastUseAtStart > entry.lastUseAtStart && canGo(newer) && !newer.foundOpen) {
          assertThat(countedSize(other -> other.lastUseAtStart >= newer.lastUseAtStart))
              .isAtMost(limit);
        }
      }
    }

    @Override
    public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
      for (Entry entry : entries) {
        if (!running || !entry.contentsDir.asFragment().equals(sourcePath)) {
          continue;
        }
        assertThat(canGo(entry)).isTrue();
        if (entry.open) {
          entry.foundOpen = true;
          throw new IOException("in use");
        }
        checkIsNextToDelete(entry);
        entry.deleted = true;
        entry.deletedByThisRun = true;
        if (random.nextInt(4) == 0) {
          Thread.currentThread().interrupt();
        }
      }
      super.renameTo(sourcePath, targetPath);
    }

    @Override
    public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
      // Garbage collection reads the leases before it decides about an entry.
      if (running && path.getBaseName().equals(LocalRepoContentsCache.LEASES_PATH)) {
        actAsAnotherServer();
      }
      return super.getDirectoryEntries(path);
    }

    private void actAsAnotherServer() throws IOException {
      Entry entry = entries.get(random.nextInt(entries.size()));
      if (!canGo(entry)) {
        return;
      }
      switch (random.nextInt(8)) {
        case 0 -> {
          // Another server uses it in a command that ended.
          Path recordedInputsFile =
              Entry.recordedInputsFile(entry.links.get(random.nextInt(entry.links.size())));
          entry.lastUse = now += 100;
          recordedInputsFile.setLastModifiedTimeNanos(entry.lastUse);
          entry.inUse = true;
        }
        case 1 -> {
          // The size limit of another server deletes the oldest entry.
          Entry oldest =
              entries.stream()
                  .filter(other -> canGo(other) && !other.open)
                  .min(comparingLong(other -> other.lastUse))
                  .orElse(null);
          if (oldest != null && countedSize() > limit) {
            for (Path link : oldest.links) {
              Entry.recordedInputsFile(link).delete();
              link.deleteTree();
            }
            oldest.contentsDir.deleteTree();
            oldest.deleted = true;
          }
        }
        default -> {}
      }
    }

    @Override
    public String toString() {
      return "limit " + limit + ": " + entries;
    }
  }

  @Test
  public void sizeLimit_listsTheSharedContentsAsOftenForManyAsForOne() throws Exception {
    assumeUnixPermissions();
    var listings = new ArrayList<Integer>();
    for (int count : new int[] {1, 10}) {
      var listed = new AtomicInteger();
      var cachePath =
          TestUtils.createUniqueTmpDir(
              new JavaIoFileSystem(DigestHashFunction.SHA256) {
                @Override
                public Collection<String> getDirectoryEntries(PathFragment path)
                    throws IOException {
                  if (path.getBaseName().equals(LocalRepoContentsCache.SHARED_CONTENTS_DIR)) {
                    listed.incrementAndGet();
                  }
                  return super.getDirectoryEntries(path);
                }
              });
      for (int i = 0; i < count; i++) {
        addSharedContents(cachePath, "" + i, 1000, 100);
      }
      var cache = newCache(cachePath);
      var unused = addFetchedRepo(cache, cachePath, "added");

      cache.createSizeLimitIdleTask(100_000).run();

      listings.add(listed.get());
    }
    assertThat(listings.get(1)).isEqualTo(listings.get(0));
  }

  @Test
  public void limits_deleteContentsWithoutAnEntry() throws Exception {
    for (boolean limitsFreeSpace : new boolean[] {true, false}) {
      var cachePath = newCachePath();
      var repo = addSizedRepo(cachePath, "a", 1000, 100);
      var root = root(cachePath);
      var sharedContents =
          root.getRelative(LocalRepoContentsCache.SHARED_CONTENTS_DIR).getChild(hashOf("shared"));
      var leftovers =
          ImmutableList.of(
              // Of a server that died, or of an older Bazel that couldn't move them.
              root.getRelative(id("b", "orphan")),
              root.getRelative("_read_only_" + id("b", "orphan")),
              // Of a server that died while it shared the contents of the entry.
              repo.replaceName(repo.getBaseName() + ".unshared"),
              sharedContents);
      for (Path leftover : leftovers) {
        addContents(leftover, /* readOnly= */ false);
      }
      // Linked longer ago than the resolution of file times.
      sharedContents.setLastModifiedTimeNanos(1);
      var leased = addContents(root.getRelative(id("c", "leased")), /* readOnly= */ false);
      leases(cachePath).createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), id("c", "leased") + "\n");

      try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
        if (limitsFreeSpace) {
          freeSpace(cachePath, 501);
        } else {
          var cache = newCache(cachePath);
          var unused = addFetchedRepo(cache, cachePath, "d");
          cache.createSizeLimitIdleTask(1_000_000).run();
        }
      }

      for (Path leftover : leftovers) {
        assertWithMessage(leftover.getPathString()).that(leftover.exists()).isFalse();
      }
      assertThat(leased.exists()).isTrue();
      assertTrashIsEmpty(cachePath.getChild(root.getBaseName()));
    }
  }

  @Test
  public void gc_keepsAnEntryIfTheTrashWasDeleted() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (targetPath
                    .getParentDirectory()
                    .getBaseName()
                    .equals(LocalRepoContentsCache.TRASH_PATH)) {
                  throw new FileNotFoundException(targetPath + " (No such file or directory)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var repo = addSizedRepo(cachePath, "a", 1000, 1);

    runGc(newCache(cachePath));

    assertUsable(cachePath, "a", repo);
  }

  @Test
  public void gc_keepsAnEntryWhoseContentsCannotBeAccessed() throws Exception {
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public FileStatus stat(PathFragment path, boolean followSymlinks)
                  throws IOException {
                if (path.getBaseName().equals(uuidOf("repo"))) {
                  // As on Windows, whatever the reason is.
                  throw new FileNotFoundException(path + " (No such file or directory)");
                }
                return super.stat(path, followSymlinks);
              }

              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (sourcePath.getBaseName().equals(uuidOf("repo"))) {
                  throw new IOException(sourcePath + " (Access is denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    addRepo(cachePath, "first", "repo");

    runGc(newCache(cachePath));

    assertThat(newCache(cachePath).getCandidateRepos(hashOf("first"))).hasSize(1);
  }

  @Test
  public void sizeLimit_deletesWhatADeadServerLeft() throws Exception {
    var serverDies = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // After the first step of the deletion.
                if (serverDies.get() && sourcePath.getBaseName().equals(uuidOf("repo"))) {
                  throw new AssertionError("killed");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    var task = newCache(cachePath).createGcIdleTask(Duration.ZERO, 500, Duration.ZERO);
    assertThrows(AssertionError.class, task::run);
    assertThat(repo.exists()).isTrue();
    assertThat(newCache(cachePath).getCandidateRepos(hashOf("a"))).isEmpty();
    serverDies.set(false);
    var cache = newCache(cachePath);
    var unused = addFetchedRepo(cache, cachePath, "b");

    cache.createSizeLimitIdleTask(1_000_000).run();

    assertThat(repo.getParentDirectory().exists()).isFalse();
  }

  @Test
  public void freeSpace_deletesWhatADeadServerLeft() throws Exception {
    var serverDies = new AtomicBoolean(true);
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                // After the first step of the deletion.
                if (serverDies.get() && sourcePath.getBaseName().equals(uuidOf("repo"))) {
                  throw new AssertionError("killed");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var repo = addSizedRepo(cachePath, "a", 1000, 100);
    assertThrows(AssertionError.class, () -> freeSpace(cachePath, 1000));
    assertThat(repo.exists()).isTrue();
    assertThat(newCache(cachePath).getCandidateRepos(hashOf("a"))).isEmpty();
    serverDies.set(false);

    freeSpace(cachePath, 1000);

    assertThat(repo.getParentDirectory().exists()).isFalse();
  }

  @Test
  public void gc_keepsAnEntryItCannotMoveWhileAnotherServerDeletesTheTrash() throws Exception {
    var otherReachedTrash = new CountDownLatch(1);
    var entryIsMoving = new CountDownLatch(1);
    var otherServer = new AtomicReference<Future<?>>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public void renameTo(PathFragment sourcePath, PathFragment targetPath)
                  throws IOException {
                if (sourcePath.endsWith(PathFragment.create(id("a", "repo")))) {
                  entryIsMoving.countDown();
                  try {
                    otherServer.get().get();
                  } catch (InterruptedException | ExecutionException e) {
                    throw new AssertionError(e);
                  }
                  throw new IOException(sourcePath + " (Permission denied)");
                }
                super.renameTo(sourcePath, targetPath);
              }
            });
    var stuck = addSizedRepo(cachePath, "a", 1000, 100);
    // The other server waits after its orphan pass, without the lock, until the entry is moved.
    var otherFileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            if (path.getBaseName().equals(LocalRepoContentsCache.TRASH_PATH)) {
              otherReachedTrash.countDown();
              try {
                entryIsMoving.await();
              } catch (InterruptedException e) {
                throw new AssertionError(e);
              }
            }
            return super.getDirectoryEntries(path);
          }
        };
    // The disk is low at first, so the other server deletes the trash, which frees enough.
    var freeSpaceReads = new AtomicInteger();
    var other = newCache(otherFileSystem.getPath(cachePath.asFragment()));
    other.setUsableSpace(path -> freeSpaceReads.getAndIncrement() == 0 ? 0 : 1);

    try (var executor = Executors.newSingleThreadExecutor()) {
      otherServer.set(
          executor.submit(
              () -> {
                try {
                  other.createFreeSpaceIdleTask(1).run();
                } finally {
                  otherReachedTrash.countDown();
                }
                return null;
              }));
      try {
        otherReachedTrash.await();
        newCache(cachePath).createGcIdleTask(Duration.ZERO, 1, Duration.ZERO).run();
      } finally {
        entryIsMoving.countDown();
      }
      otherServer.get().get();
    }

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
    assertThat(cache.useEntry(entry)).isEmpty();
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
    return fetchRepo(cachePath, "hash", commandAnalyzes);
  }

  private static CandidateRepo fetchRepo(
      Path cachePath, String hashLabel, boolean commandAnalyzes) throws Exception {
    var fetched = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var repoRoot = addContents(fetched.getChild("repo"), /* readOnly= */ false);
    var marker = fetched.getChild("@repo.marker");
    FileSystemUtils.writeContentAsLatin1(marker, "inputs");
    var cache = newCache(cachePath);
    cache.setCommandAnalyzes(commandAnalyzes);
    cache.startCommand();
    var entry =
        cache.moveToCache("repo", repoRoot, marker, hashOf(hashLabel), new StoredEventHandler());
    cache.recordHit("repo", entry);
    cache.endCommand();
    return entry;
  }

  /** Runs a command that gets an entry from the cache. */
  private static void hitEntry(
      LocalRepoContentsCache cache, CandidateRepo entry, boolean commandAnalyzes) throws Exception {
    cache.setCommandAnalyzes(commandAnalyzes);
    cache.startCommand();
    assertThat(cache.useEntry(entry)).isEmpty();
    cache.recordHit("repo", entry);
    cache.endCommand();
  }

  private static void runGcWithDefaultMaxAge(Path cachePath) throws Exception {
    newCache(cachePath).createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();
  }

  /** Asserts that the limits delete an entry that only a query used, and used later, first. */
  private static void assertDeletedAfterEntriesOnlyQueriesUsed(
      Path cachePath, CandidateRepo entry) throws Exception {
    var queried = fetchRepo(cachePath, "queried", /* commandAnalyzes= */ false);

    // Each entry has 8 bytes.
    newCache(cachePath).createGcIdleTask(Duration.ZERO, 8, Duration.ZERO).run();

    assertThat(queried.contentsDir().exists()).isFalse();
    assertThat(entry.contentsDir().exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_maxSizeDeletesEntriesOnlyQueriesUsedFirst() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    letTimePass(entry, Duration.ofDays(2));

    assertDeletedAfterEntriesOnlyQueriesUsed(cachePath, entry);
  }

  @Test
  public void gc_maxSizeDeletesTheLeastRecentlyUsedOfTheEntriesOnlyQueriesUsed() throws Exception {
    var cachePath = newCachePath();
    var older = fetchRepo(cachePath, "older", /* commandAnalyzes= */ false);
    letTimePass(older, Duration.ofHours(1));
    var newer = fetchRepo(cachePath, "newer", /* commandAnalyzes= */ false);

    newCache(cachePath).createGcIdleTask(Duration.ZERO, 8, Duration.ZERO).run();

    // Nothing is left of it, not even the directory of its predeclared inputs hash.
    assertThat(older.contentsDir().getParentDirectory().exists()).isFalse();
    assertThat(newer.contentsDir().exists()).isTrue();
  }

  @Test
  public void freeSpace_deletesEntriesOnlyQueriesUsedFirst() throws Exception {
    var cachePath = newCachePath();
    var built = fetchRepo(cachePath, "built", /* commandAnalyzes= */ true);
    letTimePass(built, Duration.ofDays(2));
    var queried = fetchRepo(cachePath, "queried", /* commandAnalyzes= */ false);

    // Of which 500 bytes are free, so that the 8 bytes of one entry are missing.
    freeSpace(cachePath, 508);

    assertThat(queried.contentsDir().exists()).isFalse();
    assertThat(built.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_withoutLimits_keepsEntriesOnlyQueriesUsed() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));

    runGcWithDefaultMaxAge(cachePath);

    assertThat(entry.contentsDir().exists()).isTrue();
  }

  @Test
  public void gc_maxSizeCountsAnEntryABuildFetchedAsBuiltAfterAQuery() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    // A query that uses the entry later doesn't change that.
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));

    assertDeletedAfterEntriesOnlyQueriesUsed(cachePath, entry);
  }

  @Test
  public void gc_maxSizeCountsEntriesOfAQueryThatABuildOfAnotherServerUsedAsBuilt()
      throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofHours(1));
    hitEntry(newCache(cachePath), entry, /* commandAnalyzes= */ true);
    letTimePass(entry, Duration.ofDays(2));

    assertDeletedAfterEntriesOnlyQueriesUsed(cachePath, entry);
  }

  @Test
  public void gc_maxSizeCountsEntriesThatABuildUsedAsBuiltIfNoFileCanBeDeleted() throws Exception {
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

    assertDeletedAfterEntriesOnlyQueriesUsed(cachePath, entry);
  }

  @Test
  public void gc_maxSizeCountsEntriesOfAQueryThatABuildOfTheSameServerUsedAsBuilt()
      throws Exception {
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

    assertDeletedAfterEntriesOnlyQueriesUsed(cachePath, entry);
  }

  @Test
  public void gc_maxSizeKeepsEntriesOfAQueryARunningCommandUses() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ false);
    letTimePass(entry, Duration.ofDays(2));
    var cache = newCache(cachePath);
    cache.startCommand();
    assertThat(cache.useEntry(entry)).isEmpty();

    cache.createGcIdleTask(Duration.ofDays(14), 1, Duration.ZERO).run();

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
  public void gc_keepsAnEntryInsteadOfANewerIdenticalOneWithoutContents() throws Exception {
    var cachePath = newCachePath();
    var entry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    letTimePass(entry, Duration.ofHours(1));
    var incompleteEntry = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    incompleteEntry.contentsDir().deleteTree();

    runGcWithDefaultMaxAge(cachePath);

    assertThat(incompleteEntry.recordedInputsFile().exists()).isFalse();
    assertThat(entry.recordedInputsFile().exists()).isTrue();
    assertThat(entry.contentsDir().getRelative("sub/file").exists()).isTrue();
  }

  @Test
  public void gc_deletesAndMovesNothingThroughATrashThatIsASymlink() throws Exception {
    // Creating symlinks to directories needs a privilege on Windows.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    Path repo = addRepo(cachePath, "first", "repo");
    Path oldRepo = cachePath.getChild(hash('a')).getChild(uuidOf("old"));
    oldRepo.createDirectoryAndParents();
    oldRepo.setLastModifiedTimeNanos(1);
    var outside = TestUtils.createUniqueTmpDir(cachePath.getFileSystem());
    var files = ImmutableList.of(outside.getChild("file"), outside.getChild("gc-file"));
    for (Path file : files) {
      FileSystemUtils.writeContentAsLatin1(file, "data");
      file.setLastModifiedTimeNanos(1);
    }
    for (Path parent : ImmutableList.of(cachePath, root(cachePath))) {
      parent.getChild(LocalRepoContentsCache.TRASH_PATH).createSymbolicLink(outside);
    }
    var cache = newCache(cachePath);
    cache.setUsableSpace(path -> 0);

    cache.createGcIdleTask(Duration.ofDays(14), 1, Duration.ZERO).run();
    cache.createFreeSpaceIdleTask(1).run();

    assertThat(outside.getDirectoryEntries()).containsExactlyElementsIn(files);
    assertThat(repo.exists()).isTrue();
    assertThat(oldRepo.exists()).isTrue();
  }

  @Test
  public void endCommand_doesNotCreateACacheThatWasDeleted() throws Exception {
    // Windows can't delete the open lock file of the lease.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    var cachePath = newCachePath();
    var cache = newCache(cachePath);
    cache.startCommand();
    cachePath.deleteTree();

    cache.endCommand();

    assertThat(cachePath.exists()).isFalse();
  }

  @Test
  public void gc_readsTheLastUseOfEachEntryOnce() throws Exception {
    var reads = new ArrayList<String>();
    var cachePath =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public long getLastModifiedTimeNanos(PathFragment path, boolean followSymlinks)
                  throws IOException {
                if (path.getBaseName().endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)) {
                  reads.add(path.getBaseName());
                }
                return super.getLastModifiedTimeNanos(path, followSymlinks);
              }
            });
    var first = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    var second = fetchRepo(cachePath, /* commandAnalyzes= */ true);
    reads.clear();

    runGcWithDefaultMaxAge(cachePath);

    assertThat(reads)
        .containsExactly(
            first.recordedInputsFile().getBaseName(), second.recordedInputsFile().getBaseName());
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

    freeSpace(cachePath, 1000);

    assertThat(entry.contentsDir().getParentDirectory().exists()).isFalse();
  }

  private static LocalRepoContentsCache newCache(Path cachePath, boolean readOnly) {
    var cache = newCache(cachePath);
    cache.setReadOnly(readOnly);
    return cache;
  }

  /** Changes a fetched repo before it is moved into the cache. */
  @FunctionalInterface
  private interface RepoEdit {
    void apply(Path repoDir) throws IOException;
  }

  /**
   * Fetches the repo of {@link #addFetchedRepo} again and moves it into the cache under the
   * predeclared inputs hash {@code hashLabel}, as after an edit to a .bzl file the repo rule loads.
   */
  private static CandidateRepo fetchIntoCache(
      LocalRepoContentsCache cache, Path outputBase, String hashLabel, RepoEdit edit)
      throws IOException, InterruptedException {
    Path repoDir = outputBase.getRelative("external/repo");
    if (repoDir.isSymbolicLink()) {
      repoDir.delete();
    }
    edit.apply(addFetchedRepo(outputBase));
    return cache.moveToCache(
        "repo",
        repoDir,
        outputBase.getRelative("external/@repo.marker"),
        hashOf(hashLabel),
        new StoredEventHandler());
  }

  private static CandidateRepo fetchIntoCache(
      LocalRepoContentsCache cache, Path outputBase, String hashLabel)
      throws IOException, InterruptedException {
    return fetchIntoCache(cache, outputBase, hashLabel, repoDir -> {});
  }

  /** Runs a garbage collection that only deletes what no entry needs. */
  private static void collectIdle(LocalRepoContentsCache cache) throws Exception {
    cache.createGcIdleTask(Duration.ZERO, 0, Duration.ZERO).run();
  }

  private static Path sharedContentsDir(Path outputBase) {
    return root(outputBase.getChild("cache")).getChild(LocalRepoContentsCache.SHARED_CONTENTS_DIR);
  }

  private static ImmutableList<Path> sharedContents(Path outputBase) throws IOException {
    Path dir = sharedContentsDir(outputBase);
    if (!dir.exists()) {
      return ImmutableList.of();
    }
    var shared = ImmutableList.<Path>builder();
    for (Path path : dir.getDirectoryEntries()) {
      if (path.isDirectory(Symlinks.NOFOLLOW)) {
        shared.add(path);
      }
    }
    return shared.build();
  }

  private static boolean ownsContents(CandidateRepo entry) throws IOException {
    return entry.contentsDir().isDirectory(Symlinks.NOFOLLOW);
  }

  /** Like macOS, needs write permission on a directory for every rename of it. */
  private static class MacOsRenameFileSystem extends JavaIoFileSystem {
    MacOsRenameFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public void renameTo(PathFragment source, PathFragment target) throws IOException {
      if (isDirectory(source, /* followSymlinks= */ false) && !isWritable(source)) {
        throw new FileAccessException(source + " (Permission denied)");
      }
      super.renameTo(source, target);
    }
  }

  @Test
  public void gc_readOnly_sharesContentsWhereEveryRenameNeedsWritePermission() throws Exception {
    assumeUnixPermissions();
    Path outputBase = TestUtils.createUniqueTmpDir(new MacOsRenameFileSystem());
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).hasSize(1);
    Path shared = sharedContents(outputBase).get(0);
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(second.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(shared.isWritable()).isFalse();
    assertIntact(first, second);
  }

  private static void assumeUnixPermissions() {
    // Windows has no link counts, so entries stay writable there and are never shared.
    assumeFalse(OS.getCurrent() == OS.WINDOWS);
    assumeNotRoot();
  }

  /** {@link Path#chmod} sets only the permissions of the owner here. */
  private static void setMode(Path path, int mode) throws IOException {
    Files.setAttribute(path.getFileSystem().getNioPath(path.asFragment()), "unix:mode", mode);
  }

  private static int getMode(Path path) throws IOException {
    var nioPath = path.getFileSystem().getNioPath(path.asFragment());
    return (int) Files.getAttribute(nioPath, "unix:mode") & 0777;
  }

  /** Gives a repo of {@link #addFetchedRepo} the permissions that it has with umask 0. */
  private static void makeWritableByAll(Path repoDir) throws IOException {
    setMode(repoDir, 0777);
    setMode(repoDir.getChild("sub"), 0777);
    setMode(repoDir.getChild("BUILD"), 0666);
    setMode(repoDir.getRelative("sub/data"), 0666);
    setMode(repoDir.getChild("tool.sh"), 0777);
  }

  /** Returns when a path itself last changed, which {@link JavaIoFileSystem} doesn't know. */
  private static FileTime changeTime(Path path) throws IOException {
    return (FileTime)
        Files.getAttribute(
            path.getFileSystem().getNioPath(path.asFragment()),
            "unix:ctime",
            LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * Changes the file of a read-only contents directory, as a user with write permission could,
   * without changing its size.
   */
  private static void overwriteData(Path contentsDir) throws IOException {
    Path data = contentsDir.getRelative("sub/data");
    do {
      data.setWritable(true);
      FileSystemUtils.writeContentAsLatin1(data, "DATA");
      data.setWritable(false);
      // File times can be coarser than the time since the contents were made read-only, which
      // changed the directory last.
    } while (changeTime(data).compareTo(changeTime(contentsDir)) <= 0);
  }

  /** Returns whether a path is a child of the directory of shared contents. */
  private static boolean isInSharedContentsDir(PathFragment path) {
    PathFragment parent = path.getParentDirectory();
    return parent != null
        && parent.getBaseName().equals(LocalRepoContentsCache.SHARED_CONTENTS_DIR);
  }

  /** Asserts that every entry either owns its contents or links shared ones, intact. */
  private static void assertIntact(CandidateRepo... entries) throws IOException {
    for (var entry : entries) {
      assertThat(entry.recordedInputsFile().exists()).isTrue();
      assertThat(
              FileSystemUtils.readContent(
                  entry.contentsDir().getRelative("sub/data"), ISO_8859_1))
          .isEqualTo("data");
      assertThat(entry.contentsDir().getRelative("tool.sh").isExecutable()).isTrue();
      assertThat(entry.contentsDir().getRelative("sub/data").isWritable()).isFalse();
    }
  }

  @Test
  public void gc_readOnly_sharesTheContentsOfIdenticalEntries() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "before");
    var second = fetchIntoCache(cache, outputBase, "after");

    // Fetching doesn't hash.
    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertThat(sharedContents(outputBase)).isEmpty();

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).hasSize(1);
    Path shared = sharedContents(outputBase).get(0);
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(second.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(first, second);
    Path repoDir = outputBase.getRelative("external/repo");
    assertThat(FileSystemUtils.readContent(repoDir.getRelative("sub/data"), ISO_8859_1))
        .isEqualTo("data");
    assertThat(shared.isWritable()).isFalse();
    // The size counts once, for the shared contents.
    assertThat(sharedContentsDir(outputBase).getChild(shared.getBaseName() + ".size").exists())
        .isTrue();
    for (var entry : ImmutableList.of(first, second)) {
      assertThat(
              entry.contentsDir().getParentDirectory().getDirectoryEntries().stream()
                  .map(Path::getBaseName))
          .containsExactly(
              entry.contentsDir().getBaseName(), entry.recordedInputsFile().getBaseName());
    }
    assertTrashIsEmpty(root(outputBase.getChild("cache")));

    // A later identical entry links the shared contents too.
    var third = fetchIntoCache(cache, outputBase, "again");
    collectIdle(cache);

    assertThat(third.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(sharedContents(outputBase)).containsExactly(shared);
    assertIntact(first, second, third);
    assertTrashIsEmpty(root(outputBase.getChild("cache")));
  }

  @Test
  public void gc_readOnly_hashesOnlyEntriesOfTheSameSizeAsAnother() throws Exception {
    assumeUnixPermissions();
    var reads = new ArrayList<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            reads.add(path);
            return super.getInputStream(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    var larger =
        fetchIntoCache(
            cache,
            outputBase,
            "larger",
            repoDir ->
                FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), "more data"));

    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertThat(ownsContents(larger)).isTrue();
    assertThat(reads.stream().filter(read -> read.getBaseName().equals("data"))).isNotEmpty();
    assertThat(reads.stream().filter(read -> read.startsWith(larger.contentsDir().asFragment())))
        .isEmpty();
  }

  @Test
  public void gc_readOnly_keepsEntriesThatDifferInPermissionsApart() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var executable =
        fetchIntoCache(
            cache,
            outputBase,
            "executable",
            repoDir -> {
              setMode(repoDir.getChild("tool.sh"), 0755);
              setMode(repoDir.getChild("sub"), 0755);
            });
    var notExecutable =
        fetchIntoCache(
            cache,
            outputBase,
            "not-executable",
            repoDir -> {
              setMode(repoDir.getChild("tool.sh"), 0644);
              setMode(repoDir.getChild("sub"), 0755);
            });
    var notExecutableByOthers =
        fetchIntoCache(
            cache,
            outputBase,
            "not-executable-by-others",
            repoDir -> {
              setMode(repoDir.getChild("tool.sh"), 0744);
              setMode(repoDir.getChild("sub"), 0755);
            });
    var privateDirectory =
        fetchIntoCache(
            cache,
            outputBase,
            "private-directory",
            repoDir -> {
              setMode(repoDir.getChild("tool.sh"), 0755);
              setMode(repoDir.getChild("sub"), 0700);
            });

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).isEmpty();
    assertThat(ownsContents(executable)).isTrue();
    assertThat(ownsContents(notExecutable)).isTrue();
    assertThat(ownsContents(notExecutableByOthers)).isTrue();
    assertThat(ownsContents(privateDirectory)).isTrue();
  }

  @Test
  public void gc_readOnly_sharesEntriesWithTheSameSymlinksOnly() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    RepoEdit linkToA =
        repoDir -> repoDir.getChild("link").createSymbolicLink(PathFragment.create("a"));
    var first = fetchIntoCache(cache, outputBase, "first", linkToA);
    var second = fetchIntoCache(cache, outputBase, "second", linkToA);
    var otherTarget =
        fetchIntoCache(
            cache,
            outputBase,
            "other-target",
            repoDir -> repoDir.getChild("link").createSymbolicLink(PathFragment.create("b")));

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).hasSize(1);
    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertThat(ownsContents(otherTarget)).isTrue();
    assertThat(first.contentsDir().getChild("link").readSymbolicLink())
        .isEqualTo(PathFragment.create("a"));
  }

  @Test
  public void gc_readOnly_keepsEntriesApartWhoseSymlinkTargetsOnlyNormalizeToTheSamePath()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    // Both normalize to "c", but lead elsewhere if "a" or "b" is itself a symlink. Of the same
    // length, since that is the size of a symlink and only entries of the same size are hashed.
    var throughA = fetchIntoCache(cache, outputBase, "a", repoDir -> linkTo(repoDir, "a/../c"));
    var throughB = fetchIntoCache(cache, outputBase, "b", repoDir -> linkTo(repoDir, "b/../c"));

    collectIdle(cache);

    assertThat(ownsContents(throughA)).isTrue();
    assertThat(ownsContents(throughB)).isTrue();
    assertThat(sharedContents(outputBase)).isEmpty();
  }

  /** Creates a symlink without normalizing its target, which {@link PathFragment} does. */
  private static void linkTo(Path repoDir, String target) throws IOException {
    Path link = repoDir.getChild("link");
    Files.createSymbolicLink(
        link.getFileSystem().getNioPath(link.asFragment()), java.nio.file.Path.of(target));
  }

  @Test
  public void gc_readOnly_neverSharesAnEntryWithANamedPipe() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    RepoEdit addPipe =
        repoDir -> {
          try {
            assertThat(
                    new ProcessBuilder("mkfifo", repoDir.getChild("pipe").getPathString())
                        .inheritIO()
                        .start()
                        .waitFor())
                .isEqualTo(0);
          } catch (InterruptedException e) {
            throw new IOException(e);
          }
        };
    var first = fetchIntoCache(cache, outputBase, "first", addPipe);
    var second = fetchIntoCache(cache, outputBase, "second", addPipe);

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).isEmpty();
    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
  }

  @Test
  public void gc_readOnly_neverSharesAnEntryWithAHardlinkedFile() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    // As linked from the repository cache by --experimental_repository_cache_hardlinks, whose
    // files can be read-only, as here, so that a write through the other link still changes them.
    Path downloadCacheFile = outputBase.getChild("download_cache_file");
    FileSystemUtils.writeContentAsLatin1(downloadCacheFile, "downloaded");
    downloadCacheFile.chmod(0444);
    RepoEdit link = repoDir -> downloadCacheFile.createHardLink(repoDir.getChild("downloaded"));
    var first = fetchIntoCache(cache, outputBase, "first", link);
    var second = fetchIntoCache(cache, outputBase, "second", link);

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).isEmpty();
    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
  }

  @Test
  public void gc_readOnly_neverSharesContentsThatOthersCanWrite() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    setMode(first.contentsDir().getRelative("sub/data"), 0464);
    setMode(second.contentsDir().getRelative("sub/data"), 0464);

    collectIdle(cache);

    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertThat(sharedContents(outputBase)).isEmpty();
  }

  @Test
  public void gc_readOnly_sharesEntriesFetchedWithoutAUmask() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    RepoEdit writableByAll = LocalRepoContentsCacheTest::makeWritableByAll;
    var first = fetchIntoCache(cache, outputBase, "first", writableByAll);
    var second = fetchIntoCache(cache, outputBase, "second", writableByAll);

    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second);
  }

  @Test
  public void gc_readOnly_sharesEntriesWhoseRootHasASpecialModeBit() throws Exception {
    assumeUnixPermissions();
    Path outputBase = TestUtils.createUniqueTmpDir(FileSystems.getNativeFileSystem());
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    // Unlike the setgid bit, the owner can always set the sticky bit.
    RepoEdit sticky = repoDir -> setMode(repoDir, 01755);
    var first = fetchIntoCache(cache, outputBase, "first", sticky);
    var second = fetchIntoCache(cache, outputBase, "second", sticky);

    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second);
  }

  @Test
  public void gc_notReadOnly_keepsTheContentsInTheEntry() throws Exception {
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ false);
    var first = fetchIntoCache(cache, outputBase, "before");
    var second = fetchIntoCache(cache, outputBase, "after");

    collectIdle(cache);

    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertThat(sharedContents(outputBase)).isEmpty();
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfAnEntryThatACommandUses() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    // The repo links this entry, which the next command leases.
    var used = fetchIntoCache(cache, outputBase, "used");
    cache.startCommand();

    collectIdle(cache);

    assertThat(ownsContents(used)).isTrue();
    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();

    cache.endCommand();
    collectIdle(cache);

    assertThat(ownsContents(used)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(used, first, second);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfAnEntryUntilTheProgramThatUsesItHasExited()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    // The repo links this entry, which the next command leases.
    var used = fetchIntoCache(cache, outputBase, "used");
    cache.startCommand();
    var execLock = cache.handOverLeases().stream().collect(onlyElement());
    cache.endCommand();
    letTimePass(used, Duration.ofDays(1));

    collectIdle(cache);

    assertThat(ownsContents(used)).isTrue();
    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();

    execLock.release();
    collectIdle(cache);

    assertThat(ownsContents(used)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second, used);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfAnEntryLeasedSinceItWasHashed() throws Exception {
    assumeUnixPermissions();
    var used = new AtomicReference<PathFragment>();
    var lease = new AtomicReference<ExternalFileSystemLock>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            if (path.getBaseName().equals("data")) {
              PathFragment contentsDir = path.getParentDirectory().getParentDirectory();
              if (used.compareAndSet(null, contentsDir)) {
                // As a command of another server that is still running when this entry is linked.
                Path leases =
                    leases(getPath(contentsDir.getParentDirectory()).getRelative("../.."));
                leases.createDirectoryAndParents();
                lease.set(ExternalFileSystemLock.getExclusive(leases.getChild("x.lock")));
                FileSystemUtils.writeContentAsLatin1(
                    leases.getChild("x.entries"),
                    contentsDir.getParentDirectory().getBaseName()
                        + "/"
                        + contentsDir.getBaseName()
                        + "\n");
              }
            }
            return super.getInputStream(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(used.get()).isNotNull();
    lease.get().close();
    var usedEntry = used.get().equals(first.contentsDir().asFragment()) ? first : second;
    assertThat(ownsContents(usedEntry)).isTrue();
    assertIntact(first, second);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfEntriesItCannotReadAndSharesTheOthers()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    RepoEdit addUnreadable =
        repoDir -> {
          Path unreadable = repoDir.getChild("unreadable");
          FileSystemUtils.writeContentAsLatin1(unreadable, "secret");
          unreadable.chmod(0);
        };
    var unreadableFirst = fetchIntoCache(cache, outputBase, "unreadable-first", addUnreadable);
    var unreadableSecond = fetchIntoCache(cache, outputBase, "unreadable-second", addUnreadable);
    var readableFirst = fetchIntoCache(cache, outputBase, "readable-first");
    var readableSecond = fetchIntoCache(cache, outputBase, "readable-second");

    collectIdle(cache);

    assertThat(ownsContents(unreadableFirst)).isTrue();
    assertThat(ownsContents(unreadableSecond)).isTrue();
    assertThat(ownsContents(readableFirst)).isFalse();
    assertThat(ownsContents(readableSecond)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfEntriesWhenSharedContentsCannotBeCreated()
      throws Exception {
    assumeUnixPermissions();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createDirectoryAndParents(PathFragment path) throws IOException {
            if (path.getBaseName().equals(LocalRepoContentsCache.SHARED_CONTENTS_DIR)) {
              throw new IOException(path + " (Permission denied)");
            }
            super.createDirectoryAndParents(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertIntact(first, second);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfAnEntryWhenSharedContentsCannotBeTouched()
      throws Exception {
    assumeUnixPermissions();
    // As when the shared contents belong to another user.
    var sharedContentsOfOtherUser = new AtomicBoolean();
    var moved = new ArrayList<PathFragment>();
    var fileSystem =
        new MacOsRenameFileSystem() {
          @Override
          public void setLastModifiedTimeNanos(PathFragment path, long newTime) throws IOException {
            if (sharedContentsOfOtherUser.get() && isInSharedContentsDir(path)) {
              throw new IOException(path + " (Operation not permitted)");
            }
            super.setLastModifiedTimeNanos(path, newTime);
          }

          @Override
          public void renameTo(PathFragment source, PathFragment target) throws IOException {
            if (sharedContentsOfOtherUser.get()) {
              moved.add(source);
            }
            super.renameTo(source, target);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    Path shared = sharedContents(outputBase).get(0);
    var third = fetchIntoCache(cache, outputBase, "third");
    sharedContentsOfOtherUser.set(true);

    collectIdle(cache);

    // A crash after such a move would lose the entry.
    assertThat(moved).doesNotContain(third.contentsDir().asFragment());
    assertThat(moved).doesNotContain(third.recordedInputsFile().asFragment());
    assertThat(ownsContents(third)).isTrue();
    assertThat(third.contentsDir().isWritable()).isFalse();
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(second.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(first, second, third);
    assertThat(
            third.contentsDir().getParentDirectory().getDirectoryEntries().stream()
                .filter(path -> path.getBaseName().endsWith(".unshared")))
        .isEmpty();
    assertTrashIsEmpty(root(outputBase.getChild("cache")));
  }

  @Test
  public void gc_readOnly_movesContentsBackWhenAStepAfterSettingThemAsideFails() throws Exception {
    assumeUnixPermissions();
    for (boolean renameFails : new boolean[] {false, true}) {
      var armed = new AtomicBoolean();
      var fileSystem =
          new JavaIoFileSystem(DigestHashFunction.SHA256) {
            @Override
            public void setWritable(PathFragment path, boolean writable) throws IOException {
              if (!renameFails && !writable && path.getBaseName().endsWith(".unshared")) {
                failOnce(path);
              }
              super.setWritable(path, writable);
            }

            @Override
            public void renameTo(PathFragment source, PathFragment target) throws IOException {
              if (renameFails && source.getBaseName().endsWith(".recorded_inputs.staged")) {
                failOnce(source);
              }
              super.renameTo(source, target);
            }

            private void failOnce(PathFragment path) throws IOException {
              if (armed.getAndSet(false)) {
                throw new IOException(path + " (Input/output error)");
              }
            }
          };
      Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
      var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
      var first = fetchIntoCache(cache, outputBase, "first");
      var second = fetchIntoCache(cache, outputBase, "second");
      armed.set(true);

      collectIdle(cache);

      assertThat(armed.get()).isFalse();
      // The one that failed keeps its own contents, and the other one is shared after it.
      assertThat(ownsContents(first)).isNotEqualTo(ownsContents(second));
      for (var entry : ImmutableList.of(first, second)) {
        assertThat(cache.useEntry(entry)).isEmpty();
        assertThat(entry.contentsDir().isWritable()).isFalse();
        assertThat(aside(entry.contentsDir()).exists(Symlinks.NOFOLLOW)).isFalse();
      }
      assertIntact(first, second);
    }
  }

  @Test
  public void gc_readOnly_leavesNoUsableEntryThatStaysWritable() throws Exception {
    assumeUnixPermissions();
    for (boolean renameFails : new boolean[] {false, true}) {
      var armed = new AtomicBoolean();
      var fileSystem =
          new JavaIoFileSystem(DigestHashFunction.SHA256) {
            @Override
            public void setWritable(PathFragment path, boolean writable) throws IOException {
              if (armed.get() && !writable) {
                throw new IOException(path + " (Input/output error)");
              }
              super.setWritable(path, writable);
            }

            @Override
            public void renameTo(PathFragment source, PathFragment target) throws IOException {
              if (armed.get() && renameFails && target.getBaseName().endsWith(".unshared")) {
                throw new IOException(source + " (Input/output error)");
              }
              super.renameTo(source, target);
            }
          };
      Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
      var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
      var first = fetchIntoCache(cache, outputBase, "first");
      var second = fetchIntoCache(cache, outputBase, "second");
      armed.set(true);

      collectIdle(cache);

      for (var entry : ImmutableList.of(first, second)) {
        assertThat(entry.contentsDir().isWritable()).isTrue();
        assertThat(cache.useEntry(entry)).isPresent();
      }
    }
  }

  @Test
  public void gc_readOnly_logsTheFirstFailureIfRestoringFailsToo() throws Exception {
    assumeUnixPermissions();
    for (boolean chmodFails : new boolean[] {false, true}) {
      var armed = new AtomicBoolean();
      var fileSystem =
          new JavaIoFileSystem(DigestHashFunction.SHA256) {
            @Override
            public void setWritable(PathFragment path, boolean writable) throws IOException {
              if (armed.get() && chmodFails && !writable) {
                throw new IOException("restore");
              }
              super.setWritable(path, writable);
            }

            @Override
            public void renameTo(PathFragment source, PathFragment target) throws IOException {
              if (armed.get() && target.getBaseName().endsWith(".unshared")) {
                throw new IOException("move");
              }
              if (armed.get() && source.getBaseName().endsWith(".recorded_inputs.staged")) {
                throw new IOException("restore");
              }
              super.renameTo(source, target);
            }
          };
      Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
      var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
      fetchIntoCache(cache, outputBase, "first");
      fetchIntoCache(cache, outputBase, "second");
      armed.set(true);
      var failures = new ArrayList<Throwable>();
      Logger logger = Logger.getLogger(LocalRepoContentsCache.class.getName());
      Handler handler =
          new Handler() {
            @Override
            public void publish(LogRecord record) {
              if (record.getThrown() != null) {
                failures.add(record.getThrown());
              }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
          };
      logger.addHandler(handler);
      try {
        collectIdle(cache);
      } finally {
        logger.removeHandler(handler);
      }

      assertThat(failures).hasSize(2);
      for (Throwable failure : failures) {
        assertThat(failure).hasMessageThat().isEqualTo("move");
        assertThat(failure.getSuppressed()).hasLength(1);
        assertThat(failure.getSuppressed()[0]).hasMessageThat().isEqualTo("restore");
      }
    }
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfAnEntryOfAnotherUser() throws Exception {
    assumeUnixPermissions();
    var entryDirOfOtherUser = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void setWritable(PathFragment path, boolean writable) throws IOException {
            if (entryDirOfOtherUser.get() != null && path.startsWith(entryDirOfOtherUser.get())) {
              throw new IOException(path + " (Operation not permitted)");
            }
            super.setWritable(path, writable);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    Path shared = sharedContents(outputBase).get(0);
    var other = fetchIntoCache(cache, outputBase, "other");
    entryDirOfOtherUser.set(other.contentsDir().getParentDirectory().asFragment());

    collectIdle(cache);

    assertThat(ownsContents(other)).isTrue();
    assertThat(other.contentsDir().isWritable()).isFalse();
    assertThat(aside(other.contentsDir()).exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(second.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(first, second, other);
  }

  @Test
  public void gc_readOnly_movesTheContentsBackWhenLinkingThemFails() throws Exception {
    assumeUnixPermissions();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            if (targetFragment
                .getPathString()
                .contains(LocalRepoContentsCache.SHARED_CONTENTS_DIR)) {
              throw new IOException(linkPath + " (No space left on device)");
            }
            super.createSymbolicLink(linkPath, targetFragment, type);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertThat(first.contentsDir().isWritable()).isFalse();
    assertThat(sharedContents(outputBase)).isEmpty();
    assertTrashIsEmpty(root(outputBase.getChild("cache")));
    assertIntact(first, second);
  }

  /** A file system on which the server dies when it next creates a symlink. */
  private static JavaIoFileSystem crashingWhileLinking(
      AtomicBoolean crash, AtomicReference<PathFragment> crashedLink) {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public void createSymbolicLink(
          PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
          throws IOException {
        if (crash.getAndSet(false)) {
          crashedLink.set(linkPath);
          throw new IllegalStateException("the server died");
        }
        super.createSymbolicLink(linkPath, targetFragment, type);
      }
    };
  }

  private static String predeclaredInputHash(CandidateRepo entry) {
    return entry.recordedInputsFile().getParentDirectory().getBaseName();
  }

  @Test
  public void useEntry_failsIfTheCacheCannotBeLocked() throws Exception {
    var cachePath = newCachePath();
    addRepo(cachePath, "first", "repo");
    var cache = newCache(cachePath);
    var candidate = cache.getCandidateRepos(hashOf("first")).get(0);
    cache.startCommand();
    Path lock = cache.getEntriesPath().getChild(LocalRepoContentsCache.LOCK_PATH);
    lock.delete();
    lock.createDirectory();

    assertThat(cache.useEntry(candidate))
        .hasValue("an entry couldn't be protected from garbage collection");

    lock.delete();
    cache.endCommand();
  }

  @Test
  public void gc_readOnly_recoversFromACrashBetweenMovingContentsAndLinkingThem() throws Exception {
    assumeUnixPermissions();
    var crash = new AtomicBoolean();
    var crashedLink = new AtomicReference<PathFragment>();
    Path outputBase = TestUtils.createUniqueTmpDir(crashingWhileLinking(crash, crashedLink));
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    crash.set(true);

    assertThrows(IllegalStateException.class, () -> collectIdle(cache));

    var broken = first.contentsDir().asFragment().equals(crashedLink.get()) ? first : second;
    var intact = broken.equals(first) ? second : first;
    assertThat(broken.contentsDir().exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(sharedContents(outputBase)).hasSize(1);
    // Lookups skip the entry, so the repo is fetched again.
    var otherServer = newCache(cachePath, /* readOnly= */ true);
    assertThat(otherServer.useEntry(broken))
        .hasValue("the contents of an entry are missing");
    Path brokenRepo = outputBase.getRelative("external/broken");
    brokenRepo.createSymbolicLink(broken.contentsDir());
    assertThat(otherServer.useLinkedEntry("broken", brokenRepo)).isEqualTo(LinkedEntry.UNUSABLE);

    linkedLongAgo(outputBase);
    collectIdle(newCache(cachePath, /* readOnly= */ true));

    assertThat(broken.recordedInputsFile().exists()).isFalse();
    assertThat(ownsContents(intact)).isTrue();
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).isEmpty();
    assertIntact(intact);
  }

  @Test
  public void gc_readOnly_aCrashWhileSharingLeavesNoWritableEntry() throws Exception {
    assumeUnixPermissions();
    for (boolean linkingFails : new boolean[] {false, true}) {
      int steps = 0;
      while (crashesWhileSharing(steps, linkingFails)) {
        steps++;
      }
      assertThat(steps).isGreaterThan(5);
    }
  }

  /** Returns whether the server died after that many changes to the cache. */
  private static boolean crashesWhileSharing(int steps, boolean linkingFails) throws Exception {
    var stepsLeft = new AtomicInteger(Integer.MAX_VALUE);
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void setWritable(PathFragment path, boolean writable) throws IOException {
            step();
            super.setWritable(path, writable);
          }

          @Override
          public void renameTo(PathFragment source, PathFragment target) throws IOException {
            step();
            super.renameTo(source, target);
          }

          @Override
          public void createSymbolicLink(
              PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            step();
            if (linkingFails
                && targetFragment
                    .getPathString()
                    .contains(LocalRepoContentsCache.SHARED_CONTENTS_DIR)) {
              throw new IOException(linkPath + " (No space left on device)");
            }
            super.createSymbolicLink(linkPath, targetFragment, type);
          }

          private void step() {
            if (stepsLeft.getAndDecrement() <= 0) {
              throw new IllegalStateException("the server died");
            }
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    stepsLeft.set(steps);
    boolean crashed = false;
    try {
      collectIdle(cache);
    } catch (IllegalStateException e) {
      crashed = true;
    }

    stepsLeft.set(Integer.MAX_VALUE);
    var otherServer = newCache(cachePath, /* readOnly= */ true);
    var usable = new ArrayList<CandidateRepo>();
    for (var entry : ImmutableList.of(first, second)) {
      if (otherServer.useEntry(entry).isEmpty()) {
        assertThat(entry.contentsDir().isWritable()).isFalse();
        assertIntact(entry);
        usable.add(entry);
      }
    }
    assertThat(usable.size()).isAtLeast(crashed ? 1 : 2);
    return crashed;
  }

  @Test
  public void gc_readOnly_sweepsTheOwnContentsThatACrashLeftBeforeLinking() throws Exception {
    assumeUnixPermissions();
    var crash = new AtomicBoolean();
    var crashedLink = new AtomicReference<PathFragment>();
    Path outputBase = TestUtils.createUniqueTmpDir(crashingWhileLinking(crash, crashedLink));
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    var third = fetchIntoCache(cache, outputBase, "third");
    crash.set(true);
    assertThrows(IllegalStateException.class, () -> collectIdle(cache));
    assertThat(crashedLink.get()).isEqualTo(third.contentsDir().asFragment());
    Path leftover =
        third.contentsDir().replaceName(third.contentsDir().getBaseName() + ".unshared");
    assertThat(leftover.isDirectory(Symlinks.NOFOLLOW)).isTrue();
    var otherServer = newCache(cachePath, /* readOnly= */ true);
    assertThat(otherServer.useEntry(third))
        .hasValue("the contents of an entry are missing");

    // Only a garbage collection that holds the cache-wide lock exclusively sets contents aside, and
    // it moves them on before it releases the lock, so the next one sweeps them however recent they
    // are.
    collectIdle(newCache(cachePath, /* readOnly= */ true));

    assertThat(leftover.exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(third.recordedInputsFile().exists()).isFalse();
    assertThat(otherServer.getCandidateRepos(hashOf("third"))).isEmpty();
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second);
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_deletesSharedContentsWithTheLastEntryThatLinksThem() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var old = fetchIntoCache(cache, outputBase, "old");
    var recent = fetchIntoCache(cache, outputBase, "recent");
    collectIdle(cache);
    Path shared = sharedContents(outputBase).get(0);
    old.recordedInputsFile().setLastModifiedTimeNanos(1);

    cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(old.recordedInputsFile().exists()).isFalse();
    assertThat(old.contentsDir().exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(sharedContents(outputBase)).containsExactly(shared);
    assertIntact(recent);

    recent.recordedInputsFile().setLastModifiedTimeNanos(1);
    // Linked longer ago than the resolution of file times, unlike right after it was linked.
    shared.setLastModifiedTimeNanos(1);
    cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();

    assertThat(recent.recordedInputsFile().exists()).isFalse();
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).isEmpty();
    assertTrashIsEmpty(root(outputBase.getChild("cache")));
  }

  @Test
  public void gc_deletesOnlyTheLinkOfAnOldEntryOnlyQueriesUsed() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    cache.setCommandAnalyzes(false);
    var queried = fetchIntoCache(cache, outputBase, "queried");
    cache.setCommandAnalyzes(true);
    var built = fetchIntoCache(cache, outputBase, "built");
    collectIdle(cache);
    Path shared = linkedLongAgo(outputBase);
    assertThat(queried.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    // Sharing the contents doesn't make the entry look like one that a build used.
    assertThat(queryOnlyFile(queried).exists()).isTrue();
    letTimePass(queried, Duration.ofDays(15));
    letTimePass(built, Duration.ofDays(2));

    cache.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();

    assertThat(queried.contentsDir().getParentDirectory().exists()).isFalse();
    assertThat(sharedContents(outputBase)).containsExactly(shared);
    assertThat(built.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(built);
  }

  @Test
  public void useIdenticalEntry_ofABuildKeepsAnEntryOfAQueryWithSharedContents() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    cache.setCommandAnalyzes(false);
    var used = fetchIntoCache(cache, outputBase, "used");
    var unused = fetchIntoCache(cache, outputBase, "unused");
    collectIdle(cache);
    Path shared = linkedLongAgo(outputBase);
    var fetched = FetchedRepo.create(cachePath, "inputs");
    var otherServer = newCache(cachePath, /* readOnly= */ true);
    otherServer.setCommandAnalyzes(true);
    otherServer.startCommand();

    var entry =
        otherServer.useIdenticalEntry(fetched.dir(), fetched.markerFile(), hashOf("used"));
    otherServer.recordHit("repo", entry);
    otherServer.endCommand();

    assertThat(entry.contentsDir()).isEqualTo(used.contentsDir());
    assertThat(fetched.dir().resolveSymbolicLinks()).isEqualTo(shared);
    letTimePass(used, Duration.ofDays(2));
    letTimePass(unused, Duration.ofDays(15));
    otherServer.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();
    assertThat(unused.contentsDir().getParentDirectory().exists()).isFalse();
    assertThat(used.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(used);
  }

  @Test
  public void gc_deletesNothingInASharedContentsDirThatIsASymlink() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var a = fetchIntoCache(cache, outputBase, "a");
    var b = fetchIntoCache(cache, outputBase, "b");
    collectIdle(cache);
    String name = sharedContents(outputBase).get(0).getBaseName();
    // As if two caches had the same directory: the other one may use the contents.
    Path outside = outputBase.getChild("outside");
    sharedContentsDir(outputBase).renameTo(outside);
    sharedContentsDir(outputBase).createSymbolicLink(outside);
    for (var entry : ImmutableList.of(a, b)) {
      entry.recordedInputsFile().setLastModifiedTimeNanos(1);
    }
    outside.getChild(name).setLastModifiedTimeNanos(1);
    cache.setUsableSpace(path -> 0);

    cache.createGcIdleTask(Duration.ofDays(1), 1, Duration.ZERO).run();
    cache.createFreeSpaceIdleTask(1).run();

    assertThat(outside.getChild(name).exists()).isTrue();
    assertIntact(a, b);
  }

  @Test
  public void gc_readOnly_touchesSharedContentsWheneverItLinksThem() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    fetchIntoCache(cache, outputBase, "first").contentsDir().setLastModifiedTimeNanos(1);
    fetchIntoCache(cache, outputBase, "second").contentsDir().setLastModifiedTimeNanos(1);

    collectIdle(cache);

    Path shared = sharedContents(outputBase).get(0);
    assertThat(shared.getLastModifiedTimeNanos()).isGreaterThan(1);

    shared.setLastModifiedTimeNanos(1);
    var third = fetchIntoCache(cache, outputBase, "third");
    collectIdle(cache);

    assertThat(ownsContents(third)).isFalse();
    assertThat(shared.getLastModifiedTimeNanos()).isGreaterThan(1);
  }

  @Test
  public void gc_keepsSharedContentsLinkedSinceItStartedToCountLinks() throws Exception {
    Path outputBase = newCachePath();
    Path unused = sharedContentsDir(outputBase).getChild("unused");
    unused.createDirectoryAndParents();
    unused.setLastModifiedTimeNanos(1);
    FileSystemUtils.writeContentAsLatin1(
        sharedContentsDir(outputBase).getChild("unused.size"), "0");
    FileSystemUtils.writeContentAsLatin1(sharedContentsDir(outputBase).getChild("gone.size"), "0");
    FileSystemUtils.writeContentAsLatin1(
        sharedContentsDir(outputBase).getChild("gone.contents_digest"), "");
    // Linked by another garbage collection after this one counted the links, so it sees none.
    Path justLinked = sharedContentsDir(outputBase).getChild("just-linked");
    justLinked.createDirectoryAndParents();
    justLinked.setLastModifiedTimeNanos(
        Instant.now().plus(Duration.ofHours(1)).toEpochMilli() * 1_000_000);

    collectIdle(newCache(outputBase.getChild("cache")));

    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).containsExactly(justLinked);
  }

  @Test
  public void gc_deletesTheLinksOfEntriesWithoutRecordedInputsAndThenTheirSharedContents()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    // As left by garbage collections that failed to move the links to the trash after deleting the
    // recorded inputs files. A link is only created for an entry with recorded inputs, so a recent
    // one is deleted too.
    first.recordedInputsFile().delete();
    second.recordedInputsFile().delete();
    // The staged file is as left by a server that died while it wrote a size file.
    Path staged = sharedContentsDir(outputBase).getChild("name.size.staged");
    FileSystemUtils.writeContentAsLatin1(staged, "1");
    sharedContents(outputBase).get(0).setLastModifiedTimeNanos(1);
    staged.setLastModifiedTimeNanos(1);

    collectIdle(cache);

    assertThat(first.contentsDir().exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(second.contentsDir().exists(Symlinks.NOFOLLOW)).isFalse();
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void gc_maxSizeCountsSharedContentsOnce() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    first.recordedInputsFile().setLastModifiedTimeNanos(100);
    second.recordedInputsFile().setLastModifiedTimeNanos(200);
    long contentsSize = "data".length() + "#!/bin/sh".length();

    collectIdle(cache);
    assertThat(sharedContents(outputBase)).hasSize(1);

    cache.createGcIdleTask(Duration.ZERO, contentsSize, Duration.ZERO).run();

    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second);

    // A repo links the second entry. Deleting only the first one would free nothing, so both stay.
    sharedContents(outputBase).get(0).setLastModifiedTimeNanos(1);
    cache.createGcIdleTask(Duration.ZERO, contentsSize - 1, Duration.ZERO).run();

    assertThat(sharedContents(outputBase)).hasSize(1);
    assertIntact(first, second);

    cache.forgetLink("repo");
    cache.createGcIdleTask(Duration.ZERO, contentsSize - 1, Duration.ZERO).run();

    assertThat(first.recordedInputsFile().exists()).isFalse();
    assertThat(second.recordedInputsFile().exists()).isFalse();
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).isEmpty();
  }

  @Test
  public void gc_readOnly_prefersAnIntactEntryToANewerOneWithoutContents() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var intact = fetchIntoCache(cache, outputBase, "same");
    var broken = fetchIntoCache(cache, outputBase, "same");
    intact.recordedInputsFile().setLastModifiedTimeNanos(1);
    broken.contentsDir().deleteTree();

    collectIdle(cache);

    assertThat(broken.recordedInputsFile().exists()).isFalse();
    assertIntact(intact);
  }

  @Test
  public void sizeLimit_deletesContentsThatACrashSetAside() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var entry = fetchIntoCache(cache, outputBase, "a");
    Path leftover =
        entry.contentsDir().replaceName(entry.contentsDir().getBaseName() + ".unshared");
    addContents(leftover, /* readOnly= */ true);

    cache.createSizeLimitIdleTask(1_000_000).run();

    assertThat(leftover.exists()).isFalse();
    assertIntact(entry);
    assertTrashIsEmpty(root(outputBase.getChild("cache")));
  }

  @Test
  public void gc_keepsSharedContentsWhileItCannotListAllEntries() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    sharedContents(outputBase).get(0).setLastModifiedTimeNanos(1);
    first.contentsDir().getParentDirectory().chmod(0);
    second.contentsDir().getParentDirectory().chmod(0);

    try {
      collectIdle(cache);
    } finally {
      first.contentsDir().getParentDirectory().chmod(0755);
      second.contentsDir().getParentDirectory().chmod(0755);
    }

    assertIntact(first, second);
  }

  @Test
  public void gc_readOnly_sharesTheLargestEntriesBeforeItIsInterrupted() throws Exception {
    assumeUnixPermissions();
    var interruptAt = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            if (path.equals(interruptAt.get())) {
              Thread.currentThread().interrupt();
            }
            return super.getInputStream(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var small = fetchIntoCache(cache, outputBase, "small");
    var otherSmall = fetchIntoCache(cache, outputBase, "other-small");
    RepoEdit enlarge =
        repoDir ->
            FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), "more data");
    var large = fetchIntoCache(cache, outputBase, "large", enlarge);
    var otherLarge = fetchIntoCache(cache, outputBase, "other-large", enlarge);
    interruptAt.set(small.contentsDir().getRelative("sub/data").asFragment());

    assertThrows(InterruptedException.class, () -> collectIdle(cache));

    assertThat(ownsContents(large)).isFalse();
    assertThat(ownsContents(otherLarge)).isFalse();
    assertThat(ownsContents(small)).isTrue();
    assertThat(ownsContents(otherSmall)).isTrue();

    interruptAt.set(null);
    collectIdle(cache);

    assertThat(ownsContents(small)).isFalse();
    assertThat(ownsContents(otherSmall)).isFalse();
  }

  /** A file system that records the reads of the files named "data", the file of each repo. */
  private static class DataReadsFileSystem extends JavaIoFileSystem {
    final List<PathFragment> reads = new ArrayList<>();

    DataReadsFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public InputStream getInputStream(PathFragment path) throws IOException {
      if (path.getBaseName().equals("data")) {
        reads.add(path);
      }
      return super.getInputStream(path);
    }
  }

  @Test
  public void gc_readOnly_hashesAnEntryOnceWhileItIsUnchanged() throws Exception {
    assumeUnixPermissions();
    var fileSystem = new DataReadsFileSystem();
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    // Of the same size, so both are hashed, but not identical.
    var second =
        fetchIntoCache(
            cache,
            outputBase,
            "second",
            repoDir ->
                FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), "dat2"));
    collectIdle(cache);
    assertThat(fileSystem.reads).hasSize(2);
    assertThat(sharedContents(outputBase)).isEmpty();
    fileSystem.reads.clear();

    collectIdle(cache);

    assertThat(fileSystem.reads).isEmpty();

    var third = fetchIntoCache(cache, outputBase, "third");
    collectIdle(cache);

    assertThat(fileSystem.reads)
        .containsExactly(third.contentsDir().getRelative("sub/data").asFragment());
    assertThat(first.contentsDir().resolveSymbolicLinks())
        .isEqualTo(third.contentsDir().resolveSymbolicLinks());
    assertThat(ownsContents(second)).isTrue();
    fileSystem.reads.clear();

    // The digest file moved with the contents that are now shared, so checking that these are
    // unchanged reads none of their files.
    var fourth = fetchIntoCache(cache, outputBase, "fourth");
    collectIdle(cache);

    assertThat(fileSystem.reads)
        .containsExactly(fourth.contentsDir().getRelative("sub/data").asFragment());
    assertThat(ownsContents(fourth)).isFalse();
  }

  @Test
  public void gc_readOnly_hashesAnEntryAgainAfterItChanged() throws Exception {
    assumeUnixPermissions();
    var fileSystem = new DataReadsFileSystem();
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second", withData("DATA"));
    collectIdle(cache);
    assertThat(sharedContents(outputBase)).isEmpty();
    overwriteData(first.contentsDir());
    fileSystem.reads.clear();

    collectIdle(cache);

    assertThat(fileSystem.reads)
        .containsExactly(first.contentsDir().getRelative("sub/data").asFragment());
    assertThat(first.contentsDir().resolveSymbolicLinks())
        .isEqualTo(second.contentsDir().resolveSymbolicLinks());
  }

  @Test
  public void gc_readOnly_hashesAnEntryAgainAfterAnOlderDirectoryReplacedOneOfIts()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    // From another cache, so that its permissions are those of the directory it replaces.
    var older =
        fetchIntoCache(
            newCache(outputBase.getChild("other-cache"), /* readOnly= */ true),
            outputBase,
            "older",
            withData("DATA"));
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second", withData("DATA"));
    // The newest change in the entry stays the same when the directory is replaced.
    Path sub = first.contentsDir().getChild("sub");
    Path tool = first.contentsDir().getChild("tool.sh");
    do {
      tool.setWritable(true);
      tool.setWritable(false);
    } while (changeTime(tool).compareTo(changeTime(sub.getChild("data"))) <= 0);
    collectIdle(cache);
    assertThat(sharedContents(outputBase)).isEmpty();

    Path olderSub = older.contentsDir().getChild("sub");
    for (Path dir : ImmutableList.of(first.contentsDir(), sub, older.contentsDir(), olderSub)) {
      dir.setWritable(true);
    }
    sub.renameTo(outputBase.getChild("replaced"));
    olderSub.renameTo(sub);
    sub.setWritable(false);
    first.contentsDir().setWritable(false);
    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(first.contentsDir().resolveSymbolicLinks())
        .isEqualTo(second.contentsDir().resolveSymbolicLinks());
  }

  /** Changes the contents of the repo of {@link #addFetchedRepo} and their size. */
  private static RepoEdit withData(String data) {
    return repoDir -> FileSystemUtils.writeContentAsLatin1(repoDir.getRelative("sub/data"), data);
  }

  @Test
  public void gc_readOnly_keepsTheProgressOfAnInterruptedRun() throws Exception {
    assumeUnixPermissions();
    var interruptAtSmallFile = new AtomicBoolean(true);
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            if (path.getBaseName().equals("small") && interruptAtSmallFile.getAndSet(false)) {
              // As a new command does.
              Thread.currentThread().interrupt();
            }
            return super.getInputStream(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    RepoEdit addSmall =
        repoDir -> FileSystemUtils.writeContentAsLatin1(repoDir.getChild("small"), "s");
    RepoEdit addLarge =
        repoDir ->
            FileSystemUtils.writeContentAsLatin1(repoDir.getChild("large"), "l".repeat(1000));
    var cache = newCache(cachePath, /* readOnly= */ true);
    var firstSmall = fetchIntoCache(cache, outputBase, "first-small", addSmall);
    var secondSmall = fetchIntoCache(cache, outputBase, "second-small", addSmall);
    var firstLarge = fetchIntoCache(cache, outputBase, "first-large", addLarge);
    var secondLarge = fetchIntoCache(cache, outputBase, "second-large", addLarge);

    assertThrows(InterruptedException.class, () -> collectIdle(cache));

    // The largest entries were linked before any smaller one was read.
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertThat(ownsContents(firstLarge)).isFalse();
    assertThat(ownsContents(secondLarge)).isFalse();
    assertThat(ownsContents(firstSmall)).isTrue();
    assertThat(ownsContents(secondSmall)).isTrue();
    assertIntact(firstSmall, secondSmall, firstLarge, secondLarge);
    var otherServer = newCache(cachePath, /* readOnly= */ true);
    for (var entry : ImmutableList.of(firstSmall, secondSmall, firstLarge, secondLarge)) {
      assertThat(otherServer.useEntry(entry)).isEmpty();
    }

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).hasSize(2);
    assertThat(ownsContents(firstSmall)).isFalse();
    assertThat(ownsContents(secondSmall)).isFalse();
    assertIntact(firstSmall, secondSmall, firstLarge, secondLarge);
    assertTrashIsEmpty(root(cachePath));
  }

  /** Returns a file system that interrupts each garbage collection that starts to hash a repo. */
  private static JavaIoFileSystem interruptingHashing() {
    return new JavaIoFileSystem(DigestHashFunction.SHA256) {
      @Override
      public InputStream getInputStream(PathFragment path) throws IOException {
        if (path.getBaseName().equals("data")) {
          // As a new command does.
          Thread.currentThread().interrupt();
        }
        return super.getInputStream(path);
      }
    };
  }

  @Test
  public void gc_readOnly_collectsTheOldLayoutEvenIfItNeverFinishesHashing() throws Exception {
    assumeUnixPermissions();
    Path outputBase = TestUtils.createUniqueTmpDir(interruptingHashing());
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    fetchIntoCache(cache, outputBase, "first");
    fetchIntoCache(cache, outputBase, "second");
    var old = addOldLayoutEntry(cachePath, "old", 1);

    assertThrows(
        InterruptedException.class,
        () -> cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run());

    assertThat(old.exists()).isFalse();
  }

  @Test
  public void gc_readOnly_sharesContentsEvenIfItCannotListTheOldLayout() throws Exception {
    assumeUnixPermissions();
    var unlistable = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public Collection<Dirent> readdir(PathFragment path, boolean followSymlinks)
              throws IOException {
            if (path.equals(unlistable.get())) {
              throw new IOException(path + " (Permission denied)");
            }
            return super.readdir(path, followSymlinks);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    unlistable.set(cachePath.asFragment());

    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertIntact(first, second);
  }

  /**
   * Modes of the directories of another user's entries. With the second one, their names can be
   * listed, but nothing else about them is known.
   */
  private static final ImmutableList<Integer> UNREADABLE_MODES = ImmutableList.of(0, 0444);

  @Test
  public void gc_readOnly_sharesContentsDespiteADirectoryItCannotRead() throws Exception {
    assumeUnixPermissions();
    for (int mode : UNREADABLE_MODES) {
      Path outputBase = newCachePath();
      var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
      var old = fetchIntoCache(cache, outputBase, "old");
      var unreadable = fetchIntoCache(cache, outputBase, "unreadable");
      collectIdle(cache);
      Path shared = linkedLongAgo(outputBase);
      old.recordedInputsFile().setLastModifiedTimeNanos(1);
      var first = fetchIntoCache(cache, outputBase, "first", withData("other"));
      var second = fetchIntoCache(cache, outputBase, "second", withData("other"));
      Path unreadableDir = unreadable.contentsDir().getParentDirectory();
      unreadableDir.chmod(mode);

      try {
        cache.createGcIdleTask(Duration.ofDays(1), 0, Duration.ZERO).run();
      } finally {
        unreadableDir.chmod(0755);
      }

      assertThat(old.recordedInputsFile().exists()).isFalse();
      assertThat(ownsContents(first)).isFalse();
      assertThat(ownsContents(second)).isFalse();
      // Only the entry that can't be read still links these.
      assertThat(sharedContents(outputBase)).contains(shared);
      assertIntact(unreadable);
    }
  }

  @Test
  public void gc_readOnly_limitsTheSizeEvenIfItNeverFinishesHashing() throws Exception {
    assumeUnixPermissions();
    Path outputBase = TestUtils.createUniqueTmpDir(interruptingHashing());
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var oldest = fetchIntoCache(cache, outputBase, "oldest");
    var older = fetchIntoCache(cache, outputBase, "older");
    var newest = fetchIntoCache(cache, outputBase, "newest");
    oldest.recordedInputsFile().setLastModifiedTimeNanos(100);
    older.recordedInputsFile().setLastModifiedTimeNanos(200);
    newest.recordedInputsFile().setLastModifiedTimeNanos(300);
    long contentsSize = "data".length() + "#!/bin/sh".length();

    assertThrows(
        InterruptedException.class,
        () -> cache.createGcIdleTask(Duration.ZERO, 2 * contentsSize, Duration.ZERO).run());

    assertThat(oldest.recordedInputsFile().exists()).isFalse();
    assertThat(oldest.contentsDir().exists()).isFalse();
    assertThat(ownsContents(older)).isTrue();
    assertThat(ownsContents(newest)).isTrue();
    // The disk space is free too.
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_readOnly_goesOnHashingAnEntryWhereItWasInterrupted() throws Exception {
    assumeUnixPermissions();
    int size = 1000;
    int chunkSize = 100;
    var bytesRead = new AtomicInteger();
    var interrupted = new AtomicBoolean();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            InputStream in = super.getInputStream(path);
            if (!path.getBaseName().equals("large")) {
              return in;
            }
            return new FilterInputStream(in) {
              @Override
              public int read(byte[] bytes, int offset, int length) throws IOException {
                int read = super.read(bytes, offset, length);
                if (bytesRead.addAndGet(Math.max(read, 0)) >= size / 2
                    && !interrupted.getAndSet(true)) {
                  // As a new command does.
                  Thread.currentThread().interrupt();
                }
                return read;
              }
            };
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    RepoEdit addLarge =
        repoDir -> {
          var content = new StringBuilder();
          for (int i = 0; content.length() < size; i++) {
            content.append(i).append('\n');
          }
          content.setLength(size);
          FileSystemUtils.writeContentAsLatin1(repoDir.getChild("large"), content.toString());
        };
    var cache = newCache(cachePath, /* readOnly= */ true);
    cache.setHashChunkSize(chunkSize);
    var first = fetchIntoCache(cache, outputBase, "first", addLarge);
    var second = fetchIntoCache(cache, outputBase, "second", addLarge);
    assertThrows(InterruptedException.class, () -> collectIdle(cache));
    assertThat(sharedContents(outputBase)).isEmpty();

    var nextServer = newCache(cachePath, /* readOnly= */ true);
    nextServer.setHashChunkSize(chunkSize);
    collectIdle(nextServer);

    // The digest is the same as without an interruption.
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertIntact(first, second);
    // Only the chunk that was interrupted is read twice.
    assertThat(bytesRead.get()).isAtLeast(2 * size);
    assertThat(bytesRead.get()).isAtMost(2 * size + chunkSize);
  }

  @Test
  public void readOnlyEntries_areInDirectoriesThatOlderReleasesSkip() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    assertThat(sharedContents(outputBase)).hasSize(1);

    // Releases before the flag make the contents directory of an entry writable to delete it, and
    // through the symlink the shared contents. They skip directories whose names start like this.
    assertThat(predeclaredInputHash(first)).startsWith("_");
    assertThat(predeclaredInputHash(second)).startsWith("_");
  }

  @Test
  public void gc_readOnly_neverSharesWritableContentsWithMoreEntries() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    Path shared = sharedContents(outputBase).get(0);
    shared.setWritable(true);
    var third = fetchIntoCache(cache, outputBase, "third");

    collectIdle(cache);

    assertThat(ownsContents(third)).isTrue();
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertThat(second.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
    assertIntact(first, second, third);
  }

  @Test
  public void gc_readOnly_neverSharesChangedContentsWithMoreEntries() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    Path shared = sharedContents(outputBase).get(0);
    overwriteData(shared);
    var third = fetchIntoCache(cache, outputBase, "third");

    collectIdle(cache);

    assertThat(ownsContents(third)).isTrue();
    assertIntact(third);
    assertThat(first.contentsDir().resolveSymbolicLinks()).isEqualTo(shared);
  }

  @Test
  public void gc_readOnly_keepsAnEntryThatChangedAfterItWasHashed() throws Exception {
    assumeUnixPermissions();
    var hashed = new ArrayList<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            if (path.getBaseName().equals("data")) {
              hashed.add(path);
              if (hashed.size() == 2) {
                // As a user could while the garbage collection hashes the next entry.
                overwriteData(getPath(hashed.get(0)).getParentDirectory().getParentDirectory());
              }
            }
            return super.getInputStream(path);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(hashed).hasSize(2);
    var changed = hashed.get(0).startsWith(first.contentsDir().asFragment()) ? first : second;
    var unchanged = changed.equals(first) ? second : first;
    assertThat(ownsContents(changed)).isTrue();
    assertIntact(unchanged);
  }

  @Test
  public void gc_readOnly_neverLinksSharedContentsThatChangedAfterTheyWereHashed()
      throws Exception {
    assumeUnixPermissions();
    var toChange = new AtomicReference<Path>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createDirectoryAndParents(PathFragment path) throws IOException {
            super.createDirectoryAndParents(path);
            if (path.getBaseName().equals(LocalRepoContentsCache.SHARED_CONTENTS_DIR)
                && toChange.get() != null) {
              // The garbage collection is about to link the contents that it hashed.
              overwriteData(toChange.getAndSet(null));
            }
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    fetchIntoCache(cache, outputBase, "first");
    fetchIntoCache(cache, outputBase, "second");
    collectIdle(cache);
    var third = fetchIntoCache(cache, outputBase, "third");
    toChange.set(sharedContents(outputBase).get(0));

    collectIdle(cache);

    assertThat(toChange.get()).isNull();
    assertThat(ownsContents(third)).isTrue();
    assertIntact(third);
  }

  @Test
  public void gc_readOnly_neverLinksSharedContentsThatChangedAfterItCreatedThem()
      throws Exception {
    assumeUnixPermissions();
    var creator = new AtomicReference<PathFragment>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createSymbolicLink(
              PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
              throws IOException {
            super.createSymbolicLink(linkPath, targetFragment, type);
            if (isInSharedContentsDir(targetFragment) && creator.compareAndSet(null, linkPath)) {
              // As a user could before the garbage collection links the next entry.
              overwriteData(getPath(linkPath));
            }
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(creator.get()).isNotNull();
    var other = creator.get().equals(first.contentsDir().asFragment()) ? second : first;
    assertThat(ownsContents(other)).isTrue();
    assertIntact(other);
  }

  @Test
  public void gc_readOnly_sharesContentsWhileTheirDigestCannotBeSaved() throws Exception {
    assumeUnixPermissions();
    var diskFull = new AtomicBoolean();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public OutputStream getOutputStream(PathFragment path, boolean append, boolean internal)
              throws IOException {
            OutputStream out = super.getOutputStream(path, append, internal);
            if (!diskFull.get() || !path.getBaseName().endsWith(".staged")) {
              return out;
            }
            // A full disk still has room for an empty file.
            return new FilterOutputStream(out) {
              @Override
              public void write(int b) throws IOException {
                throw new IOException(path + " (No space left on device)");
              }

              @Override
              public void write(byte[] bytes, int offset, int length) throws IOException {
                throw new IOException(path + " (No space left on device)");
              }
            };
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    diskFull.set(true);
    collectIdle(cache);

    // Without a file for their digest.
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).hasSize(1);
    assertThat(sharedContents(outputBase)).hasSize(1);
    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    // The files that couldn't be written don't stay behind.
    assertTrashIsEmpty(root(cachePath));

    diskFull.set(false);
    var third = fetchIntoCache(cache, outputBase, "third");
    diskFull.set(true);
    collectIdle(cache);

    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).hasSize(1);
    assertThat(ownsContents(third)).isFalse();
    assertIntact(first, second, third);
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_readOnly_deletesSharedContentsThatACrashLeftWritable() throws Exception {
    assumeUnixPermissions();
    var crash = new AtomicBoolean();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void setWritable(PathFragment path, boolean writable) throws IOException {
            if (!writable && isInSharedContentsDir(path) && crash.getAndSet(false)) {
              throw new IllegalStateException("the server died");
            }
            super.setWritable(path, writable);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    crash.set(true);
    assertThrows(IllegalStateException.class, () -> collectIdle(cache));
    var broken = first.contentsDir().exists(Symlinks.NOFOLLOW) ? second : first;
    var intact = broken.equals(first) ? second : first;
    assertThat(broken.contentsDir().exists(Symlinks.NOFOLLOW)).isFalse();
    Path leftover = linkedLongAgo(outputBase);
    assertThat(leftover.isWritable()).isTrue();
    overwriteData(leftover);

    var nextServer = newCache(cachePath, /* readOnly= */ true);
    collectIdle(nextServer);

    assertThat(sharedContents(outputBase)).isEmpty();
    assertThat(broken.recordedInputsFile().exists()).isFalse();
    assertThat(ownsContents(intact)).isTrue();
    assertIntact(intact);

    var third = fetchIntoCache(nextServer, outputBase, "third");
    collectIdle(nextServer);

    assertThat(sharedContents(outputBase)).hasSize(1);
    assertThat(sharedContents(outputBase).get(0).isWritable()).isFalse();
    assertThat(ownsContents(intact)).isFalse();
    assertThat(ownsContents(third)).isFalse();
    assertIntact(intact, third);
  }

  @Test
  public void gc_readOnly_keepsTheContentsOfEntriesWhenSharedContentsAppearWritable()
      throws Exception {
    assumeUnixPermissions();
    var sharedName = new AtomicReference<String>();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void createDirectoryAndParents(PathFragment path) throws IOException {
            super.createDirectoryAndParents(path);
            if (path.getBaseName().equals(LocalRepoContentsCache.SHARED_CONTENTS_DIR)
                && sharedName.get() != null) {
              // As if another server died while it moved contents there, after this one looked for
              // them and before it took the cache-wide lock.
              super.createDirectoryAndParents(path.getChild(sharedName.getAndSet(null)));
            }
          }
        };
    Path otherOutputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var otherCache = newCache(otherOutputBase.getChild("cache"), /* readOnly= */ true);
    fetchIntoCache(otherCache, otherOutputBase, "first");
    fetchIntoCache(otherCache, otherOutputBase, "second");
    collectIdle(otherCache);
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    sharedName.set(sharedContents(otherOutputBase).get(0).getBaseName());

    collectIdle(cache);

    assertThat(sharedName.get()).isNull();
    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertIntact(first, second);

    linkedLongAgo(outputBase);
    collectIdle(cache);

    assertThat(ownsContents(first)).isFalse();
    assertThat(ownsContents(second)).isFalse();
    assertIntact(first, second);
  }

  @Test
  public void gc_readOnly_movesTheContentsBackWhenTheyCannotBeMadeReadOnlyAgain()
      throws Exception {
    assumeUnixPermissions();
    var fileSystem =
        new JavaIoFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void setWritable(PathFragment path, boolean writable) throws IOException {
            if (!writable && isInSharedContentsDir(path)) {
              throw new IOException(path + " (Input/output error)");
            }
            super.setWritable(path, writable);
          }
        };
    Path outputBase = TestUtils.createUniqueTmpDir(fileSystem);
    var cache = newCache(outputBase.getChild("cache"), /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");

    collectIdle(cache);

    assertThat(sharedContents(outputBase)).isEmpty();
    assertThat(ownsContents(first)).isTrue();
    assertThat(ownsContents(second)).isTrue();
    assertThat(first.contentsDir().isWritable()).isFalse();
    assertThat(second.contentsDir().isWritable()).isFalse();
    assertIntact(first, second);
  }

  @Test
  public void useLinkedEntry_acceptsAnEntryWithSharedContents() throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    fetchIntoCache(cache, outputBase, "first");
    var linked = fetchIntoCache(cache, outputBase, "linked");
    collectIdle(cache);
    assertThat(ownsContents(linked)).isFalse();
    var nextServer = newCache(cachePath, /* readOnly= */ true);
    nextServer.startCommand();

    assertThat(nextServer.useLinkedEntry("repo", outputBase.getRelative("external/repo")))
        .isEqualTo(LinkedEntry.USABLE);

    assertThat(leasedEntries(cachePath)).containsExactly(idOf(linked));
    nextServer.endCommand();
  }

  private static String idOf(CandidateRepo entry) {
    return predeclaredInputHash(entry) + "/" + entry.contentsDir().getBaseName();
  }

  /** Makes shared contents look linked longer ago than the resolution of file times. */
  private static Path linkedLongAgo(Path outputBase) throws IOException {
    Path shared = sharedContents(outputBase).stream().collect(onlyElement());
    shared.setLastModifiedTimeNanos(1);
    return shared;
  }

  @Test
  public void freeSpace_countsSharedContentsOnceAndDeletesThemWithAllTheirEntries()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var first = fetchIntoCache(cache, outputBase, "first");
    var second = fetchIntoCache(cache, outputBase, "second");
    var next = fetchIntoCache(cache, outputBase, "next", withData("d"));
    var newest = fetchIntoCache(cache, outputBase, "newest", withData("dd"));
    collectIdle(cache);
    linkedLongAgo(outputBase);
    first.recordedInputsFile().setLastModifiedTimeNanos(100);
    second.recordedInputsFile().setLastModifiedTimeNanos(200);
    next.recordedInputsFile().setLastModifiedTimeNanos(300);
    newest.recordedInputsFile().setLastModifiedTimeNanos(400);
    long sharedSize = "data".length() + "#!/bin/sh".length();

    // One byte more than the shared contents free.
    freeSpace(cachePath, 500 + sharedSize + 1);

    assertThat(first.recordedInputsFile().exists()).isFalse();
    assertThat(second.recordedInputsFile().exists()).isFalse();
    assertThat(sharedContentsDir(outputBase).getDirectoryEntries()).isEmpty();
    assertThat(next.contentsDir().exists()).isFalse();
    assertThat(newest.contentsDir().exists()).isTrue();
    assertTrashIsEmpty(root(cachePath));
  }

  @Test
  public void gc_maxSizeAndFreeSpace_keepAllEntriesOfSharedContentsThatOneLeases()
      throws Exception {
    assumeUnixPermissions();
    Path outputBase = newCachePath();
    Path cachePath = outputBase.getChild("cache");
    var cache = newCache(cachePath, /* readOnly= */ true);
    var unleased = fetchIntoCache(cache, outputBase, "unleased");
    var leased = fetchIntoCache(cache, outputBase, "leased");
    collectIdle(cache);
    Path shared = linkedLongAgo(outputBase);
    unleased.recordedInputsFile().setLastModifiedTimeNanos(100);
    leased.recordedInputsFile().setLastModifiedTimeNanos(200);
    leases(cachePath).createDirectoryAndParents();

    try (var lease = ExternalFileSystemLock.getExclusive(leases(cachePath).getChild("x.lock"))) {
      FileSystemUtils.writeContentAsLatin1(
          leases(cachePath).getChild("x.entries"), idOf(leased) + "\n");
      freeSpace(cachePath, 1_000_000);
      newCache(cachePath).createGcIdleTask(Duration.ZERO, 1, Duration.ZERO).run();
    }

    assertIntact(unleased, leased);
    assertThat(sharedContents(outputBase)).containsExactly(shared);
  }

  @Test
  public void freeSpace_keepsSharedContentsThatAnUnreadableEntryMayLink() throws Exception {
    assumeUnixPermissions();
    for (int mode : UNREADABLE_MODES) {
      Path outputBase = newCachePath();
      Path cachePath = outputBase.getChild("cache");
      var cache = newCache(cachePath, /* readOnly= */ true);
      var readable = fetchIntoCache(cache, outputBase, "readable");
      var unreadable = fetchIntoCache(cache, outputBase, "unreadable");
      collectIdle(cache);
      linkedLongAgo(outputBase);
      readable.recordedInputsFile().setLastModifiedTimeNanos(100);
      unreadable.recordedInputsFile().setLastModifiedTimeNanos(100);
      Path unreadableDir = unreadable.contentsDir().getParentDirectory();
      unreadableDir.chmod(mode);

      try {
        freeSpace(cachePath, 1_000_000);
      } finally {
        unreadableDir.chmod(0755);
      }

      assertIntact(readable, unreadable);
    }
  }
}
