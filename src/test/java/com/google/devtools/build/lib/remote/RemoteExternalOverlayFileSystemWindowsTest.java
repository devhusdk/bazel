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
package com.google.devtools.build.lib.remote;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.SymlinkNode;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.eventbus.EventBus;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import java.io.IOException;
import java.time.Duration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link RemoteExternalOverlayFileSystem} with the path semantics of Windows. */
@RunWith(JUnit4.class)
public final class RemoteExternalOverlayFileSystemWindowsTest {
  private static final PathFragment EXTERNAL_ROOT = PathFragment.create("C:/output/external");

  private final DigestUtil digestUtil =
      new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
  private final InMemoryFileSystem nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
  private final RemoteExternalOverlayFileSystem overlay =
      new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);

  @Before
  public void setUp() throws Exception {
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(new EventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1),
        "cache");
  }

  @After
  public void tearDown() throws Exception {
    overlay.afterCommand();
  }

  @Test
  public void injectRemoteRepo_nameShapedLikeShortName_accepted() throws Exception {
    // The directories of MSYS2 packages with an epoch in their version, which have siblings that
    // start with the same characters.
    var packageDir =
        Directory.newBuilder().addFiles(file("desc")).addFiles(file("files~1.txt")).build();
    var packageDirDigest = digestUtil.compute(packageDir);
    var root = Directory.newBuilder().addSymlinks(symlink("link~1"));
    for (var name :
        new String[] {"grep-1~3.0-7", "grep-1~4.0-7", "grep-3.11-1", "groff-1.23.0-7"}) {
      root.addDirectories(DirectoryNode.newBuilder().setName(name).setDigest(packageDirDigest));
    }

    assertThat(inject(Tree.newBuilder().setRoot(root).addChildren(packageDir).build())).isTrue();

    // Path#getChild would expand short names, which requires a Windows host.
    var repoDir = EXTERNAL_ROOT.getChild("repo");
    assertThat(overlay.isSymbolicLink(repoDir.getChild("link~1"))).isTrue();
    for (var name : new String[] {"grep-1~3.0-7", "grep-1~4.0-7"}) {
      for (var file : new String[] {"desc", "files~1.txt"}) {
        var path = repoDir.getChild(name).getChild(file);
        assertThat(overlay.isFile(path, /* followSymlinks= */ true)).isTrue();
      }
    }
  }

  @Test
  public void injectRemoteRepo_nameMayBeShortNameOfSibling_rejected() {
    String[][] shortAndLongNames = {
      {"PROGRA~1", "Program Files"},
      {"progr~12", "Program Files"},
      {"MYDOCS~1", "My Docs"},
      {"grep-1~3.0-7", "grep-1_long.0-7"},
      {"ABCDEF~1.HTM", "abcdefgh.html"},
      {"ARCHIV~1.GZ", "archive.tar.gz"},
      {"BASHRC~1", ".bashrc"},
      {"A_B~1", "a+b"},
      // Windows hashes the name if too many files share their first characters.
      {"ABF00D~1.TXT", "abcdefghij.txt"},
      // The short name of a name outside of ASCII depends on the code page.
      {"ABCDEF~1", "\u00e6\u00f8\u00e5"},
    };
    for (var names : shortAndLongNames) {
      for (var root :
          new Directory.Builder[] {
            Directory.newBuilder().addFiles(file(names[0])).addFiles(file(names[1])),
            Directory.newBuilder().addSymlinks(symlink(names[0])).addFiles(file(names[1])),
          }) {
        var e =
            assertThrows(
                names[0],
                IOException.class,
                () -> inject(Tree.newBuilder().setRoot(root).build()));
        assertThat(e).hasMessageThat().contains("tree node name: " + names[0]);
      }
    }
  }

  @Test
  public void injectRemoteRepo_nameIsNotShortNameOfSibling_accepted() throws Exception {
    String[][] names = {
      // Windows doesn't generate a short name for a name that is valid as one.
      {"ABCDEF~1", "abcdefgh"},
      {"ABCDEF~1.TXT", "abcdefg.txt"},
      {"PROGRA~1", "Profile Files"},
      {"ABCDEF~1.TXT", "abcdefghij.html"},
      {"ABCDEF~1", "abcdefghij.txt"},
      // Too long for a short name.
      {"abcdefg~1", "abcdefghij"},
      {"abcdef~1.html", "abcdefghij.html"},
    };
    for (var pair : names) {
      var root = Directory.newBuilder().addFiles(file(pair[0])).addFiles(file(pair[1]));
      assertThat(inject(Tree.newBuilder().setRoot(root).build())).isTrue();
      var path = EXTERNAL_ROOT.getChild("repo").getChild(pair[0]);
      assertThat(overlay.isFile(path, /* followSymlinks= */ true)).isTrue();
    }
  }

  @Test
  public void injectRemoteRepo_notASingleSegment_rejected() {
    for (var name :
        new String[] {
          "", ".", "..", "../a", "..\\a", "a/b", "a\\b", "/a", "\\a", "C:/a", "C:\\a"
        }) {
      var root = Directory.newBuilder().addFiles(file(name));
      var e =
          assertThrows(
              name, IOException.class, () -> inject(Tree.newBuilder().setRoot(root).build()));
      assertThat(e).hasMessageThat().contains("invalid remote repo tree node name: " + name);
    }
  }

  @Test
  public void injectRemoteRepo_readOnlyPrefetchedFileOnDisk_kept() throws Exception {
    // A prefetched file left on disk by an earlier server. Windows reports a read-only file as
    // 0555, never as the 0444 of a non-executable file.
    var repoBazel = nativeFs.getPath(EXTERNAL_ROOT.getChild("repo").getChild("REPO.bazel"));
    repoBazel.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(repoBazel, UTF_8, "contents");
    repoBazel.chmod(0555);
    long nodeId = repoBazel.stat().getNodeId();

    var root = Directory.newBuilder().addFiles(file("REPO.bazel"));

    assertThat(inject(Tree.newBuilder().setRoot(root).build())).isTrue();

    // The mocked prefetcher doesn't download anything, so a deleted file would be missing.
    assertThat(repoBazel.stat(Symlinks.NOFOLLOW).getNodeId()).isEqualTo(nodeId);
    assertThat(FileSystemUtils.readContent(repoBazel, UTF_8)).isEqualTo("contents");
  }

  private boolean inject(Tree tree) throws IOException, InterruptedException {
    return overlay.injectRemoteRepo(RepositoryName.createUnvalidated("repo"), tree, "marker");
  }

  private FileNode file(String name) {
    return FileNode.newBuilder()
        .setName(name)
        .setDigest(digestUtil.compute("contents".getBytes(UTF_8)))
        .build();
  }

  private static SymlinkNode symlink(String name) {
    return SymlinkNode.newBuilder().setName(name).setTarget("target").build();
  }
}
