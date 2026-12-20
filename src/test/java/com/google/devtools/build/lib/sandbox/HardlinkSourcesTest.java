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

package com.google.devtools.build.lib.sandbox;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystemException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests for {@link HardlinkSources}, through the {@link StashingHardlinkedSandboxedSpawn}s that use
 * it.
 */
@RunWith(JUnit4.class)
public final class HardlinkSourcesTest {

  private static final String TOOL = "tool.exe";
  private static final byte[] DIGEST = "a".getBytes(UTF_8);

  /** The links made to each file. Links are only made to originals and copies, never to links. */
  private final Map<PathFragment, Integer> links = new HashMap<>();

  /** Like NTFS's limit of 1024 links per file, but smaller. */
  private volatile int maxLinks = 2;

  /** Counted down by each link to the original that fails. */
  private volatile CountDownLatch failedLinksToOriginal = new CountDownLatch(0);

  /** Reading the original waits for this. */
  private volatile CountDownLatch readable = new CountDownLatch(0);

  /** Counted down when a read of the original starts to wait for {@link #readable}. */
  private final CountDownLatch reading = new CountDownLatch(1);

  /** Whether reading the original fails after its first bytes. */
  private volatile boolean unreadable;

  private final FileSystem fileSystem =
      new InMemoryFileSystem(DigestHashFunction.SHA256) {
        @Override
        public void createFSDependentHardLink(PathFragment linkPath, PathFragment originalPath)
            throws IOException {
          synchronized (links) {
            if (links.getOrDefault(originalPath, 0) >= maxLinks) {
              if (originalPath.equals(original().asFragment())) {
                failedLinksToOriginal.countDown();
              }
              throw new FileSystemException(
                  linkPath.getPathString(), originalPath.getPathString(), "Too many links");
            }
            super.createFSDependentHardLink(linkPath, originalPath);
            links.merge(originalPath, 1, Integer::sum);
          }
        }

        @Override
        public InputStream getInputStream(PathFragment path) throws IOException {
          InputStream in = super.getInputStream(path);
          if (!path.equals(original().asFragment())) {
            return in;
          }
          reading.countDown();
          try {
            readable.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
          }
          if (!unreadable) {
            return in;
          }
          return new FilterInputStream(in) {
            private boolean started;

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              if (started) {
                throw new IOException("Read error");
              }
              started = true;
              return super.read(b, off, 1);
            }
          };
        }
      };

  private Path execRoot;
  private Path sandboxBase;
  private Path sourcesDir;
  private HardlinkSources sources;
  private int nextId;

  @Before
  public void setUp() throws IOException {
    Path testRoot = fileSystem.getPath(TestUtils.tmpDir());
    execRoot = testRoot.getRelative("execroot/main");
    execRoot.createDirectoryAndParents();
    sandboxBase = testRoot.getRelative("sandbox");
    sandboxBase.createDirectory();
    sourcesDir = sandboxBase.getRelative("sources");
    sources = new HardlinkSources(sourcesDir);
    FileSystemUtils.writeContent(execRoot.getRelative(TOOL), UTF_8, "first");
  }

  /** Stages a spawn that needs {@link #TOOL} with {@code digest}, and returns the staged file. */
  private Path stage(@Nullable String digest, @Nullable HardlinkSandboxStash stash)
      throws Exception {
    StashingHardlinkedSandboxedSpawn spawn = spawn(digest, stash);
    spawn.createFileSystem();
    return sandboxBase.getRelative(nextId - 1 + "/execroot/main").getRelative(TOOL);
  }

  private StashingHardlinkedSandboxedSpawn spawn(
      @Nullable String digest, @Nullable HardlinkSandboxStash stash) throws IOException {
    Path sandboxPath = sandboxBase.getRelative(Integer.toString(nextId++));
    Path sandboxExecRoot = sandboxPath.getRelative("execroot/main");
    sandboxExecRoot.createDirectoryAndParents();
    sandboxPath.getChild("tmp").createDirectory();
    PathFragment tool = PathFragment.create(TOOL);
    SandboxInputs inputs =
        new SandboxInputs(
                ImmutableMap.of(tool, execRoot.getRelative(TOOL)),
                ImmutableMap.of(),
                ImmutableMap.of())
            .withInputDigests(input -> digest == null ? null : digest.getBytes(UTF_8));
    return new StashingHardlinkedSandboxedSpawn(
        sandboxPath,
        sandboxExecRoot,
        ImmutableList.of(TOOL),
        ImmutableMap.of(),
        inputs,
        SandboxOutputs.create(ImmutableSet.of(), ImmutableSet.of()),
        ImmutableSet.of(),
        new SynchronousTreeDeleter(),
        /* sandboxDebug= */ false,
        "Rustc",
        stash,
        sources);
  }

  private Path original() {
    return execRoot.getRelative(TOOL);
  }

  private int linksTo(Path path) {
    return links.getOrDefault(path.asFragment(), 0);
  }

  private static String read(Path path) throws IOException {
    return FileSystemUtils.readContent(path, UTF_8);
  }

  @Test
  public void fullOriginal_isLinkedThroughOneCopyUntilItIsFullToo() throws Exception {
    for (int i = 0; i < 6; i++) {
      assertThat(read(stage("a", /* stash= */ null))).isEqualTo("first");
    }

    assertThat(linksTo(execRoot.getRelative(TOOL))).isEqualTo(2);
    assertThat(sourcesDir.getDirectoryEntries())
        .containsExactly(sourcesDir.getChild("0"), sourcesDir.getChild("1"));
    assertThat(linksTo(sourcesDir.getChild("0"))).isEqualTo(2);
    assertThat(linksTo(sourcesDir.getChild("1"))).isEqualTo(2);
  }

  @Test
  public void changedSource_isNotLinkedThroughCopyOfOldContents() throws Exception {
    maxLinks = 1;
    Path unused = stage("a", /* stash= */ null);
    Path second = stage("a", /* stash= */ null);
    FileSystemUtils.writeContent(execRoot.getRelative(TOOL), UTF_8, "second");
    Path third = stage("b", /* stash= */ null);

    assertThat(read(second)).isEqualTo("first");
    assertThat(read(third)).isEqualTo("second");
    assertThat(sourcesDir.getDirectoryEntries()).hasSize(2);
  }

  @Test
  public void inputWithoutDigest_isCopiedForTheSpawnAlone() throws Exception {
    maxLinks = 0;
    Path first = stage(/* digest= */ null, /* stash= */ null);
    Path second = stage(/* digest= */ null, /* stash= */ null);

    assertThat(read(first)).isEqualTo("first");
    assertThat(read(second)).isEqualTo("first");
    assertThat(sourcesDir.exists()).isFalse();
  }

  @Test
  public void fileSystemWithoutHardLinks_movesTheCopyToTheSpawn() throws Exception {
    maxLinks = 0;
    Path first = stage("a", /* stash= */ null);
    Path second = stage("a", /* stash= */ null);

    assertThat(read(first)).isEqualTo("first");
    assertThat(read(second)).isEqualTo("first");
    assertThat(sourcesDir.getDirectoryEntries()).isEmpty();
  }

  @Test
  public void spawnsThatCantLinkTheSameInputAtOnce_shareOneCopy() throws Exception {
    int spawns = 8;
    maxLinks = 100;
    links.put(original().asFragment(), maxLinks);
    failedLinksToOriginal = new CountDownLatch(spawns);
    readable = new CountDownLatch(1);
    List<StashingHardlinkedSandboxedSpawn> sandboxes = new ArrayList<>();
    for (int i = 0; i < spawns; i++) {
      sandboxes.add(spawn("a", /* stash= */ null));
    }
    ExecutorService executor = Executors.newFixedThreadPool(spawns);
    try {
      List<Future<?>> created = new ArrayList<>();
      for (StashingHardlinkedSandboxedSpawn sandbox : sandboxes) {
        created.add(
            executor.submit(
                () -> {
                  sandbox.createFileSystem();
                  return null;
                }));
      }
      // The first spawn copies the original while all of them have failed to link it.
      failedLinksToOriginal.await();
      readable.countDown();
      for (Future<?> future : created) {
        future.get();
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(sourcesDir.getDirectoryEntries()).containsExactly(sourcesDir.getChild("0"));
    assertThat(linksTo(sourcesDir.getChild("0"))).isEqualTo(spawns);
    for (int i = 0; i < spawns; i++) {
      assertThat(read(sandboxBase.getRelative(i + "/execroot/main").getRelative(TOOL)))
          .isEqualTo("first");
    }
  }

  @Test
  public void spawnWaitingForACopy_canBeInterrupted() throws Exception {
    maxLinks = 100;
    links.put(original().asFragment(), maxLinks);
    failedLinksToOriginal = new CountDownLatch(2);
    readable = new CountDownLatch(1);
    StashingHardlinkedSandboxedSpawn copying = spawn("a", /* stash= */ null);
    StashingHardlinkedSandboxedSpawn waiting = spawn("a", /* stash= */ null);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> copied =
          executor.submit(
              () -> {
                copying.createFileSystem();
                return null;
              });
      reading.await();
      AtomicReference<Throwable> waitingFailure = new AtomicReference<>();
      Thread waitingThread =
          new Thread(
              () -> {
                try {
                  waiting.createFileSystem();
                } catch (Throwable t) {
                  waitingFailure.set(t);
                }
              });
      waitingThread.start();
      failedLinksToOriginal.await();
      waitingThread.interrupt();
      // Ends while the copy that it waits for is still being made.
      waitingThread.join();
      assertThat(waitingFailure.get()).isInstanceOf(InterruptedException.class);

      readable.countDown();
      copied.get();
    } finally {
      executor.shutdownNow();
    }
    assertThat(read(sandboxBase.getRelative("0/execroot/main").getRelative(TOOL)))
        .isEqualTo("first");
  }

  @Test
  public void linkFailureOnTheTargetSide_keepsSharingCopies() throws Exception {
    links.put(original().asFragment(), maxLinks);
    Path existing = sandboxBase.getRelative("existing");
    FileSystemUtils.writeContent(existing, UTF_8, "other");
    Path inMissingDirectory = sandboxBase.getRelative("missing/tool");

    assertThrows(IOException.class, () -> sources.linkOrCopy(original(), DIGEST, existing));
    assertThrows(
        IOException.class, () -> sources.linkOrCopy(original(), DIGEST, inMissingDirectory));
    Path first = sandboxBase.getRelative("first");
    Path second = sandboxBase.getRelative("second");

    assertThat(sources.linkOrCopy(original(), DIGEST, first)).isTrue();
    assertThat(sources.linkOrCopy(original(), DIGEST, second)).isTrue();
    assertThat(read(existing)).isEqualTo("other");
    assertThat(read(first)).isEqualTo("first");
    // The copy made for the first failed link is the one that the later links share.
    assertThat(sourcesDir.getDirectoryEntries()).containsExactly(sourcesDir.getChild("0"));
    assertThat(linksTo(sourcesDir.getChild("0"))).isEqualTo(2);
  }

  @Test
  public void failedCopy_leavesNoPartialCopy() throws Exception {
    maxLinks = 1;
    Path unused = stage("a", /* stash= */ null);
    unreadable = true;

    assertThrows(IOException.class, () -> stage("a", /* stash= */ null));
    assertThat(sourcesDir.getDirectoryEntries()).isEmpty();

    unreadable = false;
    assertThat(read(stage("a", /* stash= */ null))).isEqualTo("first");
    assertThat(sourcesDir.getDirectoryEntries()).hasSize(1);
  }

  @Test
  public void linkToCopy_isReusedWithTheStashedTree() throws Exception {
    maxLinks = 1;
    HardlinkSandboxStash stash = new HardlinkSandboxStash(1, new SynchronousTreeDeleter());
    // Both run at once, so the second one can't take the tree of the first.
    StashingHardlinkedSandboxedSpawn first = spawn("a", stash);
    first.createFileSystem();
    StashingHardlinkedSandboxedSpawn second = spawn("a", stash);
    second.createFileSystem();
    first.delete();
    second.delete();
    Path staged = stage("a", stash);

    assertThat(read(staged)).isEqualTo("first");
    // The first spawn linked to the original, and the second one to the copy. The third one got
    // the tree of the second one, which the stash kept, and made no link.
    assertThat(linksTo(execRoot.getRelative(TOOL))).isEqualTo(1);
    assertThat(sourcesDir.getDirectoryEntries()).containsExactly(sourcesDir.getChild("0"));
    assertThat(linksTo(sourcesDir.getChild("0"))).isEqualTo(1);
  }
}
