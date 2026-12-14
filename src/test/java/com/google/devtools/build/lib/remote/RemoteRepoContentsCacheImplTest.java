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

import build.bazel.remote.execution.v2.ActionResult;
import build.bazel.remote.execution.v2.Digest;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.EventBus;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.EventKind;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient.ActionKey;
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
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RemoteRepoContentsCacheImplTest {
  private static final PathFragment EXTERNAL_ROOT = PathFragment.create("/output/external");

  /**
   * A remote cache that counts the requests and, once a failure status is set, fails every request
   * with it.
   */
  private static final class FailingCacheClient extends InMemoryCacheClient {
    private final AtomicInteger requests = new AtomicInteger();
    @Nullable private volatile Status.Code failure;
    @Nullable private volatile SettableFuture<ImmutableSet<Digest>> unansweredFindMissingBlobs;

    @Override
    public ListenableFuture<ImmutableSet<Digest>> findMissingDigests(
        RemoteActionExecutionContext context, Iterable<Digest> digests) {
      requests.incrementAndGet();
      var unanswered = unansweredFindMissingBlobs;
      return unanswered == null ? super.findMissingDigests(context, digests) : unanswered;
    }

    @Override
    public ListenableFuture<ActionResult> downloadActionResult(
        RemoteActionExecutionContext context,
        ActionKey actionKey,
        boolean inlineOutErr,
        Set<String> inlineOutputFiles) {
      requests.incrementAndGet();
      return failure == null
          ? super.downloadActionResult(context, actionKey, inlineOutErr, inlineOutputFiles)
          : fail();
    }

    @Override
    public ListenableFuture<Void> uploadBlobImpl(
        RemoteActionExecutionContext context, Digest digest, Blob blob) {
      requests.incrementAndGet();
      return failure == null ? super.uploadBlobImpl(context, digest, blob) : fail();
    }

    private <T> ListenableFuture<T> fail() {
      // GrpcCacheClient wraps the failed call's status in an IOException.
      return Futures.immediateFailedFuture(
          new IOException(Status.fromCode(failure).asRuntimeException()));
    }
  }

  private final DigestUtil digestUtil =
      new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
  private final FailingCacheClient cacheClient = new FailingCacheClient();
  private final StoredEventHandler events = new StoredEventHandler();
  private final ScheduledExecutorService timeoutScheduler =
      Executors.newSingleThreadScheduledExecutor();
  private Duration remoteTimeout = Duration.ofMinutes(1);
  private final AbstractActionInputPrefetcher prefetcher =
      mock(AbstractActionInputPrefetcher.class);
  private RemoteExternalOverlayFileSystem overlay;
  private RemoteRepoContentsCacheImpl repoContentsCache;
  private SkyFunction.Environment env;

  @Before
  public void setUp() throws Exception {
    var nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenReturn(immediateVoidFuture());
    startCommand(Duration.ofMinutes(1), "cache");
    env = mock(SkyFunction.Environment.class);
    when(env.getListener()).thenReturn(events);
  }

  private void startCommand(Duration remoteCacheTtl, String cacheId) {
    var cache = new InMemoryCombinedCache(cacheClient, digestUtil);
    overlay.beforeCommand(
        cache,
        prefetcher,
        new Reporter(new EventBus()),
        "build-request",
        "command",
        () -> mock(MemoizingEvaluator.class),
        remoteCacheTtl,
        cacheId);
    var directories =
        new BlazeDirectories(
            new ServerDirectories(
                overlay.getPath("/install"), overlay.getPath("/output"), overlay.getPath("/user")),
            overlay.getPath("/workspace"),
            /* defaultSystemJavabase= */ null,
            "bazel");
    repoContentsCache =
        new RemoteRepoContentsCacheImpl(
            directories,
            cache,
            "build-request",
            "command",
            /* acceptCached= */ true,
            /* uploadLocalResults= */ true,
            /* verboseFailures= */ false,
            /* canFindMissingBlobs= */ true,
            remoteTimeout,
            timeoutScheduler);
  }

  private void restartCommand(Duration remoteCacheTtl, String cacheId) {
    overlay.afterCommand();
    startCommand(remoteCacheTtl, cacheId);
  }

  @After
  public void tearDown() {
    overlay.afterCommand();
    timeoutScheduler.shutdownNow();
  }

  @Test
  public void lookupCache_unreachable_skipsRemoteCacheForRestOfCommand() throws Exception {
    cacheClient.failure = Status.Code.UNAVAILABLE;

    var e = assertThrows(IOException.class, () -> lookup("first"));
    assertThat(e).hasMessageThat().contains("not using the remote repo contents cache");
    assertThat(cacheClient.requests.get()).isEqualTo(1);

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
  public void lookupCache_findMissingBlobsNeverAnswers_missAfterRemoteTimeout() throws Exception {
    remoteTimeout = Duration.ofMillis(100);
    restartCommand(Duration.ofMinutes(1), "cache");
    repoDir("first").createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir("first").getChild("data.txt"), UTF_8, "data");
    upload("first");
    var unanswered = SettableFuture.<ImmutableSet<Digest>>create();
    cacheClient.unansweredFindMissingBlobs = unanswered;

    var e = assertThrows(IOException.class, () -> lookup("first"));
    assertThat(e).hasMessageThat().contains("DEADLINE_EXCEEDED");
    assertThat(e).hasMessageThat().contains("not using the remote repo contents cache");
    assertThat(unanswered.isCancelled()).isTrue();
    int requests = cacheClient.requests.get();

    assertThat(lookup("first")).isFalse();
    assertThat(cacheClient.requests.get()).isEqualTo(requests);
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
  public void lookupCache_repoInMemoryFromEarlierCommand_skipsRemoteCache() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    restartCommand(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests);
  }

  @Test
  public void lookupCache_inMemoryRepoWithOtherPredeclaredInputs_asksRemoteCache()
      throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    restartCommand(Duration.ofMinutes(1), "cache");

    assertThat(
            repoContentsCache.lookupCache(
                RepositoryName.create("repo"), repoDir("repo"), "other-predeclared-hash", env))
        .isFalse();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_inMemoryRepoPastRemoteCacheTtl_asksRemoteCache() throws Exception {
    restartCommand(Duration.ZERO, "cache");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    restartCommand(Duration.ZERO, "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_inMemoryRepoFromOtherCache_asksRemoteCache() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    restartCommand(Duration.ofMinutes(1), "other-cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  private boolean lookup(String name) throws Exception {
    return repoContentsCache.lookupCache(
        RepositoryName.create(name), repoDir(name), "predeclared-hash-" + name, env);
  }

  private void upload(String name) throws Exception {
    var repoDir = repoDir(name);
    repoDir.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir.getChild("BUILD"), UTF_8, "");
    var markerFile = overlay.getPath(EXTERNAL_ROOT.getChild("@" + name + ".marker"));
    String predeclaredInputHash = "predeclared-hash-" + name;
    FileSystemUtils.writeContent(markerFile, UTF_8, predeclaredInputHash + "\n");
    repoContentsCache.addToCache(
        RepositoryName.create(name), repoDir, markerFile, predeclaredInputHash, events);
  }

  private Path repoDir(String name) {
    return overlay.getPath(EXTERNAL_ROOT.getChild(name));
  }
}
