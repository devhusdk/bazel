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
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.collect.ImmutableList;
import com.google.common.eventbus.EventBus;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.ExtendedEventHandler.FetchProgress;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.CacheNotFoundException;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.vfs.DetailedIOException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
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
        new Reporter(new EventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1),
        "cache");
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
        new Reporter(new EventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1),
        "cache");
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
      assertThat(overlay.injectRemoteRepo(repo, Tree.newBuilder().setRoot(root).build(), "marker"))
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
        new Reporter(new EventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1),
        "cache");
    try {
      var repo = RepositoryName.create("repo");
      var root = Directory.newBuilder();
      for (var name : ImmutableList.of("downloaded", "missing", "modified")) {
        root.addFiles(
            FileNode.newBuilder()
                .setName(name)
                .setDigest(digestUtil.compute("contents".getBytes(UTF_8))));
      }
      assertThat(overlay.injectRemoteRepo(repo, Tree.newBuilder().setRoot(root).build(), "marker"))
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
    var reporter = new Reporter(new EventBus());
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
        Duration.ofMinutes(1),
        "cache");
    try {
      var repo = RepositoryName.create("repo");
      assertThat(overlay.injectRemoteRepo(repo, Tree.getDefaultInstance(), "marker")).isTrue();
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
  public void ensureMaterialized_showsRequesterInProgressBar() throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
    var events = new StoredEventHandler();
    var reporter = new Reporter(new EventBus(), events);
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
        Duration.ofMinutes(1),
        "cache");
    try {
      var repo = RepositoryName.create("repo");
      assertThat(overlay.injectRemoteRepo(repo, Tree.getDefaultInstance(), "marker")).isTrue();
      var otherRepo = RepositoryName.create("other_repo");
      assertThat(overlay.injectRemoteRepo(otherRepo, Tree.getDefaultInstance(), "other_marker"))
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
  public void ensureSubtreeMaterialized_lostFileBehindSymlinkToOtherRepo_evictsTheOwningRepo()
      throws Exception {
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    var externalRoot = PathFragment.create("/output/external");
    var overlay = new RemoteExternalOverlayFileSystem(externalRoot, nativeFs);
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
    try {
      var lostDigest = digestUtil.compute("data".getBytes(UTF_8));
      var dir =
          Directory.newBuilder()
              .addFiles(FileNode.newBuilder().setName("data.txt").setDigest(lostDigest))
              .build();
      var otherTree =
          Tree.newBuilder()
              .setRoot(
                  Directory.newBuilder()
                      .addDirectories(
                          DirectoryNode.newBuilder()
                              .setName("dir")
                              .setDigest(digestUtil.compute(dir))))
              .addChildren(dir)
              .build();
      assertThat(overlay.injectRemoteRepo(RepositoryName.create("other"), otherTree, "marker"))
          .isTrue();
      assertThat(
              overlay.injectRemoteRepo(
                  RepositoryName.create("repo"), Tree.getDefaultInstance(), "marker"))
          .isTrue();
      overlay
          .getPath(externalRoot.getRelative("repo/link"))
          .createSymbolicLink(PathFragment.create("../other/dir"));
      when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
          .thenAnswer(
              invocation -> {
                Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
                var failure = new BulkTransferException();
                for (ActionInput input : inputs) {
                  failure.add(new CacheNotFoundException(lostDigest, input.getExecPath()));
                }
                return immediateFailedFuture(failure);
              });

      var e =
          assertThrows(
              DetailedIOException.class,
              () -> overlay.ensureSubtreeMaterialized(externalRoot.getRelative("repo/link")));

      assertThat(e.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
          .isEqualTo(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED);
      assertThat(overlay.hasLostFiles("other")).isTrue();
      assertThat(overlay.hasLostFiles("repo")).isFalse();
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
      assertThat(overlay.injectRemoteRepo(repo, Tree.newBuilder().setRoot(root).build(), "marker"))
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
}
