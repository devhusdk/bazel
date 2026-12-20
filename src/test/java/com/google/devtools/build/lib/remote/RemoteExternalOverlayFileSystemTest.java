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
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.SymlinkNode;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSymlinkLoopException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.UnixGlob;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SkyFunction;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RemoteExternalOverlayFileSystemTest {
  private final SkyFunction.Environment env = mock(SkyFunction.Environment.class);

  @Test
  public void injectUploadedRepo_keepsNativeFilesWhenInstallingMetadata() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public byte[] getFastDigest(PathFragment path) {
            return null;
          }
        };
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.openRepoFileIfAvailable(any(), any())).thenCallRealMethod();
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      var repo = RepositoryName.create("repo");
      var repoDir = externalRoot.getChild(repo.getName());
      nativeFs.getPath(repoDir).createDirectoryAndParents();
      var digest = digestUtil.compute("contents".getBytes(UTF_8));
      var root = Directory.newBuilder();
      for (var name : ImmutableList.of("defs.bzl", "data")) {
        var file = nativeFs.getPath(repoDir.getChild(name));
        FileSystemUtils.writeContent(file, UTF_8, "contents");
        file.setLastModifiedTime(123000L);
        root.addFiles(FileNode.newBuilder().setName(name).setDigest(digest));
      }
      overlay.injectUploadedRepo(repo, Tree.newBuilder().setRoot(root).build(), "marker");

      // The cache is empty: both Starlark and ordinary reads must use the existing local files.
      for (var name : ImmutableList.of("defs.bzl", "data")) {
        var path = repoDir.getChild(name);
        assertThat(overlay.getPath(path).getFastDigest())
            .isEqualTo(DigestUtil.toBinaryDigest(digest));
        assertThat(FileSystemUtils.readContent(overlay.getPath(path), UTF_8)).isEqualTo("contents");
        assertThat(nativeFs.getPath(path).getLastModifiedTime()).isEqualTo(123000L);
      }

      var invalid =
          Tree.newBuilder()
              .setRoot(
                  Directory.newBuilder()
                      .addFiles(FileNode.newBuilder().setName("data").setDigest(digest))
                      .addFiles(FileNode.newBuilder().setName("../escape").setDigest(digest)))
              .build();
      assertThrows(IOException.class, () -> overlay.injectUploadedRepo(repo, invalid, "marker"));
      assertThat(overlay.getPath(repoDir.getChild("data")).getFastDigest()).isNull();
      assertThat(FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("data")), UTF_8))
          .isEqualTo("contents");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void hasExactSymlinkTarget_danglingNativeSymlink() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay =
        new RemoteExternalOverlayFileSystem(PathFragment.create("/output/external"), nativeFs);
    var link = overlay.getPath("/output/link");
    var target = PathFragment.create("/output/missing");
    link.getParentDirectory().createDirectoryAndParents();
    link.createSymbolicLink(target);

    assertThat(link.exists()).isFalse();
    assertThat(overlay.hasExactSymlinkTarget(link.asFragment(), target)).isTrue();

    link.delete();
    link.createSymbolicLink(PathFragment.create("/output/elsewhere"));
    assertThat(overlay.hasExactSymlinkTarget(link.asFragment(), target)).isFalse();
  }

  @Test
  public void getInputStream_lostFileDownloadedBefore_readFromDisk() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    when(prefetcher.openRepoFileIfAvailable(any(), any())).thenCallRealMethod();
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      // The remote cache doesn't have the contents of the files.
      var repo = RepositoryName.create("repo");
      var root = Directory.newBuilder();
      for (var name : ImmutableList.of("downloaded", "missing", "modified")) {
        root.addFiles(
            FileNode.newBuilder()
                .setName(name)
                .setDigest(digestUtil.compute("contents".getBytes(UTF_8))));
      }
      assertThat(
              overlay.injectRemoteRepo(
                  repo, Tree.newBuilder().setRoot(root).build(), "marker", env))
          .isTrue();
      // The repo is still served from memory, but some of its files have been downloaded, e.g. as
      // inputs of an action.
      var repoDir = externalRoot.getChild(repo.getName());
      nativeFs.getPath(repoDir).createDirectoryAndParents();
      FileSystemUtils.writeContent(
          nativeFs.getPath(repoDir.getChild("downloaded")), UTF_8, "contents");
      FileSystemUtils.writeContent(
          nativeFs.getPath(repoDir.getChild("modified")), UTF_8, "CONTENTS");

      assertThat(
              FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("downloaded")), UTF_8))
          .isEqualTo("contents");
      assertThrows(
          IOException.class,
          () -> FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("missing"))));
      assertThrows(
          IOException.class,
          () -> FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("modified"))));
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void prefetchFileAsync_inMemoryFile_readNeedsNoFurtherDownload() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var buildDigest = digestUtil.compute("BUILD contents".getBytes(UTF_8));
    var bzlDigest = digestUtil.compute("bzl contents".getBytes(UTF_8));
    var cacheClient =
        new InMemoryCacheClient(ImmutableMap.of(buildDigest, "BUILD contents".getBytes(UTF_8)));
    var cache = new InMemoryCombinedCache(cacheClient, digestUtil);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    when(prefetcher.openRepoFileIfAvailable(any(), any())).thenCallRealMethod();
    overlay.beforeCommand(
        cache,
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      var repo = RepositoryName.create("repo");
      var root =
          Directory.newBuilder()
              .addFiles(FileNode.newBuilder().setName("BUILD").setDigest(buildDigest))
              .addFiles(FileNode.newBuilder().setName("defs.bzl").setDigest(bzlDigest));
      assertThat(
              overlay.injectRemoteRepo(
                  repo, Tree.newBuilder().setRoot(root).build(), "marker", env))
          .isTrue();
      var buildFile = overlay.getPath(externalRoot.getRelative("repo/BUILD"));

      var prefetch = buildFile.prefetchFileAsync();

      assertThat(prefetch).isNotNull();
      prefetch.get();
      assertThat(cacheClient.getNumSuccessfulDownloads()).isEqualTo(1);
      assertThat(FileSystemUtils.readContent(buildFile, UTF_8)).isEqualTo("BUILD contents");
      assertThat(cacheClient.getNumSuccessfulDownloads()).isEqualTo(1);
      assertThat(buildFile.prefetchFileAsync()).isNull();
      // Starlark files are on disk already, as are the files of repos that aren't held in memory.
      assertThat(overlay.getPath(externalRoot.getRelative("repo/defs.bzl")).prefetchFileAsync())
          .isNull();
      assertThat(overlay.getPath(externalRoot.getRelative("other/BUILD")).prefetchFileAsync())
          .isNull();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void prefetchFileAsync_lostFile_readReportsLoss() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    when(prefetcher.openRepoFileIfAvailable(any(), any())).thenCallRealMethod();
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      // The remote cache doesn't have the contents of the file.
      var repo = RepositoryName.create("repo");
      var root =
          Directory.newBuilder()
              .addFiles(
                  FileNode.newBuilder()
                      .setName("BUILD")
                      .setDigest(digestUtil.compute("BUILD contents".getBytes(UTF_8))));
      assertThat(
              overlay.injectRemoteRepo(
                  repo, Tree.newBuilder().setRoot(root).build(), "marker", env))
          .isTrue();
      var buildFile = overlay.getPath(externalRoot.getRelative("repo/BUILD"));

      var prefetch = buildFile.prefetchFileAsync();

      assertThat(prefetch).isNotNull();
      assertThat(prefetch.get()).isNull();
      var e = assertThrows(IOException.class, () -> FileSystemUtils.readContent(buildFile));
      assertThat(e).hasMessageThat().contains("no longer available");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void getInputStream_downloadFailsForFileDownloadedBefore_readFromDisk() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var cacheClient = new InMemoryCacheClient();
    // The remote cache has the contents, but fails to serve them.
    cacheClient.addDownloadFailure(
        digestUtil.compute("contents".getBytes(UTF_8)), new IOException("503 Service Unavailable"));
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    when(prefetcher.openRepoFileIfAvailable(any(), any())).thenCallRealMethod();
    overlay.beforeCommand(
        new InMemoryCombinedCache(cacheClient, digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      var repo = RepositoryName.create("repo");
      var root = Directory.newBuilder();
      for (var name : ImmutableList.of("downloaded", "missing", "modified")) {
        root.addFiles(
            FileNode.newBuilder()
                .setName(name)
                .setDigest(digestUtil.compute("contents".getBytes(UTF_8))));
      }
      assertThat(
              overlay.injectRemoteRepo(
                  repo, Tree.newBuilder().setRoot(root).build(), "marker", env))
          .isTrue();
      // The repo is still served from memory, but some of its files have been downloaded, e.g. as
      // inputs of an action.
      var repoDir = externalRoot.getChild(repo.getName());
      nativeFs.getPath(repoDir).createDirectoryAndParents();
      FileSystemUtils.writeContent(
          nativeFs.getPath(repoDir.getChild("downloaded")), UTF_8, "contents");
      FileSystemUtils.writeContent(
          nativeFs.getPath(repoDir.getChild("modified")), UTF_8, "CONTENTS");

      assertThat(
              FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("downloaded")), UTF_8))
          .isEqualTo("contents");
      assertThrows(
          IOException.class,
          () -> FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("missing"))));
      assertThrows(
          IOException.class,
          () -> FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("modified"))));
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureMaterialized_previousCallerFinishesBeforeTaskSubmission() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var cache = new InMemoryCombinedCache(digestUtil);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var reporter = new Reporter();
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    overlay.beforeCommand(
        cache,
        prefetcher,
        reporter,
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      var repo = RepositoryName.create("repo");
      assertThat(overlay.injectRemoteRepo(repo, Tree.getDefaultInstance(), "marker", env)).isTrue();
      var delayedRepo = mock(RepositoryName.class);
      when(delayedRepo.getMarkerFileName()).thenReturn(repo.getMarkerFileName());
      var calls = new AtomicInteger();
      when(delayedRepo.getName())
          .thenAnswer(
              unused -> {
                // Finish another caller after the presence check but before task submission.
                if (calls.incrementAndGet() == 2) {
                  overlay.ensureMaterialized(repo, /* location= */ null, reporter);
                }
                return repo.getName();
              });

      overlay.ensureMaterialized(delayedRepo, /* location= */ null, reporter);

      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(externalRoot.getChild(repo.getMarkerFileName())), UTF_8))
          .isEqualTo("marker");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureMaterialized_nativeRepoWithSymlinkIntoCachedRepo_materializesTargetRepo()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var cache = new InMemoryCombinedCache(digestUtil);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var reporter = new Reporter();
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
              for (var input : inputs) {
                var path = nativeFs.getPath(input.getExecPath());
                path.getParentDirectory().createDirectoryAndParents();
                FileSystemUtils.writeContent(path, UTF_8, "binary_contents");
              }
              return immediateVoidFuture();
            });
    overlay.beforeCommand(
        cache,
        prefetcher,
        reporter,
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      var cachedRepo = RepositoryName.create("cached_repo");
      var binDir =
          Directory.newBuilder()
              .addFiles(
                  FileNode.newBuilder()
                      .setName("python3")
                      .setDigest(digestUtil.compute("binary_contents".getBytes(UTF_8)))
                      .setIsExecutable(true))
              .build();
      var rootDir =
          Directory.newBuilder()
              .addDirectories(
                  DirectoryNode.newBuilder().setName("bin").setDigest(digestUtil.compute(binDir)))
              .build();
      var tree = Tree.newBuilder().setRoot(rootDir).addChildren(binDir).build();
      assertThat(overlay.injectRemoteRepo(cachedRepo, tree, "cached_marker", env)).isTrue();

      var unrelatedCachedRepo = RepositoryName.create("unrelated_cached_repo");
      assertThat(overlay.injectRemoteRepo(unrelatedCachedRepo, tree, "unrelated_marker", env))
          .isTrue();

      // Non-existent repo directory is ignored.
      overlay.ensureMaterialized(
          RepositoryName.create("nonexistent_repo"), /* location= */ null, reporter);

      var nativeRepo = RepositoryName.create("native_repo");
      var nativeRepoDir = externalRoot.getChild(nativeRepo.getName());
      nativeFs.getPath(nativeRepoDir.getChild("sub")).createDirectoryAndParents();
      FileSystemUtils.writeContent(
          nativeFs.getPath(nativeRepoDir.getChild("regular_file")), UTF_8, "native");
      nativeFs
          .getPath(nativeRepoDir.getChild("link_to_regular_file"))
          .createSymbolicLink(PathFragment.create("regular_file"));
      nativeFs
          .getPath(nativeRepoDir.getChild("dangling_link"))
          .createSymbolicLink(PathFragment.create("does_not_exist"));
      nativeFs
          .getPath(nativeRepoDir.getChild("loop_a"))
          .createSymbolicLink(PathFragment.create("loop_b"));
      nativeFs
          .getPath(nativeRepoDir.getChild("loop_b"))
          .createSymbolicLink(PathFragment.create("loop_a"));
      nativeFs
          .getPath(nativeRepoDir.getRelative("sub/python_target"))
          .createSymbolicLink(PathFragment.create("../../cached_repo/bin/python3"));
      nativeFs
          .getPath(nativeRepoDir.getChild("python"))
          .createSymbolicLink(nativeRepoDir.getRelative("sub/python_target"));

      overlay.ensureMaterialized(nativeRepo, /* location= */ null, reporter);

      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(externalRoot.getChild(cachedRepo.getMarkerFileName())), UTF_8))
          .isEqualTo("cached_marker");
      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(nativeRepoDir.getChild("python")).resolveSymbolicLinks(), UTF_8))
          .isEqualTo("binary_contents");
      assertThat(
              nativeFs
                  .getPath(externalRoot.getChild(unrelatedCachedRepo.getMarkerFileName()))
                  .exists())
          .isFalse();

      // Already-materialized repos are not walked for symlinks.
      nativeFs
          .getPath(externalRoot.getChild(cachedRepo.getName()).getChild("extra_link"))
          .createSymbolicLink(PathFragment.create("../unrelated_cached_repo/bin/python3"));
      overlay.ensureMaterialized(cachedRepo, /* location= */ null, reporter);
      assertThat(
              nativeFs
                  .getPath(externalRoot.getChild(unrelatedCachedRepo.getMarkerFileName()))
                  .exists())
          .isFalse();

      // Once the last remaining cached repo is materialized during a directory walk, the walk
      // stops early and subsequent walks return immediately.
      var nativeRepo2 = RepositoryName.create("native_repo2");
      var nativeRepo2Dir = externalRoot.getChild(nativeRepo2.getName());
      nativeFs.getPath(nativeRepo2Dir).createDirectoryAndParents();
      nativeFs
          .getPath(nativeRepo2Dir.getChild("a_link"))
          .createSymbolicLink(PathFragment.create("../unrelated_cached_repo/bin/python3"));
      nativeFs
          .getPath(nativeRepo2Dir.getChild("z_link"))
          .createSymbolicLink(PathFragment.create("../unrelated_cached_repo/bin/python3"));
      overlay.ensureMaterialized(nativeRepo2, /* location= */ null, reporter);
      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(externalRoot.getChild(unrelatedCachedRepo.getMarkerFileName())),
                  UTF_8))
          .isEqualTo("unrelated_marker");
      overlay.ensureMaterialized(nativeRepo2, /* location= */ null, reporter);
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_acceptsNamesEndingInDots() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var digest = digestUtil.compute("contents".getBytes(UTF_8));
    var child =
        Directory.newBuilder()
            .addFiles(FileNode.newBuilder().setName("name..").setDigest(digest))
            .build();
    var tree =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addFiles(FileNode.newBuilder().setName("._.").setDigest(digest))
                    .addDirectories(
                        DirectoryNode.newBuilder()
                            .setName("directory.")
                            .setDigest(digestUtil.compute(child)))
                    .addSymlinks(SymlinkNode.newBuilder().setName("link.").setTarget("._.")))
            .addChildren(child)
            .build();
    var overlay = newOverlay(digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(RepositoryName.create("trailing_dots"), tree, "marker", env))
          .isTrue();
      var repo = overlay.getPath("/output/external/trailing_dots");
      assertThat(repo.getRelative("._.").isFile()).isTrue();
      assertThat(repo.getRelative("directory.").isDirectory()).isTrue();
      assertThat(repo.getRelative("directory./name..").isFile()).isTrue();
      assertThat(repo.getRelative("link.").readSymbolicLink().getPathString()).isEqualTo("._.");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_usesHostPathSeparators() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var name = "run-kata\\x2dcontainers.mount";
    var file = FileNode.newBuilder().setName(name).setDigest(digestUtil.compute(new byte[0]));
    var tree = Tree.newBuilder().setRoot(Directory.newBuilder().addFiles(file)).build();
    var overlay = newOverlay(digestUtil);
    var repo = RepositoryName.create("systemd_unit");
    try {
      if (OS.getCurrent() == OS.WINDOWS) {
        var error =
            assertThrows(IOException.class, () -> overlay.injectRemoteRepo(repo, tree, "", env));
        assertThat(error).hasMessageThat().contains("invalid remote repo tree node name: " + name);
      } else {
        assertThat(overlay.injectRemoteRepo(repo, tree, "marker", env)).isTrue();
        assertThat(overlay.getPath("/output/external/systemd_unit").getChild(name).isFile())
            .isTrue();
      }
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_rejectsUnsafeNodeNames() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var child = Directory.getDefaultInstance();
    var digest = digestUtil.compute(child);
    var overlay = newOverlay(digestUtil);
    try {
      int index = 0;
      for (String name :
          new String[] {
            "",
            ".",
            "..",
            "../outside",
            "/outside",
            "C:/outside",
            "nested/file",
            "../../../../../.bashrc.bzl",
            "/etc/cron.d/evil.bzl"
          }) {
        for (String kind : new String[] {"file", "directory", "symlink"}) {
          var root = Directory.newBuilder();
          switch (kind) {
            case "file" -> root.addFiles(FileNode.newBuilder().setName(name).setDigest(digest));
            case "directory" ->
                root.addDirectories(DirectoryNode.newBuilder().setName(name).setDigest(digest));
            case "symlink" ->
                root.addSymlinks(SymlinkNode.newBuilder().setName(name).setTarget("target"));
            default -> throw new AssertionError(kind);
          }
          var tree = Tree.newBuilder().setRoot(root).addChildren(child).build();
          var repo = RepositoryName.create("unsafe_" + index++);
          var error =
              assertThrows(IOException.class, () -> overlay.injectRemoteRepo(repo, tree, "", env));
          assertThat(error)
              .hasMessageThat()
              .contains("invalid remote repo tree node name: " + name);
        }
      }
    } finally {
      overlay.afterCommand();
    }
  }

  private static RemoteExternalOverlayFileSystem newOverlay(DigestUtil digestUtil)
      throws Exception {
    var overlay =
        new RemoteExternalOverlayFileSystem(
            PathFragment.create("/output/external"),
            new InMemoryFileSystem(DigestHashFunction.SHA256));
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    return overlay;
  }

  private static final PathFragment EXTERNAL_ROOT = PathFragment.create("/output/external");
  private static final PathFragment DEP_LIB = EXTERNAL_ROOT.getRelative("dep/lib");

  /**
   * Returns an overlay with the repo "dep" held in memory, which has the files {@code
   * lib/libfoo.so} and {@code lib/sub/libbar.so.1} that its native directory lacks. The paths that
   * are prefetched are added to the given list.
   */
  private RemoteExternalOverlayFileSystem overlayWithInMemoryDep(
      InMemoryFileSystem nativeFs, List<PathFragment> prefetched) throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    doAnswer(
            invocation -> {
              Iterable<ActionInput> inputs = invocation.getArgument(1);
              inputs.forEach(input -> prefetched.add(input.getExecPath()));
              return immediateVoidFuture();
            })
        .when(prefetcher)
        .prefetchFilesInterruptibly(isNull(), any(), any(), any(), any());
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    var sub =
        Directory.newBuilder()
            .addFiles(
                FileNode.newBuilder()
                    .setName("libbar.so.1")
                    .setDigest(digestUtil.compute("bar".getBytes(UTF_8))))
            .build();
    var lib =
        Directory.newBuilder()
            .addFiles(
                FileNode.newBuilder()
                    .setName("libfoo.so")
                    .setDigest(digestUtil.compute("foo".getBytes(UTF_8))))
            .addDirectories(
                DirectoryNode.newBuilder().setName("sub").setDigest(digestUtil.compute(sub)))
            .build();
    var tree =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addDirectories(
                        DirectoryNode.newBuilder()
                            .setName("lib")
                            .setDigest(digestUtil.compute(lib))))
            .addChildren(lib)
            .addChildren(sub)
            .build();
    assertThat(overlay.injectRemoteRepo(RepositoryName.create("dep"), tree, "marker", env)).isTrue();
    return overlay;
  }

  @Test
  public void read_throughNativeSymlinkIntoInMemoryRepo_servedFromMemory() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = overlayWithInMemoryDep(nativeFs, new ArrayList<>());
    try {
      // A native repo with symlinks into the repo held in memory, as a repo rule creates them from
      // the paths of the repo's files while it is materialized, and with a symlink to a native
      // directory.
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      nativeFs.getPath(repoDir.getChild("dir")).createDirectoryAndParents();
      FileSystemUtils.writeContent(nativeFs.getPath(repoDir.getChild("BUILD")), UTF_8, "");
      nativeFs.getPath(repoDir.getChild("abs_lib")).createSymbolicLink(DEP_LIB);
      nativeFs
          .getPath(repoDir.getChild("rel_lib"))
          .createSymbolicLink(PathFragment.create("../dep/lib"));
      nativeFs
          .getPath(repoDir.getChild("chain"))
          .createSymbolicLink(PathFragment.create("abs_lib/sub"));
      nativeFs
          .getPath(repoDir.getChild("file_link"))
          .createSymbolicLink(PathFragment.create("rel_lib/libfoo.so"));
      nativeFs.getPath(repoDir.getChild("native_dir")).createSymbolicLink(PathFragment.create("dir"));

      var absLib = overlay.getPath(repoDir.getChild("abs_lib"));
      assertThat(absLib.isSymbolicLink()).isTrue();
      assertThat(absLib.readSymbolicLink()).isEqualTo(DEP_LIB);
      assertThat(absLib.isDirectory()).isTrue();
      assertThat(absLib.getDirectoryEntries().stream().map(Path::getBaseName))
          .containsExactly("libfoo.so", "sub");
      assertThat(overlay.getPath(repoDir.getRelative("rel_lib/libfoo.so")).isFile()).isTrue();
      assertThat(overlay.getPath(repoDir.getRelative("chain/libbar.so.1")).getFileSize())
          .isEqualTo(3);
      assertThat(overlay.getPath(repoDir.getRelative("chain/libbar.so.1")).resolveSymbolicLinks())
          .isEqualTo(overlay.getPath(DEP_LIB.getRelative("sub/libbar.so.1")));
      var fileLink = overlay.getPath(repoDir.getChild("file_link"));
      assertThat(fileLink.isFile()).isTrue();
      assertThat(fileLink.exists()).isTrue();
      assertThat(fileLink.stat().getSize()).isEqualTo(3);
      assertThat(fileLink.statIfFound()).isNotNull();
      assertThat(fileLink.getFileSize()).isEqualTo(3);
      assertThat(overlay.getPath(repoDir).readdir(Symlinks.FOLLOW))
          .containsExactly(
              new Dirent("BUILD", Dirent.Type.FILE),
              new Dirent("dir", Dirent.Type.DIRECTORY),
              new Dirent("abs_lib", Dirent.Type.DIRECTORY),
              new Dirent("rel_lib", Dirent.Type.DIRECTORY),
              new Dirent("chain", Dirent.Type.DIRECTORY),
              new Dirent("file_link", Dirent.Type.FILE),
              new Dirent("native_dir", Dirent.Type.DIRECTORY));
      assertThat(
              new UnixGlob.Builder(overlay.getPath(repoDir), SyscallCache.NO_CACHE)
                  .addPattern("*_lib/**/*.so*")
                  .glob()
                  .stream()
                  .map(path -> path.relativeTo(overlay.getPath(repoDir)).getPathString()))
          .containsExactly(
              "abs_lib/libfoo.so",
              "abs_lib/sub/libbar.so.1",
              "rel_lib/libfoo.so",
              "rel_lib/sub/libbar.so.1");
      // Missing paths are missing either way.
      assertThat(overlay.getPath(repoDir.getRelative("abs_lib/missing")).exists()).isFalse();
      assertThat(overlay.getPath(repoDir.getRelative("abs_lib/missing/file")).statIfFound())
          .isNull();
      assertThat(overlay.getPath(repoDir.getRelative("missing/file")).statIfFound()).isNull();
      assertThrows(
          FileNotFoundException.class,
          () -> overlay.getPath(repoDir.getRelative("abs_lib/missing")).stat());
      // Nothing has been materialized for these reads.
      assertThat(nativeFs.getPath(DEP_LIB).exists()).isFalse();

      // A native symlink is still followed natively.
      FileSystemUtils.writeContent(nativeFs.getPath(repoDir.getRelative("dir/file")), UTF_8, "");
      assertThat(overlay.getPath(repoDir.getRelative("native_dir/file")).isFile()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void read_symlinkLoopsInNativeRepo_endResolution() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = overlayWithInMemoryDep(nativeFs, new ArrayList<>());
    try {
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      nativeFs.getPath(repoDir).createDirectoryAndParents();
      nativeFs.getPath(repoDir.getChild("self")).createSymbolicLink(PathFragment.create("self"));
      nativeFs.getPath(repoDir.getChild("ping")).createSymbolicLink(PathFragment.create("pong"));
      nativeFs.getPath(repoDir.getChild("pong")).createSymbolicLink(PathFragment.create("ping"));
      nativeFs.getPath(repoDir.getChild("up")).createSymbolicLink(PathFragment.create("."));
      nativeFs.getPath(repoDir.getChild("lib")).createSymbolicLink(DEP_LIB);

      // Following a loop fails with the error the native file system reports for it, which
      // exists() and isDirectory() propagate rather than reporting the path as missing.
      for (var name : ImmutableList.of("self", "ping", "self/file", "ping/file")) {
        var path = overlay.getPath(repoDir.getRelative(name));
        var nativePath = nativeFs.getPath(repoDir.getRelative(name));
        assertThrows(FileSymlinkLoopException.class, path::exists);
        assertThrows(FileSymlinkLoopException.class, path::isDirectory);
        assertThat(outcome(() -> path.exists(Symlinks.NOFOLLOW)))
            .isEqualTo(outcome(() -> nativePath.exists(Symlinks.NOFOLLOW)));
      }
      assertThat(overlay.getPath(repoDir.getChild("self")).exists(Symlinks.NOFOLLOW)).isTrue();
      assertThat(overlay.getPath(repoDir).readdir(Symlinks.FOLLOW))
          .containsExactly(
              new Dirent("self", Dirent.Type.UNKNOWN),
              new Dirent("ping", Dirent.Type.UNKNOWN),
              new Dirent("pong", Dirent.Type.UNKNOWN),
              new Dirent("up", Dirent.Type.DIRECTORY),
              new Dirent("lib", Dirent.Type.DIRECTORY));
      // A cycle through a directory resolves for as long as the native file system resolves it.
      assertThat(overlay.getPath(repoDir.getRelative("up/up/up/lib/libfoo.so")).isFile()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void replaceSymlink_throughOverlay_laterReadsSeeNewTarget() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = overlayWithInMemoryDep(nativeFs, new ArrayList<>());
    try {
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      nativeFs.getPath(repoDir.getChild("dir")).createDirectoryAndParents();
      FileSystemUtils.writeContent(nativeFs.getPath(repoDir.getRelative("dir/other")), UTF_8, "");
      var link = overlay.getPath(repoDir.getChild("link"));
      link.createSymbolicLink(DEP_LIB);
      // Resolves the directory that the symlink points to, which is then cached.
      assertThat(link.getRelative("libfoo.so").isFile()).isTrue();

      link.delete();
      link.createSymbolicLink(PathFragment.create("dir"));
      assertThat(link.getRelative("libfoo.so").exists()).isFalse();
      assertThat(link.getRelative("other").isFile()).isTrue();
      assertThat(link.getDirectoryEntries().stream().map(Path::getBaseName))
          .containsExactly("other");

      // A rename over the symlink is seen as well.
      var newLink = overlay.getPath(repoDir.getChild("new_link"));
      newLink.createSymbolicLink(DEP_LIB);
      newLink.renameTo(link);
      assertThat(link.getRelative("libfoo.so").isFile()).isTrue();

      // So is a deletion of the whole repo.
      overlay.getPath(repoDir).deleteTree();
      assertThat(link.getRelative("libfoo.so").exists()).isFalse();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void replaceSymlink_byOtherProcess_seenAfterNotification() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = overlayWithInMemoryDep(nativeFs, new ArrayList<>());
    try {
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      nativeFs.getPath(repoDir.getChild("dir")).createDirectoryAndParents();
      nativeFs.getPath(repoDir.getChild("link")).createSymbolicLink(DEP_LIB);
      var libfoo = overlay.getPath(repoDir.getRelative("link/libfoo.so"));
      assertThat(libfoo.isFile()).isTrue();

      // A command that a repo rule executes replaces the symlink, which this file system doesn't
      // see, so the directory that it resolved before is still used. This shows that the cache
      // would serve stale contents without the notification.
      nativeFs.getPath(repoDir.getChild("link")).delete();
      nativeFs.getPath(repoDir.getChild("link")).createSymbolicLink(PathFragment.create("dir"));
      assertThat(libfoo.isFile()).isTrue();

      // A change in another repo doesn't invalidate it.
      overlay.notifyModifiedByOtherProcess(EXTERNAL_ROOT.getChild("other"));
      assertThat(libfoo.isFile()).isTrue();

      overlay.notifyModifiedByOtherProcess(repoDir);
      assertThat(libfoo.exists()).isFalse();
      assertThat(overlay.getPath(repoDir.getRelative("link")).getDirectoryEntries()).isEmpty();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void read_nativeRepoWithoutSymlinks_noMoreSyscallsThanNative() throws Exception {
    var calls = new AtomicInteger();
    var nativeFs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public FileStatus stat(PathFragment path, boolean followSymlinks) throws IOException {
            calls.incrementAndGet();
            return super.stat(path, followSymlinks);
          }

          @Override
          public FileStatus statIfFound(PathFragment path, boolean followSymlinks)
              throws IOException {
            calls.incrementAndGet();
            return super.statIfFound(path, followSymlinks);
          }

          @Override
          public PathFragment readSymbolicLink(PathFragment path) throws IOException {
            calls.incrementAndGet();
            return super.readSymbolicLink(path);
          }

          @Override
          public PathFragment resolveOneLink(PathFragment path) throws IOException {
            calls.incrementAndGet();
            return super.resolveOneLink(path);
          }

          @Override
          public Collection<Dirent> readdir(PathFragment path, boolean followSymlinks)
              throws IOException {
            calls.incrementAndGet();
            return super.readdir(path, followSymlinks);
          }

          @Override
          public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
            calls.incrementAndGet();
            return super.getDirectoryEntries(path);
          }
        };
    var overlay = overlayWithInMemoryDep(nativeFs, new ArrayList<>());
    try {
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      var pkg = repoDir.getRelative("a/b/pkg");
      nativeFs.getPath(pkg).createDirectoryAndParents();
      FileSystemUtils.writeContent(nativeFs.getPath(pkg.getChild("BUILD")), UTF_8, "");
      var build = pkg.getChild("BUILD");
      var missing = pkg.getChild("BUILD.bazel");
      // Resolves the directories once, which costs one lstat each.
      assertThat(overlay.isFile(build, /* followSymlinks= */ true)).isTrue();
      // Changes of other repos don't invalidate the resolved directories.
      var otherLink = overlay.getPath(EXTERNAL_ROOT.getRelative("other/link"));
      otherLink.getParentDirectory().createDirectoryAndParents();
      otherLink.createSymbolicLink(DEP_LIB);
      overlay.notifyModifiedByOtherProcess(EXTERNAL_ROOT.getChild("other"));

      ImmutableList<ThrowingFunction> reads =
          ImmutableList.of(
              fs -> fs.stat(build, true),
              fs -> fs.statIfFound(build, true),
              fs -> fs.statIfFound(missing, true),
              fs -> fs.stat(build, false),
              fs -> fs.exists(build),
              fs -> fs.exists(missing, true),
              fs -> fs.isFile(build, true),
              fs -> fs.isDirectory(pkg, true),
              fs -> fs.isSymbolicLink(build),
              fs -> fs.getFileSize(build, true),
              fs -> fs.getLastModifiedTimeNanos(build, true),
              fs -> fs.readdir(pkg, true),
              fs -> fs.readdir(pkg, false),
              fs -> fs.getDirectoryEntries(pkg));
      for (int i = 0; i < reads.size(); i++) {
        calls.set(0);
        var nativeResult = reads.get(i).apply(nativeFs);
        int nativeCalls = calls.getAndSet(0);
        var overlayResult = reads.get(i).apply(overlay);
        assertWithMessage("read %s", i).that(calls.get()).isEqualTo(nativeCalls);
        assertWithMessage("read %s", i)
            .that(String.valueOf(overlayResult))
            .isEqualTo(String.valueOf(nativeResult));
      }
    } finally {
      overlay.afterCommand();
    }
  }

  @FunctionalInterface
  private interface ThrowingFunction {
    Object apply(FileSystem fs) throws IOException;
  }

  @Test
  public void ensureSubtreeMaterialized_throughSymlinkIntoInMemoryRepo() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var prefetched = new ArrayList<PathFragment>();
    var overlay = overlayWithInMemoryDep(nativeFs, prefetched);
    try {
      var repoDir = EXTERNAL_ROOT.getChild("repo");
      nativeFs.getPath(repoDir).createDirectoryAndParents();
      nativeFs.getPath(repoDir.getChild("lib")).createSymbolicLink(PathFragment.create("../dep/lib"));

      overlay.ensureSubtreeMaterialized(repoDir.getChild("lib"));

      assertThat(prefetched)
          .containsExactly(DEP_LIB.getChild("libfoo.so"), DEP_LIB.getRelative("sub/libbar.so.1"));
      assertThat(nativeFs.getPath(DEP_LIB.getChild("sub")).isDirectory()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_nativeDirectoryWithSymlinksIntoInMemoryRepo()
      throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var prefetched = new ArrayList<PathFragment>();
    var overlay = overlayWithInMemoryDep(nativeFs, prefetched);
    try {
      // A native source directory, which holds symlinks into the repo held in memory deeper down,
      // directly and through a symlink to a directory of another native repo.
      var dir = EXTERNAL_ROOT.getRelative("repo/dir");
      nativeFs.getPath(dir.getRelative("nested/deeper")).createDirectoryAndParents();
      FileSystemUtils.writeContent(nativeFs.getPath(dir.getChild("file")), UTF_8, "");
      nativeFs
          .getPath(dir.getRelative("nested/deeper/sub"))
          .createSymbolicLink(DEP_LIB.getChild("sub"));
      nativeFs
          .getPath(dir.getRelative("nested/foo"))
          .createSymbolicLink(PathFragment.create("../../../dep/lib/libfoo.so"));
      nativeFs.getPath(dir.getRelative("nested/loop")).createSymbolicLink(PathFragment.create(".."));
      nativeFs
          .getPath(dir.getRelative("nested/dangling"))
          .createSymbolicLink(PathFragment.create("missing"));
      var otherDir = EXTERNAL_ROOT.getRelative("other/dir");
      nativeFs.getPath(otherDir).createDirectoryAndParents();
      nativeFs.getPath(otherDir.getChild("lib")).createSymbolicLink(DEP_LIB);
      nativeFs.getPath(dir.getChild("other")).createSymbolicLink(otherDir);

      overlay.ensureSubtreeMaterialized(dir);

      // The order of the walk depends on the order of the directory entries.
      assertThat(ImmutableSet.copyOf(prefetched))
          .containsExactly(DEP_LIB.getRelative("sub/libbar.so.1"), DEP_LIB.getChild("libfoo.so"));

      // A native directory without symlinks into a repo held in memory materializes nothing.
      prefetched.clear();
      nativeFs.getPath(EXTERNAL_ROOT.getRelative("plain/dir")).createDirectoryAndParents();
      overlay.ensureSubtreeMaterialized(EXTERNAL_ROOT.getRelative("plain/dir"));
      assertThat(prefetched).isEmpty();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void deleteTree_waitsForDownloadsOfMaterializationWithInterruptedRequester()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var reporter = new Reporter();
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        reporter,
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    var downloadStarted = new CountDownLatch(1);
    var downloadMayFinish = new CountDownLatch(1);
    try {
      var repo = RepositoryName.create("repo");
      var root =
          Directory.newBuilder()
              .addFiles(
                  FileNode.newBuilder()
                      .setName("file")
                      .setDigest(digestUtil.compute("contents".getBytes(UTF_8))));
      assertThat(overlay.injectRemoteRepo(repo, Tree.newBuilder().setRoot(root).build(), "marker", env))
          .isTrue();
      var repoDir = externalRoot.getChild(repo.getName());
      // A download that is moving the file into the repo when it is cancelled. Like with the real
      // prefetcher, cancellation only returns once the download no longer writes to the repo.
      var downloadLock = new ReentrantLock();
      var downloads = new ArrayList<FutureTask<Void>>();
      doAnswer(
              invocation -> {
                var prefetch = SettableFuture.<Void>create();
                var download =
                    new FutureTask<Void>(
                        () -> {
                          downloadLock.lock();
                          try {
                            downloadStarted.countDown();
                            downloadMayFinish.await();
                            nativeFs.getPath(repoDir).createDirectoryAndParents();
                            FileSystemUtils.writeContent(
                                nativeFs.getPath(repoDir.getChild("file")), UTF_8, "contents");
                            prefetch.set(null);
                          } finally {
                            downloadLock.unlock();
                          }
                          return null;
                        });
                prefetch.addListener(
                    () -> {
                      downloadLock.lock();
                      downloadLock.unlock();
                    },
                    directExecutor());
                downloads.add(download);
                new Thread(download).start();
                return prefetch;
              })
          .when(prefetcher)
          .prefetchFilesInterruptibly(isNull(), any(), any(), any(), any());

      // The only requester of the materialization is interrupted while the download is ongoing.
      var requester =
          new FutureTask<Void>(
              () -> {
                overlay.ensureMaterialized(repo, /* location= */ null, reporter);
                return null;
              });
      var requesterThread = new Thread(requester);
      requesterThread.start();
      downloadStarted.await();
      requesterThread.interrupt();
      var e = assertThrows(ExecutionException.class, requester::get);
      assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

      // The repo is deleted, e.g. to refetch it.
      var deletion =
          new FutureTask<Void>(
              () -> {
                overlay.deleteTree(repoDir);
                return null;
              });
      var deletionThread = new Thread(deletion);
      deletionThread.start();
      while (deletionThread.getState() != Thread.State.WAITING
          && deletionThread.getState() != Thread.State.TERMINATED) {
        Thread.onSpinWait();
      }
      downloadMayFinish.countDown();
      deletion.get();
      for (var download : downloads) {
        download.get();
      }

      assertThat(nativeFs.getPath(repoDir).exists()).isFalse();
      assertThat(overlay.getPath(repoDir).exists()).isFalse();
    } finally {
      downloadMayFinish.countDown();
      overlay.afterCommand();
    }
  }

  private interface IoCall<T> {
    T call() throws IOException;
  }

  /** Returns the call's result, or the class of the IOException it throws. */
  private static Object outcome(IoCall<?> call) {
    try {
      return call.call();
    } catch (IOException e) {
      return e.getClass();
    }
  }
}
