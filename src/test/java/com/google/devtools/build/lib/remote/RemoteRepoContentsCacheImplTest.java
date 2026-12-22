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
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.Action;
import build.bazel.remote.execution.v2.ActionResult;
import build.bazel.remote.execution.v2.Digest;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.EventBusEventHandler;
import com.google.devtools.build.lib.events.EventKind;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.common.ActionKey;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SkyFunction;
import io.grpc.Status;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RemoteRepoContentsCacheImplTest {
  private static final PathFragment EXTERNAL_ROOT = PathFragment.create("/output/external");

  /** A remote cache that counts requests and, if a status is given, fails them with it. */
  private static final class FailingCacheClient extends InMemoryCacheClient {
    private final AtomicInteger requests = new AtomicInteger();
    @Nullable private volatile Status.Code failure;

    /** The upload of the action result that lists the inputs recorded by a repo. */
    private volatile ListenableFuture<Void> intermediateUpload = Futures.immediateVoidFuture();

    /** Uploads the action result with the contents of a repo. */
    private volatile Supplier<ListenableFuture<Void>> contentsUpload = Futures::immediateVoidFuture;

    /** Whether action results are rejected if a blob that they refer to isn't in the CAS yet. */
    private volatile boolean rejectDanglingActionResults;

    @Override
    public ListenableFuture<ActionResult> downloadActionResult(
        RemoteActionExecutionContext context,
        ActionKey actionKey,
        boolean inlineOutErr,
        Set<String> inlineOutputFiles) {
      requests.incrementAndGet();
      return failure != null
          ? fail()
          : super.downloadActionResult(context, actionKey, inlineOutErr, inlineOutputFiles);
    }

    @Override
    public ListenableFuture<Void> uploadBlobImpl(
        RemoteActionExecutionContext context, Digest digest, Blob blob) {
      requests.incrementAndGet();
      return failure != null ? fail() : super.uploadBlobImpl(context, digest, blob);
    }

    private <T> ListenableFuture<T> fail() {
      // GrpcCacheClient wraps the failed call's status in an IOException.
      return Futures.immediateFailedFuture(
          new IOException(Status.fromCode(failure).asRuntimeException()));
    }

    @Override
    public ListenableFuture<Void> uploadActionResult(
        RemoteActionExecutionContext context, ActionKey actionKey, ActionResult actionResult) {
      if (rejectDanglingActionResults) {
        try {
          var action = Action.parseFrom(readBlob(actionKey.digest()));
          readBlob(action.getCommandDigest());
          if (actionResult.hasStdoutDigest()) {
            readBlob(actionResult.getStdoutDigest());
          }
        } catch (IOException e) {
          return Futures.immediateFailedFuture(e);
        }
      }
      return actionResult.getOutputDirectoriesCount() == 0
          ? intermediateUpload
          : contentsUpload.get();
    }

    private byte[] readBlob(Digest digest) throws IOException {
      var blob = new ByteArrayOutputStream();
      try {
        Futures.getDone(downloadBlob(/* context= */ null, digest, blob));
      } catch (ExecutionException e) {
        throw new IOException("action result uploaded before " + DigestUtil.toString(digest), e);
      }
      return blob.toByteArray();
    }
  }

  private final DigestUtil digestUtil =
      new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
  private final FailingCacheClient cacheClient = new FailingCacheClient();
  private final StoredEventHandler events = new StoredEventHandler();
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
  private RemoteExternalOverlayFileSystem overlay;
  private RemoteRepoContentsCacheImpl repoContentsCache;
  private SkyFunction.Environment env;

  @Before
  public void setUp() throws Exception {
    env = mock(SkyFunction.Environment.class);
    when(env.getListener()).thenReturn(events);
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    var cache = new InMemoryCombinedCache(cacheClient, digestUtil);
    overlay.beforeCommand(
        cache,
        mock(AbstractActionInputPrefetcher.class),
        new Reporter(EventBusEventHandler.createWithNewEventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        Duration.ofMinutes(1));
    var directories =
        new BlazeDirectories(
            new ServerDirectories(
                overlay.getPath("/install"), overlay.getPath("/output"), overlay.getPath("/user")),
            overlay.getPath("/workspace"),
            "bazel");
    repoContentsCache =
        new RemoteRepoContentsCacheImpl(
            directories,
            cache,
            "build-request",
            "command",
            /* acceptCached= */ true,
            /* uploadLocalResults= */ true,
            /* verboseFailures= */ false);
  }

  @After
  public void tearDown() {
    overlay.afterCommand();
    timer.shutdownNow();
  }

  @Test
  public void lookupCache_unreachable_skipsRemoteCacheForRestOfCommand() throws Exception {
    cacheClient.failure = Status.Code.UNAVAILABLE;
    assertThat(repoContentsCache.isUploadEnabled(repoDir("first"))).isTrue();

    var e = assertThrows(IOException.class, () -> lookup("first"));
    assertThat(e).hasMessageThat().contains("not using the remote repo contents cache");
    assertThat(cacheClient.requests.get()).isEqualTo(1);

    assertThat(repoContentsCache.isUploadEnabled(repoDir("first"))).isFalse();
    // Neither further lookups nor uploads wait for the unreachable remote cache.
    assertThat(lookup("second")).isFalse();
    upload("third");
    assertThat(cacheClient.requests.get()).isEqualTo(1);
    assertThat(events.getEvents()).isEmpty();
  }

  @Test
  public void addToCache_unreachable_skipsRemoteCacheForRestOfCommand() throws Exception {
    cacheClient.failure = Status.Code.DEADLINE_EXCEEDED;

    upload("first");
    var warning = Iterables.getOnlyElement(events.getEvents());
    assertThat(warning.getKind()).isEqualTo(EventKind.WARNING);
    assertThat(warning.getMessage()).contains("not using the remote repo contents cache");
    int requests = cacheClient.requests.get();
    assertThat(requests).isGreaterThan(0);

    assertThat(lookup("second")).isFalse();
    upload("third");
    assertThat(cacheClient.requests.get()).isEqualTo(requests);
    assertThat(events.getEvents()).hasSize(1);
  }

  @Test
  public void addToCache_uploadsContentsWithIntermediateActionResults() throws Exception {
    // Fails if the upload of the contents waits for it.
    var intermediateUpload = pendingUpload();
    cacheClient.intermediateUpload = intermediateUpload;
    cacheClient.contentsUpload =
        () -> {
          intermediateUpload.set(null);
          return Futures.immediateVoidFuture();
        };

    upload("repo", "ENV:FOO bar");

    assertThat(events.getEvents()).isEmpty();
    assertThat(isBackedByRemoteCache("repo")).isTrue();
  }

  @Test
  public void addToCache_intermediateActionResultFails_keepsLocalRepo() throws Exception {
    cacheClient.intermediateUpload =
        Futures.immediateFailedFuture(new IOException("intermediate failed"));
    var contentsUploaded = new AtomicBoolean();
    cacheClient.contentsUpload =
        () -> {
          contentsUploaded.set(true);
          return Futures.immediateVoidFuture();
        };

    upload("repo", "ENV:FOO bar");

    var warning = Iterables.getOnlyElement(events.getEvents());
    assertThat(warning.getKind()).isEqualTo(EventKind.WARNING);
    assertThat(warning.getMessage()).contains("intermediate failed");
    // The failure is only noticed after the contents, which are uploaded at the same time.
    assertThat(contentsUploaded.get()).isTrue();
    assertThat(isBackedByRemoteCache("repo")).isFalse();
  }

  @Test
  public void addToCache_contentsFail_cancelsIntermediateActionResults() throws Exception {
    cacheClient.intermediateUpload = pendingUpload();
    cacheClient.contentsUpload =
        () -> Futures.immediateFailedFuture(new IOException("contents failed"));

    upload("repo", "ENV:FOO bar");

    var warning = Iterables.getOnlyElement(events.getEvents());
    assertThat(warning.getKind()).isEqualTo(EventKind.WARNING);
    assertThat(warning.getMessage()).contains("contents failed");
    assertThat(cacheClient.intermediateUpload.isCancelled()).isTrue();
    assertThat(isBackedByRemoteCache("repo")).isFalse();
  }

  @Test
  public void addToCache_interrupted_cancelsIntermediateActionResults() throws Exception {
    cacheClient.intermediateUpload = pendingUpload();
    var testThread = Thread.currentThread();
    cacheClient.contentsUpload =
        () -> {
          testThread.interrupt();
          return SettableFuture.create();
        };

    assertThrows(InterruptedException.class, () -> upload("repo", "ENV:FOO bar"));

    assertThat(cacheClient.intermediateUpload.isCancelled()).isTrue();
    assertThat(events.getEvents()).isEmpty();
    assertThat(isBackedByRemoteCache("repo")).isFalse();
  }

  @Test
  public void addToCache_uploadsReferencedBlobsBeforeActionResults() throws Exception {
    cacheClient.rejectDanglingActionResults = true;

    upload("repo", "ENV:FOO bar");

    assertThat(events.getEvents()).isEmpty();
    assertThat(isBackedByRemoteCache("repo")).isTrue();
  }

  @Test
  public void lookupCache_otherFailure_keepsUsingRemoteCache() throws Exception {
    cacheClient.failure = Status.Code.PERMISSION_DENIED;

    var e = assertThrows(IOException.class, () -> lookup("first"));
    assertThat(e).hasMessageThat().doesNotContain("not using the remote repo contents cache");
    assertThrows(IOException.class, () -> lookup("second"));
    assertThat(cacheClient.requests.get()).isEqualTo(2);
  }

  @Test
  public void addToCache_repoMovedIntoLocalCache_uploadsFiles() throws Exception {
    var cacheEntry = overlay.getPath("/cache/hash/uuid");
    var file = cacheEntry.getRelative("pkg/data.txt");
    file.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(file, UTF_8, "data");
    repoDir("repo").getParentDirectory().createDirectoryAndParents();
    repoDir("repo").createSymbolicLink(cacheEntry);
    var recordedInputs = overlay.getPath("/cache/hash/uuid.recorded_inputs");
    FileSystemUtils.writeContent(recordedInputs, UTF_8, "predeclared-hash\n");

    repoContentsCache.addToCache(
        RepositoryName.create("repo"), cacheEntry, recordedInputs, "predeclared-hash", events);

    assertThat(events.getEvents()).isEmpty();
    var uploaded = new ByteArrayOutputStream();
    cacheClient
        .downloadBlob(/* context= */ null, digestUtil.compute("data".getBytes(UTF_8)), uploaded)
        .get();
    assertThat(uploaded.toString(UTF_8)).isEqualTo("data");
  }

  private boolean lookup(String name) throws Exception {
    return repoContentsCache.lookupCache(
        RepositoryName.create(name),
        repoDir(name),
        "predeclared-hash-" + name,
        /* predeclaredInputs= */ "Bazel version",
        env);
  }

  /**
   * Returns an upload that is still running until it is completed or cancelled. If neither happens,
   * it fails after a while, so that a test fails with this message instead of waiting forever.
   */
  private SettableFuture<Void> pendingUpload() {
    var upload = SettableFuture.<Void>create();
    var unused =
        timer.schedule(
            () -> upload.setException(new IOException("upload neither completed nor cancelled")),
            10,
            TimeUnit.SECONDS);
    return upload;
  }

  private void upload(String name, String... recordedInputs) throws Exception {
    var repoDir = repoDir(name);
    repoDir.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir.getChild("BUILD"), UTF_8, "");
    var markerFile = overlay.getPath(EXTERNAL_ROOT.getChild("@" + name + ".marker"));
    String predeclaredInputHash = "predeclared-hash-" + name;
    FileSystemUtils.writeLinesAs(
        markerFile, UTF_8, Lists.asList(predeclaredInputHash, recordedInputs));
    repoContentsCache.addToCache(
        RepositoryName.create(name), repoDir, markerFile, predeclaredInputHash, events);
  }

  /** Only the files of such a repo can be lost by the remote cache. */
  private boolean isBackedByRemoteCache(String name) {
    return overlay.recordLostRepoFile(repoDir(name).getChild("BUILD").asFragment());
  }

  private Path repoDir(String name) {
    return overlay.getPath(EXTERNAL_ROOT.getChild(name));
  }
}
