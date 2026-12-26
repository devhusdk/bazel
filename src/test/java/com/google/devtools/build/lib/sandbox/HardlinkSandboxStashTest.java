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
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Contents;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Reused;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.lib.vfs.util.FileSystems;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link HardlinkSandboxStash}. */
@RunWith(JUnit4.class)
public final class HardlinkSandboxStashTest {

  private static final String MNEMONIC = "Mnemonic";
  private static final ImmutableMap<String, String> THREE_FILES =
      ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "3");

  private final ManualClock clock = new ManualClock();
  private Path sandboxBase =
      new InMemoryFileSystem(clock, DigestHashFunction.SHA256).getPath("/sandbox");
  private final HardlinkSandboxStash stash =
      new HardlinkSandboxStash(/* maxTrees= */ 2, new SynchronousTreeDeleter());

  /** Creates the files, with their digests as contents, and returns the root of the tree. */
  private Path stage(String name, Map<String, String> files) throws Exception {
    Path root = root(name);
    root.createDirectoryAndParents();
    for (Map.Entry<String, String> file : files.entrySet()) {
      Path path = root.getRelative(file.getKey());
      path.getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContent(path, UTF_8, file.getValue());
    }
    return root;
  }

  private Path root(String name) {
    return sandboxBase.getRelative(name).getRelative("execroot");
  }

  private static Contents contents(Path root, Map<String, String> files) throws Exception {
    return new Contents(
        digests(files),
        ImmutableList.sortedCopyOf(PathFragment.HIERARCHICAL_COMPARATOR, directories(files)),
        SandboxHelpers.takeContentMapTimestamp(root.getParentDirectory()));
  }

  /** Adds a tree that was staged before the clock last ticked. */
  private Path add(String name, Map<String, String> files) throws Exception {
    Path root = stage(name, files);
    clock.advanceMillis(1);
    stash.add(MNEMONIC, root, contents(root, files));
    return root;
  }

  private Reused take(String name, Map<String, String> files) throws Exception {
    Path root = root(name);
    root.getParentDirectory().createDirectoryAndParents();
    return stash.take(MNEMONIC, root, digests(files), directories(files));
  }

  private static Map<PathFragment, byte[]> digests(Map<String, String> files) {
    Map<PathFragment, byte[]> digests = new HashMap<>();
    files.forEach((file, digest) -> digests.put(PathFragment.create(file), digest.getBytes(UTF_8)));
    return digests;
  }

  private static Set<PathFragment> directories(Map<String, String> files) {
    Set<PathFragment> directories = new HashSet<>();
    for (String file : files.keySet()) {
      PathFragment directory = PathFragment.create(file).getParentDirectory();
      while (directory != null && directories.add(directory)) {
        directory = directory.getParentDirectory();
      }
    }
    return directories;
  }

  @Test
  public void take_prefersTreeWithFewestChanges() throws Exception {
    ImmutableMap<String, String> wanted =
        ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "3", "pkg/d", "4", "pkg/e", "5");
    // Reusing either tree takes fewer changes than a new one.
    Path other = add("other", ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "3"));
    Path best =
        add("best", ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "3", "pkg/d", "4"));

    Reused reused = take("new", wanted);

    assertThat(reused.files()).hasSize(4);
    assertThat(best.getParentDirectory().exists()).isFalse();
    assertThat(other.exists()).isTrue();
  }

  @Test
  public void take_removesFilesWithOtherDigests() throws Exception {
    Path unused = add("old", ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "other"));

    Reused reused = take("new", THREE_FILES);

    assertThat(reused.files())
        .containsExactly(PathFragment.create("pkg/a"), PathFragment.create("pkg/b"));
    assertThat(root("new").getRelative("pkg").getDirectoryEntries())
        .containsExactly(root("new").getRelative("pkg/a"), root("new").getRelative("pkg/b"));
  }

  @Test
  public void take_bestTreeTakenWhileComparing_usesNextBest() throws Exception {
    Path best = add("best", THREE_FILES);
    Path nextBest = add("nextBest", ImmutableMap.of("pkg/a", "1", "pkg/b", "2", "pkg/c", "other"));
    CountDownLatch comparing = new CountDownLatch(1);
    CountDownLatch bestIsTaken = new CountDownLatch(1);
    Map<PathFragment, byte[]> slowFiles =
        new HashMap<>(digests(THREE_FILES)) {
          @Override
          public Set<Map.Entry<PathFragment, byte[]>> entrySet() {
            comparing.countDown();
            // Without the bound, a stash that compares under its lock would hang the test.
            assertThat(Uninterruptibles.awaitUninterruptibly(bestIsTaken, 10, SECONDS)).isTrue();
            return super.entrySet();
          }
        };
    root("slow").getParentDirectory().createDirectoryAndParents();

    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      Future<Reused> slow =
          executor.submit(
              () -> stash.take(MNEMONIC, root("slow"), slowFiles, directories(THREE_FILES)));
      comparing.await();
      Reused fast = take("fast", THREE_FILES);
      bestIsTaken.countDown();

      assertThat(fast.files()).hasSize(3);
      assertThat(slow.get().files())
          .containsExactly(PathFragment.create("pkg/a"), PathFragment.create("pkg/b"));
    }
    assertThat(best.exists()).isFalse();
    assertThat(nextBest.exists()).isFalse();
  }

  @Test
  public void take_ignoresTreeThatTakesMoreChangesThanNewOne() throws Exception {
    Path tree = add("old", ImmutableMap.of("pkg/a", "1", "pkg/b", "other", "pkg/c", "other"));

    assertThat(take("new", THREE_FILES)).isNull();
    assertThat(tree.exists()).isTrue();
    assertThat(root("new").exists()).isFalse();
  }

  @Test
  public void take_ignoresTreeOfOtherMnemonic() throws Exception {
    Path tree = add("old", THREE_FILES);
    Path root = root("new");
    root.getParentDirectory().createDirectoryAndParents();

    assertThat(stash.take("Other", root, digests(THREE_FILES), directories(THREE_FILES))).isNull();
    assertThat(tree.exists()).isTrue();
  }

  @Test
  public void add_evictsOldestTree() throws Exception {
    Path first = add("first", THREE_FILES);
    Path second = add("second", THREE_FILES);
    Path third = add("third", THREE_FILES);

    assertThat(first.getParentDirectory().exists()).isFalse();
    assertThat(second.exists()).isTrue();
    assertThat(third.exists()).isTrue();
  }

  @Test
  public void changeInSameClockTickAsStaging_isFound() throws Exception {
    Path root = stage("old", THREE_FILES);
    Contents contents = contents(root, THREE_FILES);
    root.getRelative("pkg/a").delete();
    FileSystemUtils.writeContent(root.getRelative("pkg/a"), UTF_8, "replaced");
    stash.add(MNEMONIC, root, contents);

    Reused reused = take("new", THREE_FILES);

    assertThat(reused).isNotNull();
    assertThat(reused.files()).isEmpty();
    assertThat(root("new").getRelative("pkg/a").exists()).isFalse();
  }

  /** Uses the native file system, as the change times after a move are up to the file system. */
  @Test
  public void directoriesThatPreviousSpawnSwapped_areStagedAgain() throws Exception {
    sandboxBase = TestUtils.createUniqueTmpDir(FileSystems.getNativeFileSystem());
    ImmutableMap<String, String> files = ImmutableMap.of("one/sub/file", "1", "two/sub/file", "2");
    Path root = stage("old", files);
    // Directories staged in the clock tick of the timestamp count as changed, whether they were
    // swapped or not.
    long staged = SandboxHelpers.takeContentMapTimestamp(root.getParentDirectory());
    Contents contents;
    do {
      contents = contents(root, files);
    } while (contents.timestamp() == staged);
    Path aside = root.getRelative("aside");
    root.getRelative("one").renameTo(aside);
    root.getRelative("two").renameTo(root.getRelative("one"));
    aside.renameTo(root.getRelative("two"));
    stash.add(MNEMONIC, root, contents);

    Reused reused = take("new", files);

    assertThat(reused).isNotNull();
    assertThat(reused.files()).isEmpty();
    assertThat(root("new").getRelative("one/sub/file").exists()).isFalse();
    assertThat(root("new").getRelative("two/sub/file").exists()).isFalse();
  }

  @Test
  public void permissionsThatPreviousSpawnChanged_areRestored() throws Exception {
    Path root = add("old", THREE_FILES);
    int permissions = root.getParentDirectory().stat().getPermissions();
    root.getRelative("pkg").chmod(0);

    assertThat(take("new", THREE_FILES)).isNotNull();

    assertThat(root("new").getRelative("pkg").stat().getPermissions()).isEqualTo(permissions);
  }

  @Test
  public void directoryWithTwoSpellings_isNotReused() throws Exception {
    sandboxBase =
        new InMemoryFileSystem(clock, DigestHashFunction.SHA256) {
          @Override
          public boolean mayBeCaseOrNormalizationInsensitive() {
            return true;
          }
        }.getPath("/sandbox");
    ImmutableMap<String, String> files = ImmutableMap.of("Dir/a", "1", "dir/b", "2");
    Path root = add("old", files);

    assertThat(take("new", files)).isNull();
    assertThat(root.getParentDirectory().exists()).isFalse();
  }
}
