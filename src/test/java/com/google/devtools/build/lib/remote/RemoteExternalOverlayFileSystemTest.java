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
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.SymlinkNode;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.collect.ImmutableList;
import com.google.common.hash.HashCode;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.FileStatusWithMetadata;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.ExtendedEventHandler.FetchProgress;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.FileSystemSnapshot;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SkyFunction;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RemoteExternalOverlayFileSystemTest {
  private static final PathFragment EXTERNAL_ROOT = PathFragment.create("/output/external");
  private static final RepositoryName REPO = RepositoryName.createUnvalidated("repo");
  private static final PathFragment REPO_DIR = EXTERNAL_ROOT.getChild("repo");
  private static final PathFragment FILE_IN_USE = REPO_DIR.getChild("java.dll");

  private final SkyFunction.Environment env = mock(SkyFunction.Environment.class);

  private static final PathFragment EXTERNAL_DIR = PathFragment.create("/output/external");
  private static final RepositoryName SOURCE_REPO = RepositoryName.createUnvalidated("source_repo");
  private static final PathFragment SOURCE_REPO_DIR = EXTERNAL_DIR.getChild("source_repo");
  private static final PathFragment SOURCE_DIR = SOURCE_REPO_DIR.getChild("dir");
  private static final PathFragment FILE_IN_SOURCE_DIR = SOURCE_DIR.getChild("file");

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
        file.setLastModifiedTimeNanos(123000L);
        root.addFiles(FileNode.newBuilder().setName(name).setDigest(digest));
      }
      overlay.injectUploadedRepo(repo, repoDir, Tree.newBuilder().setRoot(root).build(), "marker");

      // The cache is empty: both Starlark and ordinary reads must use the existing local files.
      for (var name : ImmutableList.of("defs.bzl", "data")) {
        var path = repoDir.getChild(name);
        assertThat(overlay.getPath(path).getFastDigest())
            .isEqualTo(DigestUtil.toBinaryDigest(digest));
        assertThat(FileSystemUtils.readContent(overlay.getPath(path), UTF_8)).isEqualTo("contents");
        assertThat(nativeFs.getPath(path).getLastModifiedTimeNanos()).isEqualTo(123000L);
      }

      var invalid =
          Tree.newBuilder()
              .setRoot(
                  Directory.newBuilder()
                      .addFiles(FileNode.newBuilder().setName("data").setDigest(digest))
                      .addFiles(FileNode.newBuilder().setName("../escape").setDigest(digest)))
              .build();
      assertThrows(
          IOException.class, () -> overlay.injectUploadedRepo(repo, repoDir, invalid, "marker"));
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
      var tree = Tree.newBuilder().setRoot(root).build();
      assertThat(
              overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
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
      var tree = Tree.newBuilder().setRoot(root).build();
      assertThat(
              overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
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
      assertThat(
              overlay.injectRemoteRepo(
                  repo,
                  digestUtil.compute(Tree.getDefaultInstance()),
                  Tree.getDefaultInstance(),
                  "marker",
                  env))
          .isTrue();
      var delayedRepo = mock(RepositoryName.class);
      when(delayedRepo.getMarkerFileName()).thenReturn(repo.getMarkerFileName());
      var calls = new AtomicInteger();
      when(delayedRepo.getName())
          .thenAnswer(unused -> {
            // Finish another caller after the presence check but before task submission.
            if (calls.incrementAndGet() == 2) {
              overlay.ensureMaterialized(repo, /* requester= */ null);
            }
            return repo.getName();
          });

      overlay.ensureMaterialized(delayedRepo, /* requester= */ null);

      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(externalRoot.getChild(repo.getMarkerFileName())), UTF_8))
          .isEqualTo("marker");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectUploadedRepo_fromOtherDirectory_servedFromDisk() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        mock(AbstractActionInputPrefetcher.class),
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      // The repo has been moved into the local repo contents cache and uploaded from there.
      var repo = RepositoryName.create("repo");
      var cachedRepoDir = PathFragment.create("/cache/hash/uuid");
      nativeFs.getPath(cachedRepoDir).createDirectoryAndParents();
      FileSystemUtils.writeContent(nativeFs.getPath(cachedRepoDir.getChild("data")), UTF_8, "x");
      var repoDir = externalRoot.getChild(repo.getName());
      nativeFs.getPath(repoDir).getParentDirectory().createDirectoryAndParents();
      nativeFs.getPath(repoDir).createSymbolicLink(cachedRepoDir);
      var tree =
          Tree.newBuilder()
              .setRoot(
                  Directory.newBuilder()
                      .addFiles(
                          FileNode.newBuilder()
                              .setName("data")
                              .setDigest(digestUtil.compute("x".getBytes(UTF_8)))))
              .build();

      overlay.injectUploadedRepo(repo, cachedRepoDir, tree, "marker");

      // The repo directory remains a symlink into the cache, served from the native file system.
      assertThat(overlay.getPath(repoDir).isSymbolicLink()).isTrue();
      assertThat(overlay.getPath(repoDir.getChild("data")).getFastDigest()).isNull();
      assertThat(FileSystemUtils.readContent(overlay.getPath(repoDir.getChild("data")), UTF_8))
          .isEqualTo("x");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureMaterialized_showsRequesterInProgressBar() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var events = new StoredEventHandler();
    var reporter = new Reporter(events);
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
    try {
      var repo = RepositoryName.create("repo");
      assertThat(
              overlay.injectRemoteRepo(
                  repo,
                  digestUtil.compute(Tree.getDefaultInstance()),
                  Tree.getDefaultInstance(),
                  "marker",
                  env))
          .isTrue();
      var otherRepo = RepositoryName.create("other_repo");
      assertThat(
              overlay.injectRemoteRepo(
                  otherRepo,
                  digestUtil.compute(Tree.getDefaultInstance()),
                  Tree.getDefaultInstance(),
                  "other_marker",
                  env))
          .isTrue();

      overlay.ensureMaterialized(repo, "repository @@requester");
      overlay.ensureMaterialized(otherRepo, /* requester= */ null);
      // An already materialized repo is not reported again.
      overlay.ensureMaterialized(repo, "repository @@requester");

      // Materialization is only shown in the progress bar while it is ongoing and doesn't emit any
      // events that would remain in the output.
      assertThat(events.getEvents()).isEmpty();
      assertThat(
              events.getPosts().stream()
                  .filter(FetchProgress.class::isInstance)
                  .map(FetchProgress.class::cast)
                  .map(p ->
                      "%s; %s; finished=%s"
                          .formatted(p.getResourceIdentifier(), p.getProgress(), p.isFinished()))
                  .toList())
          .containsExactly(
              "remote repo @@repo; materializing for repository @@requester; finished=false",
              "remote repo @@repo; materializing for repository @@requester; finished=true",
              "remote repo @@other_repo; materializing; finished=false",
              "remote repo @@other_repo; materializing; finished=true")
          .inOrder();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_onlyOncePerCommandAndInjection() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var cache = new InMemoryCombinedCache(digestUtil);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var reporter = new Reporter();
    var repo = RepositoryName.create("cached_repo");
    var file = externalRoot.getRelative("cached_repo/dir/file");
    var fileFetches = new AtomicInteger();
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
              for (var input : inputs) {
                if (input.getExecPath().equals(file)) {
                  fileFetches.incrementAndGet();
                }
              }
              return immediateVoidFuture();
            });
    var subDir =
        Directory.newBuilder()
            .addFiles(
                FileNode.newBuilder()
                    .setName("file")
                    .setDigest(digestUtil.compute("contents".getBytes(UTF_8))))
            .build();
    var rootDir =
        Directory.newBuilder()
            .addDirectories(
                DirectoryNode.newBuilder().setName("dir").setDigest(digestUtil.compute(subDir)))
            .build();
    var tree = Tree.newBuilder().setRoot(rootDir).addChildren(subDir).build();

    overlay.beforeCommand(
        cache,
        prefetcher,
        reporter,
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      assertThat(
              overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      // Further actions consuming the source directory don't have to materialize it again.
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      assertThat(fileFetches.get()).isEqualTo(1);

      // Injecting the same contents again keeps the downloaded files, but they have to be checked
      // again before they are used.
      assertThat(
              overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      assertThat(fileFetches.get()).isEqualTo(2);
    } finally {
      overlay.afterCommand();
    }

    overlay.beforeCommand(
        cache,
        prefetcher,
        reporter,
        "build-request",
        "command2",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      // The materialized files may have been modified in between commands.
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      assertThat(fileFetches.get()).isEqualTo(3);
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_waitsForSubtreeMaterialization()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var cache = new InMemoryCombinedCache(digestUtil);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var repo = RepositoryName.create("cached_repo");
    var file = externalRoot.getRelative("cached_repo/dir/file");
    var contentsByHash = new ConcurrentHashMap<String, String>();
    var oldTree = treeWithDirectory(digestUtil, "old", contentsByHash);
    var newTree = treeWithDirectory(digestUtil, "new", contentsByHash);
    var fileFetches = new AtomicInteger();
    var firstFetchStarted = new CountDownLatch(1);
    var finishFirstFetch = new CountDownLatch(1);
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
              AbstractActionInputPrefetcher.MetadataSupplier metadataSupplier =
                  invocation.getArgument(2);
              for (var input : inputs) {
                if (!input.getExecPath().equals(file)) {
                  continue;
                }
                // Download the contents that are current when the download starts.
                var hash = HashCode.fromBytes(metadataSupplier.getMetadata(input).getDigest());
                String contents = contentsByHash.get(hash.toString());
                if (fileFetches.incrementAndGet() == 1) {
                  firstFetchStarted.countDown();
                  finishFirstFetch.await();
                }
                var path = nativeFs.getPath(file);
                path.getParentDirectory().createDirectoryAndParents();
                FileSystemUtils.writeContent(path, UTF_8, contents);
              }
              return immediateVoidFuture();
            });
    overlay.beforeCommand(
        cache,
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    try {
      assertThat(
              overlay.injectRemoteRepo(
                  repo, digestUtil.compute(oldTree), oldTree, "marker", env))
          .isTrue();
      var materialization =
          new FutureTask<Void>(
              () -> {
                overlay.ensureSubtreeMaterialized(file.getParentDirectory());
                return null;
              });
      new Thread(materialization).start();
      firstFetchStarted.await();

      // The repo is replaced while the old contents are being downloaded.
      var injection =
          new FutureTask<Boolean>(
              () ->
                  overlay.injectRemoteRepo(
                      repo, digestUtil.compute(newTree), newTree, "marker", env));
      var injectionThread = new Thread(injection);
      injectionThread.start();
      awaitWaitingOrTerminated(injectionThread);
      finishFirstFetch.countDown();
      materialization.get();
      assertThat(injection.get()).isTrue();

      // The old contents have been deleted rather than written after the deletion.
      assertThat(nativeFs.getPath(file).exists()).isFalse();
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      assertThat(FileSystemUtils.readContent(nativeFs.getPath(file), UTF_8)).isEqualTo("new");
      assertThat(fileFetches.get()).isEqualTo(2);
      // The new contents are recorded as materialized.
      overlay.ensureSubtreeMaterialized(file.getParentDirectory());
      assertThat(fileFetches.get()).isEqualTo(2);
    } finally {
      finishFirstFetch.countDown();
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_concurrentCallers_materializedOnce() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_DIR, nativeFs);
    var download = SettableFuture.<Void>create();
    var downloads = new LinkedBlockingQueue<PathFragment>();
    startCommand(overlay, digestUtil, nativeFs, downloads, () -> download);
    try {
      var tree = treeWithDirectory(digestUtil, "contents", new ConcurrentHashMap<>());
      assertThat(
              overlay.injectRemoteRepo(
                  SOURCE_REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      Callable<Void> action =
          () -> {
            overlay.ensureSubtreeMaterialized(SOURCE_DIR);
            return null;
          };
      var firstAction = new FutureTask<>(action);
      new Thread(firstAction).start();
      assertThat(downloads.take()).isEqualTo(FILE_IN_SOURCE_DIR);
      var secondAction = new FutureTask<>(action);
      var secondThread = new Thread(secondAction);
      secondThread.start();
      awaitWaitingOrTerminated(secondThread);
      // The second action must not run before the directory is complete.
      assertThat(secondAction.isDone()).isFalse();
      download.set(null);
      firstAction.get();
      secondAction.get();

      assertThat(downloads).isEmpty();
    } finally {
      download.set(null);
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_sameContentsAtOtherPaths_materializedSeparately()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_DIR, nativeFs);
    var download = SettableFuture.<Void>create();
    var downloads = new LinkedBlockingQueue<PathFragment>();
    startCommand(overlay, digestUtil, nativeFs, downloads, () -> download);
    try {
      // The metadata of a source directory may equal that of its only subdirectory or of a copy.
      var contents = treeWithDirectory(digestUtil, "contents", new ConcurrentHashMap<>());
      var parent = contents.getRoot();
      var parentDigest = digestUtil.compute(parent);
      var root =
          Directory.newBuilder()
              .addDirectories(DirectoryNode.newBuilder().setName("copy").setDigest(parentDigest))
              .addDirectories(DirectoryNode.newBuilder().setName("parent").setDigest(parentDigest))
              .build();
      var tree = contents.toBuilder().setRoot(root).addChildren(parent).build();
      assertThat(
              overlay.injectRemoteRepo(
                  SOURCE_REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      var parentDir = SOURCE_REPO_DIR.getChild("parent");
      var file = parentDir.getRelative("dir/file");
      var actions = new ArrayList<FutureTask<Void>>();
      // While the subdirectory is being materialized, its parent doesn't take its result.
      for (var sourceDir : ImmutableList.of(parentDir.getChild("dir"), parentDir)) {
        var action =
            new FutureTask<Void>(
                () -> {
                  overlay.ensureSubtreeMaterialized(sourceDir);
                  return null;
                });
        new Thread(action).start();
        actions.add(action);
        assertThat(downloads.poll(1, MINUTES)).isEqualTo(file);
      }
      download.set(null);
      for (var action : actions) {
        action.get();
      }
      assertThat(nativeFs.getPath(file).exists()).isTrue();

      var copyDir = SOURCE_REPO_DIR.getChild("copy");
      overlay.ensureSubtreeMaterialized(copyDir);
      assertThat(nativeFs.getPath(copyDir.getRelative("dir/file")).exists()).isTrue();
    } finally {
      download.set(null);
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_oneCallerInterrupted_finishedForTheOther()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_DIR, nativeFs);
    var download = SettableFuture.<Void>create();
    var downloads = new LinkedBlockingQueue<PathFragment>();
    startCommand(overlay, digestUtil, nativeFs, downloads, () -> download);
    try {
      var tree = treeWithDirectory(digestUtil, "contents", new ConcurrentHashMap<>());
      assertThat(
              overlay.injectRemoteRepo(
                  SOURCE_REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      Callable<Void> action =
          () -> {
            overlay.ensureSubtreeMaterialized(SOURCE_DIR);
            return null;
          };
      var firstAction = new FutureTask<>(action);
      var firstThread = new Thread(firstAction);
      firstThread.start();
      assertThat(downloads.take()).isEqualTo(FILE_IN_SOURCE_DIR);
      var secondAction = new FutureTask<>(action);
      var secondThread = new Thread(secondAction);
      secondThread.start();
      awaitWaitingOrTerminated(secondThread);

      firstThread.interrupt();
      var e = assertThrows(ExecutionException.class, firstAction::get);
      assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);
      assertThat(secondAction.isDone()).isFalse();
      download.set(null);
      secondAction.get();

      assertThat(nativeFs.getPath(FILE_IN_SOURCE_DIR).exists()).isTrue();
      // The second action didn't have to start over.
      assertThat(downloads).isEmpty();
    } finally {
      download.set(null);
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_failed_startsOver() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_DIR, nativeFs);
    var download =
        new AtomicReference<ListenableFuture<Void>>(
            Futures.immediateFailedFuture(new IOException("full")));
    var downloads = new LinkedBlockingQueue<PathFragment>();
    startCommand(overlay, digestUtil, nativeFs, downloads, download::get);
    try {
      var tree = treeWithDirectory(digestUtil, "contents", new ConcurrentHashMap<>());
      assertThat(
              overlay.injectRemoteRepo(
                  SOURCE_REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      var e =
          assertThrows(IOException.class, () -> overlay.ensureSubtreeMaterialized(SOURCE_DIR));
      assertThat(e).hasMessageThat().isEqualTo("full");

      download.set(SettableFuture.create());
      Thread.currentThread().interrupt();
      assertThrows(
          InterruptedException.class, () -> overlay.ensureSubtreeMaterialized(SOURCE_DIR));

      downloads.clear();
      download.set(immediateVoidFuture());
      overlay.ensureSubtreeMaterialized(SOURCE_DIR);
      assertThat(downloads).contains(FILE_IN_SOURCE_DIR);
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void ensureSubtreeMaterialized_fileDeletedAfterCommand_restored() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_DIR, nativeFs);
    var file = nativeFs.getPath(FILE_IN_SOURCE_DIR);
    var downloads = new LinkedBlockingQueue<PathFragment>();
    startCommand(overlay, digestUtil, nativeFs, downloads, Futures::immediateVoidFuture);
    try {
      var tree = treeWithDirectory(digestUtil, "contents", new ConcurrentHashMap<>());
      assertThat(
              overlay.injectRemoteRepo(
                  SOURCE_REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      overlay.ensureSubtreeMaterialized(SOURCE_DIR);
      assertThat(file.exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }

    assertThat(file.delete()).isTrue();

    startCommand(overlay, digestUtil, nativeFs, downloads, Futures::immediateVoidFuture);
    try {
      overlay.ensureSubtreeMaterialized(SOURCE_DIR);
      assertThat(file.exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  /**
   * Starts a command whose downloads are added to the given queue and take effect once the future
   * given for them is done.
   */
  private static void startCommand(
      RemoteExternalOverlayFileSystem overlay,
      DigestUtil digestUtil,
      InMemoryFileSystem nativeFs,
      BlockingQueue<PathFragment> downloads,
      Supplier<ListenableFuture<Void>> download)
      throws Exception {
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
              var transfers = new ArrayList<ListenableFuture<Void>>();
              for (var input : inputs) {
                transfers.add(
                    Futures.transformAsync(
                        download.get(),
                        unused -> {
                          FileSystemUtils.writeContent(
                              nativeFs.getPath(input.getExecPath()), UTF_8, "contents");
                          return immediateVoidFuture();
                        },
                        directExecutor()));
                downloads.add(input.getExecPath());
              }
              return Futures.whenAllSucceed(transfers).call(() -> null, directExecutor());
            });
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
  }

  private static void awaitWaitingOrTerminated(Thread thread) {
    while (thread.getState() != Thread.State.WAITING
        && thread.getState() != Thread.State.TERMINATED) {
      Thread.onSpinWait();
    }
  }

  private static Tree treeWithDirectory(
      DigestUtil digestUtil, String contents, Map<String, String> contentsByHash) {
    var digest = digestUtil.compute(contents.getBytes(UTF_8));
    contentsByHash.put(digest.getHash(), contents);
    var subDir =
        Directory.newBuilder()
            .addFiles(FileNode.newBuilder().setName("file").setDigest(digest))
            .build();
    var rootDir =
        Directory.newBuilder()
            .addDirectories(
                DirectoryNode.newBuilder().setName("dir").setDigest(digestUtil.compute(subDir)))
            .build();
    return Tree.newBuilder().setRoot(rootDir).addChildren(subDir).build();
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
      assertThat(
              overlay.injectRemoteRepo(
                  cachedRepo, digestUtil.compute(tree), tree, "cached_marker", env))
          .isTrue();

      var unrelatedCachedRepo = RepositoryName.create("unrelated_cached_repo");
      assertThat(
              overlay.injectRemoteRepo(
                  unrelatedCachedRepo, digestUtil.compute(tree), tree, "unrelated_marker", env))
          .isTrue();

      // Non-existent repo directory is ignored.
      overlay.ensureMaterialized(RepositoryName.create("nonexistent_repo"), /* requester= */ null);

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

      overlay.ensureMaterialized(nativeRepo, /* requester= */ null);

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
      overlay.ensureMaterialized(cachedRepo, /* requester= */ null);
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
      overlay.ensureMaterialized(nativeRepo2, /* requester= */ null);
      assertThat(
              FileSystemUtils.readContent(
                  nativeFs.getPath(externalRoot.getChild(unrelatedCachedRepo.getMarkerFileName())),
                  UTF_8))
          .isEqualTo("unrelated_marker");
      overlay.ensureMaterialized(nativeRepo2, /* requester= */ null);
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
              overlay.injectRemoteRepo(
                  RepositoryName.create("trailing_dots"),
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  env))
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
            assertThrows(
                IOException.class,
                () -> overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "", env));
        assertThat(error).hasMessageThat().contains("invalid remote repo tree node name: " + name);
      } else {
        assertThat(
                overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
            .isTrue();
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
              assertThrows(
                  IOException.class,
                  () -> overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "", env));
          assertThat(error)
              .hasMessageThat()
              .contains("invalid remote repo tree node name: " + name);
        }
      }
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsInNextCommand_keepsDownloadedFilesInUse()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new FileInUseFileSystem();
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "java.dll", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "java.dll");

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(FileSystemUtils.readContent(nativeFs.getPath(FILE_IN_USE), UTF_8))
          .isEqualTo("contents");
      assertThat(overlay.getPath(FILE_IN_USE).getFastDigest())
          .isEqualTo(DigestUtil.toBinaryDigest(digestUtil.compute("contents".getBytes(UTF_8))));
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_afterInterruptedPrefetch_keepsDownloadedFilesInUse()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new FileInUseFileSystem();
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "java.dll", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "java.dll");

    startCommand(overlay, digestUtil, SettableFuture.create());
    try {
      Thread.currentThread().interrupt();
      assertThrows(
          InterruptedException.class,
          () -> overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env));
    } finally {
      overlay.afterCommand();
    }

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(FILE_IN_USE).exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_afterFailedPrefetchAndFetch_keepsDownloadedFilesInUse()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new FileInUseFileSystem();
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "java.dll", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "java.dll");

    startCommand(overlay, digestUtil, immediateFailedFuture(new IOException("unavailable")));
    try {
      assertThrows(
          IOException.class,
          () -> overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env));
      // The repo is fetched instead, which starts with deleting its directory.
      assertThrows(IOException.class, () -> overlay.deleteTree(REPO_DIR));
    } finally {
      overlay.afterCommand();
    }

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(FILE_IN_USE).exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_afterCommandWithoutCache_keepsDownloadedFilesInUse()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new FileInUseFileSystem();
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "java.dll", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "java.dll");

    overlay.notifyNoCacheAvailable(mock(MemoizingEvaluator.class));

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(FILE_IN_USE).exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsInNextCommand_deletesAddedFiles() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var file = FileNode.newBuilder().setDigest(digestUtil.compute("contents".getBytes(UTF_8)));
    var lib =
        Directory.newBuilder()
            .addFiles(file.setName("a.py"))
            .addFiles(file.setName("b.py"))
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
            .build();
    var libDir = nativeFs.getPath(REPO_DIR.getChild("lib"));
    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      // An action downloads one file of the repo and adds others next to it.
      libDir.getChild("__pycache__").createDirectoryAndParents();
      FileSystemUtils.writeContent(libDir.getChild("a.py"), UTF_8, "contents");
      FileSystemUtils.writeContent(libDir.getRelative("__pycache__/a.pyc"), UTF_8, "added");
      // The repo has a file with this name.
      libDir.getChild("b.py").createDirectory();
    } finally {
      overlay.afterCommand();
    }

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(libDir.getDirectoryEntries()).containsExactly(libDir.getChild("a.py"));
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsInNextCommand_keepsAddedFileInUse() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new FileInUseFileSystem();
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "data", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "data");
    FileSystemUtils.writeContent(nativeFs.getPath(FILE_IN_USE), UTF_8, "added");

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(REPO_DIR.getChild("data")).exists()).isTrue();
      assertThat(overlay.getPath(FILE_IN_USE).exists()).isFalse();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_otherContentsInNextCommand_deletesDownloadedFiles()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    injectAndDownload(
        overlay, nativeFs, digestUtil, treeWithFile(digestUtil, "old", "contents"), "old");

    startCommand(overlay, digestUtil);
    try {
      var tree = treeWithFile(digestUtil, "new", "contents");
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "new_marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(REPO_DIR.getChild("old")).exists()).isFalse();
      assertThat(overlay.getPath(REPO_DIR.getChild("old")).exists()).isFalse();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsAfterFetch_deletesFetchedFiles() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "data", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "data");

    overlay.notifyNoCacheAvailable(mock(MemoizingEvaluator.class));
    overlay.deleteTree(REPO_DIR);
    var fetchedFile = nativeFs.getPath(REPO_DIR.getChild("fetched"));
    fetchedFile.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(fetchedFile, UTF_8, "contents");

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(fetchedFile.exists()).isFalse();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsAfterMaterialization_deletesAddedFiles()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "data", "contents");
    var addedFile = nativeFs.getPath(REPO_DIR.getChild("added"));
    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      overlay.ensureMaterialized(REPO, /* requester= */ null);
      FileSystemUtils.writeContent(addedFile, UTF_8, "contents");
    } finally {
      overlay.afterCommand();
    }

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(addedFile.exists()).isFalse();
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_sameContentsAfterReplacementWithSymlink_deletesSymlink()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var tree = treeWithFile(digestUtil, "data", "contents");
    injectAndDownload(overlay, nativeFs, digestUtil, tree, "data");

    // Vendoring replaces the directory on the host file system.
    overlay.notifyNoCacheAvailable(mock(MemoizingEvaluator.class));
    var vendoredDir = nativeFs.getPath("/vendor/repo");
    vendoredDir.getParentDirectory().createDirectoryAndParents();
    nativeFs.getPath(REPO_DIR).renameTo(vendoredDir);
    nativeFs.getPath(REPO_DIR).createSymbolicLink(vendoredDir);

    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();

      assertThat(nativeFs.getPath(REPO_DIR).isSymbolicLink()).isFalse();
      assertThat(vendoredDir.getChild("data").exists()).isTrue();
    } finally {
      overlay.afterCommand();
    }
  }

  /** Like Windows, refuses to delete a file that a process has loaded. */
  private static final class FileInUseFileSystem extends InMemoryFileSystem {
    FileInUseFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public boolean delete(PathFragment path) throws IOException {
      if (path.equals(FILE_IN_USE)) {
        throw new IOException(path + " (Permission denied)");
      }
      return super.delete(path);
    }
  }

  /**
   * Runs a command that serves the repo from memory and downloads only the given file, e.g. as the
   * input of an action.
   */
  private void injectAndDownload(
      RemoteExternalOverlayFileSystem overlay,
      InMemoryFileSystem nativeFs,
      DigestUtil digestUtil,
      Tree tree,
      String file)
      throws Exception {
    startCommand(overlay, digestUtil);
    try {
      assertThat(
              overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env))
          .isTrue();
      FileSystemUtils.writeContent(nativeFs.getPath(REPO_DIR.getChild(file)), UTF_8, "contents");
    } finally {
      overlay.afterCommand();
    }
  }

  private static Tree treeWithFile(DigestUtil digestUtil, String name, String contents) {
    return Tree.newBuilder()
        .setRoot(
            Directory.newBuilder()
                .addFiles(
                    FileNode.newBuilder()
                        .setName(name)
                        .setDigest(digestUtil.compute(contents.getBytes(UTF_8)))))
        .build();
  }

  @Test
  public void injectRemoteRepo_sameDirectoryDigestHasIndependentMetadata() throws Exception {
    var digests = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var directory =
        Directory.newBuilder()
            .addFiles(
                FileNode.newBuilder()
                    .setName("script")
                    .setIsExecutable(true)
                    .setDigest(digests.compute("script".getBytes(UTF_8))))
            .build();
    var child = DirectoryNode.newBuilder().setDigest(digests.compute(directory));
    var tree =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addDirectories(child.setName("a"))
                    .addDirectories(child.setName("b")))
            .addChildren(directory)
            .build();

    var overlay = newOverlay(digests);
    try {
      assertThat(overlay.injectRemoteRepo(REPO, digests.compute(tree), tree, "marker", env))
          .isTrue();
      var repo = overlay.getPath("/output/external/repo");
      var a = repo.getRelative("a/script");
      var lease = Instant.parse("2035-01-01T00:00:00Z");
      var metadataA = ((FileStatusWithMetadata) a.stat()).getMetadata();
      metadataA.setExpirationTime(lease);
      a.setExecutable(false);

      var b = repo.getRelative("b/script");
      assertThat(b.isExecutable()).isTrue();
      var metadataB = ((FileStatusWithMetadata) b.stat()).getMetadata();
      assertThat(metadataB.getExpirationTime()).isNotEqualTo(lease);
      assertThat(metadataB.getDigest()).isNotSameInstanceAs(metadataA.getDigest());
      assertThat(a.isExecutable()).isFalse();
      assertThat(metadataA.getExpirationTime()).isEqualTo(lease);
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void injectRemoteRepo_validatesLinkAtEachMountPoint() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var shared =
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("unused").setTarget("../../file"))
            .build();
    var deep =
        Directory.newBuilder()
            .addDirectories(
                DirectoryNode.newBuilder().setName("nested").setDigest(digestUtil.compute(shared)))
            .build();
    var root =
        Directory.newBuilder()
            .addDirectories(
                DirectoryNode.newBuilder().setName("deep").setDigest(digestUtil.compute(deep)))
            .addDirectories(
                DirectoryNode.newBuilder()
                    .setName("shallow")
                    .setDigest(digestUtil.compute(shared)));
    var tree = Tree.newBuilder().setRoot(root).addChildren(deep).addChildren(shared).build();
    var overlay = newOverlay(digestUtil);
    try {
      // deep/nested/unused resolves inside the repo. shallow/unused escapes.
      var error =
          assertThrows(
              IOException.class,
              () -> overlay.injectRemoteRepo(REPO, digestUtil.compute(tree), tree, "marker", env));
      assertThat(error)
          .hasMessageThat()
          .contains("symlink target /output/external/file is outside");
    } finally {
      overlay.afterCommand();
    }
  }

  @Test
  public void treeReader_internsOnlyMatchingSnapshots() throws Exception {
    var reader = new RemoteRepositoryTreeReader();
    var digests = mock(DigestUtil.class);
    var withLink =
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("link").setTarget("../../file"))
            .build();
    var empty = Directory.getDefaultInstance();
    var digest = Digest.getDefaultInstance();
    when(digests.compute(withLink)).thenReturn(digest);
    when(digests.compute(empty)).thenReturn(digest);
    var root =
        Directory.newBuilder()
            .addDirectories(DirectoryNode.newBuilder().setName("child").setDigest(digest))
            .build();
    var rootDigest = Digest.newBuilder().setHash("01").build();
    when(digests.compute(root)).thenReturn(rootDigest);
    var deep =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addDirectories(
                        DirectoryNode.newBuilder().setName("dir").setDigest(rootDigest)))
            .addChildren(root)
            .addChildren(withLink)
            .build();
    var shallow = Tree.newBuilder().setRoot(root).addChildren(empty).build();

    var a = readSnapshot(reader, digests, deep, "/a");
    var b = readSnapshot(reader, digests, deep, "/b");
    assertThat(a.children().get("dir")).isSameInstanceAs(b.children().get("dir"));

    // Reusing dir/child from the other Tree would put its ../../file link outside /c.
    var c = readSnapshot(reader, digests, shallow, "/c");
    assertThat(((FileSystemSnapshot.Directory) c.children().get("child")).children()).isEmpty();
  }

  private static FileSystemSnapshot.Directory readSnapshot(
      RemoteRepositoryTreeReader reader, DigestUtil digests, Tree tree, String path)
      throws IOException {
    return reader.read(digests, tree, PathFragment.create(path), ignored -> {}, ignored -> {});
  }

  private static RemoteExternalOverlayFileSystem newOverlay(DigestUtil digestUtil)
      throws Exception {
    return newOverlay(digestUtil, new InMemoryFileSystem(DigestHashFunction.SHA256));
  }

  private static RemoteExternalOverlayFileSystem newOverlay(
      DigestUtil digestUtil, InMemoryFileSystem nativeFs) throws Exception {
    var overlay =
        new RemoteExternalOverlayFileSystem(PathFragment.create("/output/external"), nativeFs);
    startCommand(overlay, digestUtil);
    return overlay;
  }

  private static void startCommand(RemoteExternalOverlayFileSystem overlay, DigestUtil digestUtil)
      throws Exception {
    startCommand(overlay, digestUtil, immediateVoidFuture());
  }

  private static void startCommand(
      RemoteExternalOverlayFileSystem overlay,
      DigestUtil digestUtil,
      ListenableFuture<Void> prefetch)
      throws Exception {
    var prefetcher = mock(AbstractActionInputPrefetcher.class);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(prefetch);
    overlay.beforeCommand(
        new InMemoryCombinedCache(digestUtil),
        prefetcher,
        new Reporter(),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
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
      var tree = Tree.newBuilder().setRoot(root).build();
      assertThat(
              overlay.injectRemoteRepo(repo, digestUtil.compute(tree), tree, "marker", env))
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
                overlay.ensureMaterialized(repo, /* requester= */ null);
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
      awaitWaitingOrTerminated(deletionThread);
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

  @Test
  public void deleteTree_deletesMarkerWrittenByMaterializationWithInterruptedRequester()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var repo = RepositoryName.create("repo");
    var externalRoot = PathFragment.create("/output/external");
    var repoDir = externalRoot.getChild(repo.getName());
    var marker = externalRoot.getChild(repo.getMarkerFileName());
    var markerWriteStarted = new CountDownLatch(1);
    var markerWriteMayFinish = new CountDownLatch(1);
    var nativeFs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public void renameTo(PathFragment sourcePath, PathFragment targetPath)
              throws IOException {
            if (targetPath.equals(marker)) {
              markerWriteStarted.countDown();
              // Like a real file operation, this isn't affected by an interrupt.
              Uninterruptibles.awaitUninterruptibly(markerWriteMayFinish);
            }
            super.renameTo(sourcePath, targetPath);
          }
        };
    var overlay = newOverlay(digestUtil, nativeFs);
    try {
      assertThat(
              overlay.injectRemoteRepo(
                  repo,
                  digestUtil.compute(Tree.getDefaultInstance()),
                  Tree.getDefaultInstance(),
                  "marker",
                  env))
          .isTrue();

      // The only requester of the materialization is interrupted while the marker is written.
      var requester =
          new FutureTask<Void>(
              () -> {
                overlay.ensureMaterialized(repo, /* requester= */ null);
                return null;
              });
      var requesterThread = new Thread(requester);
      requesterThread.start();
      markerWriteStarted.await();
      requesterThread.interrupt();
      var e = assertThrows(ExecutionException.class, requester::get);
      assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

      // The repo is refetched, which first deletes the marker and then the directory.
      var deletion =
          new FutureTask<Void>(
              () -> {
                var unused = overlay.getPath(marker).delete();
                overlay.deleteTree(repoDir);
                return null;
              });
      var deletionThread = new Thread(deletion);
      deletionThread.start();
      while (deletionThread.getState() != Thread.State.WAITING
          && deletionThread.getState() != Thread.State.TERMINATED) {
        Thread.onSpinWait();
      }
      markerWriteMayFinish.countDown();
      deletion.get();

      // If the fetch is killed from here on, the marker must not vouch for what it left behind.
      assertThat(nativeFs.getPath(repoDir).exists()).isFalse();
      assertThat(nativeFs.getPath(marker).exists()).isFalse();
    } finally {
      markerWriteMayFinish.countDown();
      overlay.afterCommand();
    }
  }
}
