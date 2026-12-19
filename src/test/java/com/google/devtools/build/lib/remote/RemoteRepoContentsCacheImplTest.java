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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.bazel.remote.execution.v2.ActionResult;
import build.bazel.remote.execution.v2.Digest;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.eventbus.EventBus;
import com.google.common.primitives.Bytes;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.EventKind;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient.ActionKey;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.runtime.RemoteRepoContentsCache;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.vfs.DetailedIOException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationResult;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.WorkerSkyKeyComputeState;
import io.grpc.Status;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.ConnectException;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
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
   * A remote cache that counts the requests and, once a failure status is set or connections are
   * refused, fails every request.
   */
  private static final class FailingCacheClient extends InMemoryCacheClient {
    private final AtomicInteger requests = new AtomicInteger();
    @Nullable private volatile Status.Code failure;
    private volatile boolean refuseConnections;
    private volatile boolean closedByInterrupt;
    @Nullable private volatile SettableFuture<ImmutableSet<Digest>> unansweredFindMissingBlobs;
    @Nullable private volatile Queue<Runnable> heldResponses;
    private final AtomicInteger heldNow = new AtomicInteger();
    private final AtomicInteger maxHeldAtOnce = new AtomicInteger();
    private final AtomicLong longestHeldNanos = new AtomicLong();
    @Nullable private volatile FakeTimeoutScheduler clock;

    /** If set, keeps the responses to blob uploads back until they are answered. */
    @Nullable private volatile BlockingQueue<HeldUpload> heldUploads;

    private final AtomicInteger uploadsNow = new AtomicInteger();
    private final AtomicInteger maxUploadsAtOnce = new AtomicInteger();

    /** Keeps the response back until {@link #answerHeldResponses} if responses are held. */
    private <T> ListenableFuture<T> maybeHold(Supplier<ListenableFuture<T>> response) {
      var held = heldResponses;
      if (held == null) {
        return response.get();
      }
      maxHeldAtOnce.accumulateAndGet(heldNow.incrementAndGet(), Math::max);
      var future = SettableFuture.<T>create();
      var clock = this.clock;
      if (clock == null) {
        held.add(() -> answer(future, response));
        return future;
      }
      // The time doesn't move on between reading it and holding the response, so responses are
      // held in the order of their times.
      synchronized (clock) {
        long heldSince = clock.nowNanos();
        held.add(
            () -> {
              longestHeldNanos.accumulateAndGet(clock.nowNanos() - heldSince, Math::max);
              answer(future, response);
            });
      }
      return future;
    }

    /**
     * Answers before it returns, as InMemoryCacheClient answers some requests on another thread,
     * so that the time can't move on before the request is done.
     */
    private <T> void answer(SettableFuture<T> future, Supplier<ListenableFuture<T>> response) {
      heldNow.decrementAndGet();
      var answer = response.get();
      try {
        answer.get();
      } catch (ExecutionException e) {
        // Passed on below.
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      future.setFuture(answer);
    }

    private void answerHeldResponses() {
      var held = heldResponses;
      heldResponses = null;
      held.forEach(Runnable::run);
      heldResponses = new ConcurrentLinkedQueue<>();
    }

    @Override
    public ListenableFuture<ImmutableSet<Digest>> findMissingDigests(
        RemoteActionExecutionContext context, Iterable<Digest> digests) {
      requests.incrementAndGet();
      if (failing()) {
        return fail();
      }
      var unanswered = unansweredFindMissingBlobs;
      return unanswered == null
          ? maybeHold(() -> super.findMissingDigests(context, digests))
          : unanswered;
    }

    @Override
    public ListenableFuture<ActionResult> downloadActionResult(
        RemoteActionExecutionContext context,
        ActionKey actionKey,
        boolean inlineOutErr,
        Set<String> inlineOutputFiles) {
      requests.incrementAndGet();
      return failing()
          ? fail()
          : maybeHold(
              () ->
                  super.downloadActionResult(context, actionKey, inlineOutErr, inlineOutputFiles));
    }

    @Override
    public ListenableFuture<Void> downloadBlob(
        RemoteActionExecutionContext context, Digest digest, OutputStream out) {
      requests.incrementAndGet();
      return failing() ? fail() : maybeHold(() -> super.downloadBlob(context, digest, out));
    }

    /** Downloads a blob for the prefetcher, whose response is held as a whole. */
    private ListenableFuture<Void> downloadPrefetchedBlob(Digest digest, OutputStream out) {
      requests.incrementAndGet();
      return failing() ? fail() : super.downloadBlob(/* context= */ null, digest, out);
    }

    @Override
    public ListenableFuture<Void> uploadBlobImpl(
        RemoteActionExecutionContext context, Digest digest, Blob blob) {
      requests.incrementAndGet();
      if (failing()) {
        return fail();
      }
      var held = heldUploads;
      if (held == null) {
        return super.uploadBlobImpl(context, digest, blob);
      }
      maxUploadsAtOnce.accumulateAndGet(uploadsNow.incrementAndGet(), Math::max);
      var future = SettableFuture.<Void>create();
      held.add(
          new HeldUpload(
              context.getRequestMetadata().getActionId(),
              () -> {
                uploadsNow.decrementAndGet();
                future.setFuture(super.uploadBlobImpl(context, digest, blob));
              }));
      return future;
    }

    private boolean failing() {
      return failure != null || refuseConnections || closedByInterrupt;
    }

    private <T> ListenableFuture<T> fail() {
      if (closedByInterrupt) {
        return Futures.immediateFailedFuture(new ClosedByInterruptException());
      }
      if (refuseConnections) {
        // HttpCacheClient fails with the exception of the connection, which has no gRPC status.
        return Futures.immediateFailedFuture(new ConnectException("Connection refused"));
      }
      // GrpcCacheClient wraps the failed call's status in an IOException.
      return Futures.immediateFailedFuture(
          new IOException(Status.fromCode(failure).asRuntimeException()));
    }
  }

  /** A blob upload for the given repo whose response is held until {@code answer} is run. */
  private record HeldUpload(String repo, Runnable answer) {}

  /** Runs the timeouts of remote calls on the test thread once its fake time is past them. */
  private static final class FakeTimeoutScheduler {
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final List<Map.Entry<Long, Runnable>> timeouts = new ArrayList<>();
    private long nowNanos;

    FakeTimeoutScheduler() {
      ScheduledFuture<?> timer = mock(ScheduledFuture.class);
      doAnswer(
              invocation -> {
                Runnable timeout = invocation.getArgument(0);
                long delay = invocation.getArgument(1);
                TimeUnit unit = invocation.getArgument(2);
                synchronized (this) {
                  timeouts.add(Map.entry(nowNanos + unit.toNanos(delay), timeout));
                }
                return timer;
              })
          .when(scheduler)
          .schedule(any(Runnable.class), anyLong(), any());
    }

    synchronized long nowNanos() {
      return nowNanos;
    }

    void advance(long nanos) {
      var due = new ArrayList<Runnable>();
      synchronized (this) {
        nowNanos += nanos;
        timeouts.removeIf(
            timeout -> timeout.getKey() <= nowNanos && due.add(timeout.getValue()));
      }
      due.forEach(Runnable::run);
    }
  }

  private static final SkyFunctionName LOOKUP = SkyFunctionName.createHermetic("LOOKUP");

  private record LookupKey(String repo) implements SkyKey {
    @Override
    public SkyFunctionName functionName() {
      return LOOKUP;
    }
  }

  private record LookupValue(boolean cacheHit) implements SkyValue {}

  private final DigestUtil digestUtil =
      new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
  private final FailingCacheClient cacheClient = new FailingCacheClient();
  private final StoredEventHandler events = new StoredEventHandler();
  private ScheduledExecutorService timeoutScheduler = Executors.newSingleThreadScheduledExecutor();
  private Duration remoteTimeout = Duration.ofMinutes(1);
  private int maxConnections = 100;
  private String buildRequestId = "build-request";
  private boolean canFindMissingBlobs = true;
  private final AbstractActionInputPrefetcher prefetcher =
      mock(AbstractActionInputPrefetcher.class);
  private final InMemoryHitStore localHits = new InMemoryHitStore();
  private InMemoryFileSystem nativeFs;
  private RemoteExternalOverlayFileSystem overlay;
  private RemoteRepoContentsCacheImpl repoContentsCache;
  private SkyFunction.Environment env;

  /** The stored hits that the local repo contents cache keeps on disk. */
  private static final class InMemoryHitStore implements RemoteRepoContentsCache.LocalHitStore {
    private final Map<String, byte[]> hits = new LinkedHashMap<>();

    @Override
    public synchronized ImmutableMap<String, byte[]> read(String predeclaredInputHash) {
      var prefix = predeclaredInputHash + "/";
      var stored = ImmutableMap.<String, byte[]>builder();
      for (var keyAndHit : ImmutableList.copyOf(hits.entrySet()).reverse()) {
        if (keyAndHit.getKey().startsWith(prefix)) {
          stored.put(keyAndHit.getKey().substring(prefix.length()), keyAndHit.getValue());
        }
      }
      return stored.buildOrThrow();
    }

    @Override
    public synchronized void write(String predeclaredInputHash, String key, byte[] hit) {
      hits.remove(predeclaredInputHash + "/" + key);
      hits.put(predeclaredInputHash + "/" + key, hit);
    }

    @Override
    public synchronized void update(
        String predeclaredInputHash, String key, UnaryOperator<byte[]> update) {
      byte[] hit = hits.get(predeclaredInputHash + "/" + key);
      byte[] updated = hit == null ? null : update.apply(hit);
      if (updated != null) {
        hits.put(predeclaredInputHash + "/" + key, updated);
      }
    }

    @Override
    public synchronized void delete(String predeclaredInputHash, String key) {
      hits.remove(predeclaredInputHash + "/" + key);
    }
  }

  @Before
  public void setUp() throws Exception {
    // Downloads the prefetched files to the native file system, as the real prefetcher does.
    when(prefetcher.prefetchFilesInterruptibly(isNull(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Iterable<? extends ActionInput> inputs = invocation.getArgument(1);
              if (Iterables.isEmpty(inputs)) {
                return immediateVoidFuture();
              }
              return cacheClient.maybeHold(
                  () -> downloadPrefetchedFiles(inputs, invocation.getArgument(2)));
            });
    env = mock(SkyFunction.Environment.class);
    when(env.getListener()).thenReturn(events);
    startServer(Duration.ofMinutes(1), "cache");
  }

  private ListenableFuture<Void> downloadPrefetchedFiles(
      Iterable<? extends ActionInput> inputs,
      AbstractActionInputPrefetcher.MetadataSupplier metadataSupplier) {
    try {
      for (ActionInput input : inputs) {
        var metadata = metadataSupplier.getMetadata(input);
        var contents = new ByteArrayOutputStream();
        // CombinedCache doesn't download empty blobs, which are never uploaded.
        if (metadata.getSize() > 0) {
          cacheClient
              .downloadPrefetchedBlob(
                  DigestUtil.buildDigest(metadata.getDigest(), metadata.getSize()), contents)
              .get();
        }
        var path = nativeFs.getPath(input.getExecPath());
        path.getParentDirectory().createDirectoryAndParents();
        FileSystemUtils.writeContent(path, contents.toByteArray());
      }
      return immediateVoidFuture();
    } catch (ExecutionException e) {
      return Futures.immediateFailedFuture(new BulkTransferException((IOException) e.getCause()));
    } catch (IOException | InterruptedException e) {
      return Futures.immediateFailedFuture(e);
    }
  }

  /** Starts a command in a new server, which has nothing in memory, as does a new output base. */
  private void startServer(Duration remoteCacheTtl, String cacheId) {
    if (overlay != null) {
      overlay.afterCommand();
    }
    nativeFs = new InMemoryFileSystem(DigestHashFunction.SHA256);
    overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    startCommand(remoteCacheTtl, cacheId);
  }

  /** Starts a command in a new server for the same output base, which keeps the files on disk. */
  private void restartServerInSameOutputBase() {
    overlay.afterCommand();
    overlay = new RemoteExternalOverlayFileSystem(EXTERNAL_ROOT, nativeFs);
    startCommand(Duration.ofMinutes(1), "cache");
  }

  private void startCommand(Duration remoteCacheTtl, String cacheId) {
    var cache = new InMemoryCombinedCache(cacheClient, digestUtil);
    overlay.beforeCommand(
        cache,
        prefetcher,
        new Reporter(new EventBus()),
        buildRequestId,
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
            buildRequestId,
            "command",
            /* acceptCached= */ true,
            /* uploadLocalResults= */ true,
            /* verboseFailures= */ false,
            canFindMissingBlobs,
            remoteTimeout,
            timeoutScheduler,
            maxConnections,
            remoteCacheTtl,
            cacheId);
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

  // A lookup that doesn't release its thread before it waits never gets the response.
  @Test(timeout = 30_000)
  public void lookupCache_releasesSkyframeThreadForEveryResponse() throws Exception {
    writeBzlFile("repo", "def f(): pass\n");
    upload("repo");
    startServer(Duration.ofMinutes(1), "cache");
    var releases = new AtomicInteger();
    doAnswer(
            invocation -> {
              ListenableFuture<?> future = invocation.getArgument(0);
              if (!future.isDone()) {
                releases.incrementAndGet();
                cacheClient.answerHeldResponses();
              }
              return future.get(remoteTimeout.toSeconds(), TimeUnit.SECONDS);
            })
        .when(env)
        .releaseThreadUntilDone(any());
    cacheClient.heldResponses = new ConcurrentLinkedQueue<>();

    assertThat(lookup("repo")).isTrue();
    // The action result, the contents of the repo, its missing files and the prefetched files.
    assertThat(releases.get()).isEqualTo(4);

    releases.set(0);
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    // The check that the remote cache answers.
    assertThat(releases.get()).isEqualTo(1);
  }

  // There is a single Skyframe thread, so lookups only overlap if they release it while they wait.
  @Test(timeout = 30_000)
  public void lookupCache_manyLookupsQueueBehindSlowCache_noneTimesOut() throws Exception {
    var repos = IntStream.range(0, 8).mapToObj(i -> "repo" + i).collect(toImmutableList());
    for (var repo : repos) {
      writeBzlFile(repo, "def f(): pass\n");
      upload(repo);
    }
    var clock = new FakeTimeoutScheduler();
    timeoutScheduler.shutdownNow();
    timeoutScheduler = clock.scheduler;
    cacheClient.clock = clock;
    maxConnections = 2;
    startServer(Duration.ofMinutes(1), "cache");
    var held = new LinkedBlockingQueue<Runnable>();
    cacheClient.heldResponses = held;
    Runnable lookupsDone = () -> {};
    var keys = repos.stream().map(LookupKey::new).collect(toImmutableList());
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.<SkyFunctionName, SkyFunction>of(LOOKUP, this::lookupOnWorkerThread),
            new SequencedRecordingDifferencer());
    var evaluationThread = Executors.newSingleThreadExecutor();
    Future<EvaluationResult<LookupValue>> evaluation =
        evaluationThread.submit(
            () -> {
              try {
                return evaluator.evaluate(
                    keys,
                    EvaluationContext.newBuilder()
                        .setParallelism(1)
                        .setEventHandler(events)
                        .build());
              } finally {
                held.add(lookupsDone);
              }
            });

    // Answers nothing before as many requests are in flight as there are connections, then
    // answers them in the order they were sent, each a fraction of the timeout after the last one.
    var answering = new ArrayDeque<Runnable>();
    while (answering.size() < maxConnections && !answering.contains(lookupsDone)) {
      answering.add(held.take());
    }
    long answerDelay = remoteTimeout.toNanos() / (maxConnections + 1);
    for (var response = answering.poll();
        response != lookupsDone;
        response = answering.isEmpty() ? held.take() : answering.poll()) {
      clock.advance(answerDelay);
      response.run();
    }
    var result = evaluation.get();
    evaluationThread.shutdown();

    assertThat(result.hasError()).isFalse();
    for (var key : keys) {
      assertThat(result.get(key)).isEqualTo(new LookupValue(true));
    }
    assertThat(events.getEvents()).isEmpty();
    assertThat(cacheClient.maxHeldAtOnce.get()).isEqualTo(maxConnections);
    assertThat(cacheClient.longestHeldNanos.get()).isLessThan(remoteTimeout.toNanos());
    assertThat(clock.nowNanos()).isGreaterThan(remoteTimeout.toNanos());
  }

  // Each upload is held until a lookup is done, which it can only be if the uploads leave it a
  // place within the limit.
  @Test(timeout = 30_000)
  public void addToCache_manyFiles_uploadsWithinLimitAndLeavesAPlaceToLookups() throws Exception {
    var others = IntStream.range(0, 20).mapToObj(i -> "other" + i).collect(toImmutableList());
    for (var other : others) {
      upload(other);
    }
    maxConnections = 2;
    startServer(Duration.ofMinutes(1), "cache");
    for (int i = 0; i < 8; i++) {
      writeFile("big", "file" + i, "contents of file " + i);
    }
    var held = new LinkedBlockingQueue<HeldUpload>();
    cacheClient.heldUploads = held;
    var uploadThread = Executors.newSingleThreadExecutor();
    Future<?> upload =
        uploadThread.submit(
            () -> {
              upload("big");
              return null;
            });

    int lookups = 0;
    while (!upload.isDone()) {
      var response = held.poll(10, TimeUnit.MILLISECONDS);
      if (response == null) {
        continue;
      }
      assertThat(lookups).isLessThan(others.size());
      assertThat(lookup(others.get(lookups++))).isTrue();
      response.answer().run();
    }
    upload.get();
    uploadThread.shutdown();

    assertThat(events.getEvents()).isEmpty();
    assertThat(lookups).isAtLeast(8);
    // Only one of the two places, as uploads leave the other half to lookups.
    assertThat(cacheClient.maxUploadsAtOnce.get()).isEqualTo(1);
    cacheClient.heldUploads = null;
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("big")).isTrue();
    assertThat(readFile("big", "file7")).isEqualTo("contents of file 7");
  }

  // Every upload that is sent takes the only place for uploads until it is answered, and those of
  // the interrupted repo never are. So the next repo is only uploaded if the interrupted one's
  // queued uploads were dropped and its cancelled ones freed their place.
  @Test(timeout = 30_000)
  public void addToCache_interrupted_cancelsQueuedUploads() throws Exception {
    // Uploads the command, which all repos share, so that only the uploads of repo files are held.
    upload("warmup");
    maxConnections = 2;
    restartCommand(Duration.ofMinutes(1), "cache");
    for (int i = 0; i < 8; i++) {
      writeFile("big", "file" + i, "contents of file " + i);
    }
    writeFile("next", "file", "contents of next");
    var held = new LinkedBlockingQueue<HeldUpload>();
    cacheClient.heldUploads = held;
    var bigUpload = uploadOnNewThread("big");
    assertThat(held.take().repo()).isEqualTo("big");

    bigUpload.thread().interrupt();
    var e = assertThrows(ExecutionException.class, bigUpload.task()::get);
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);

    var nextUpload = uploadOnNewThread("next");
    while (!nextUpload.task().isDone()) {
      var response = held.poll(10, TimeUnit.MILLISECONDS);
      if (response != null && response.repo().equals("next")) {
        response.answer().run();
      }
    }
    nextUpload.task().get();
    assertThat(events.getEvents()).isEmpty();
  }

  private record UploadThread(Thread thread, FutureTask<Void> task) {}

  private UploadThread uploadOnNewThread(String name) {
    var task =
        new FutureTask<Void>(
            () -> {
              upload(name);
              return null;
            });
    return new UploadThread(Thread.startVirtualThread(task), task);
  }

  /** Looks up a repo on a worker thread, as {@code RepositoryFetchFunction} does. */
  @Nullable
  private SkyValue lookupOnWorkerThread(SkyKey key, SkyFunction.Environment env)
      throws InterruptedException {
    var repo = ((LookupKey) key).repo();
    try {
      return env.getState(WorkerSkyKeyComputeState<LookupValue>::new)
          .startOrContinueWork(
              env,
              "lookup-" + repo,
              workerEnv ->
                  new LookupValue(
                      repoContentsCache.lookupCache(
                          RepositoryName.create(repo),
                          repoDir(repo),
                          "predeclared-hash-" + repo,
                          workerEnv,
                          localHits)));
    } catch (ExecutionException e) {
      throw new IllegalStateException(e.getCause());
    }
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
                RepositoryName.create("repo"),
                repoDir("repo"),
                "other-predeclared-hash",
                env,
                localHits))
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

  @Test
  public void lookupCache_hitStoredByOtherServer_skipsRemoteCache() throws Exception {
    writeBzlFile("repo", "def f(): pass\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    // Only the check that the remote cache answers.
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
    assertThat(FileSystemUtils.readContent(repoDir("repo").getChild("defs.bzl"), UTF_8))
        .isEqualTo("def f(): pass\n");
    assertThat(overlay.getInMemoryMarkerFile(RepositoryName.create("repo")))
        .isEqualTo("predeclared-hash-repo\n");
  }

  @Test
  public void lookupCache_hitStoredByOtherServer_servesTheFilesItRead() throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
    assertThat(overlay.getReposWithNewReads()).containsExactly("repo");
    overlay.storeNewReadContents("repo");
    assertThat(overlay.getReposWithNewReads()).isEmpty();
    requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
    assertThat(overlay.getReposWithNewReads()).isEmpty();
  }

  @Test
  public void lookupCache_hitStoredByOtherServer_downloadsTheFilesItDidNotStore()
      throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    int requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 2);
  }

  @Test
  public void lookupCache_hitStoredWithoutLocalHits_asksRemoteCache() throws Exception {
    upload("repo");
    assertThat(
            repoContentsCache.lookupCache(
                RepositoryName.create("repo"),
                repoDir("repo"),
                "predeclared-hash-repo",
                env,
                /* localHits= */ null))
        .isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHitPastRemoteCacheTtl_asksRemoteCache() throws Exception {
    restartCommand(Duration.ZERO, "cache");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ZERO, "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHitFromOtherCache_asksRemoteCache() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "other-cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHitWithOtherPredeclaredInputs_asksRemoteCache() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(
            repoContentsCache.lookupCache(
                RepositoryName.create("repo"),
                repoDir("repo"),
                "other-predeclared-hash",
                env,
                localHits))
        .isFalse();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHitWithCorruptedBzlFile_downloadsIt() throws Exception {
    writeBzlFile("repo", "def f(): pass\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();
    byte[] stored = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").values());
    int bzlFile = Bytes.indexOf(stored, "def f(): pass\n".getBytes(UTF_8));
    assertThat(bzlFile).isAtLeast(0);
    stored[bzlFile] = 'D';

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 2);
    assertThat(FileSystemUtils.readContent(repoDir("repo").getChild("defs.bzl"), UTF_8))
        .isEqualTo("def f(): pass\n");
  }

  @Test
  public void lookupCache_truncatedStoredHit_isSkipped() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();
    byte[] stored = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").values());
    localHits.write(
        "predeclared-hash-repo", "truncated", Arrays.copyOf(stored, stored.length / 2));

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
    localHits.hits.clear();
    localHits.write(
        "predeclared-hash-repo", "truncated", Arrays.copyOf(stored, stored.length / 2));
    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHitWithLostBlob_isDeletedSoThatTheRepoIsFetchedAgain()
      throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    var buildFile = digestUtil.compute("filegroup(name = 'f')\n".getBytes(UTF_8));
    startServer(Duration.ofMinutes(1), "cache");
    cacheClient.removeCasEntry(buildFile);

    assertThat(lookup("repo")).isTrue();
    var e = assertThrows(DetailedIOException.class, () -> readFile("repo", "BUILD.bazel"));
    assertThat(e.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
        .isEqualTo(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED);
    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();

    // The retried command and a new server look the repo up in the remote cache, which misses, so
    // that they fetch the repo and upload it again.
    restartCommand(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isFalse();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isFalse();
  }

  @Test
  public void lookupCache_storedHitWithLostPrefetchedBlob_isDeletedAndMisses() throws Exception {
    writeBzlFile("repo", "def f(): pass\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    byte[] stored = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").values());
    int bzlFile = Bytes.indexOf(stored, "def f(): pass\n".getBytes(UTF_8));
    stored[bzlFile] = 'D';
    cacheClient.removeCasEntry(digestUtil.compute("def f(): pass\n".getBytes(UTF_8)));

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isFalse();
    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();
  }

  @Test
  public void lookupCache_storedHitWhileRemoteCacheIsDown_fetchesTheRepo() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    startServer(Duration.ofMinutes(1), "cache");
    cacheClient.failure = Status.Code.UNAVAILABLE;

    var e = assertThrows(IOException.class, () -> lookup("repo"));
    assertThat(e).hasMessageThat().contains("not using the remote repo contents cache");
    assertThat(repoContentsCache.isUnreachable()).isTrue();
    assertThat(lookup("repo")).isFalse();
    assertThat(localHits.read("predeclared-hash-repo")).hasSize(1);
  }

  @Test
  public void readFile_remoteCacheDown_retriedCommandFetchesTheRepo() throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    cacheClient.failure = Status.Code.UNAVAILABLE;

    var e = assertThrows(DetailedIOException.class, () -> readFile("repo", "BUILD.bazel"));
    assertThat(e.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
        .isEqualTo(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED);
    assertThat(overlay.isRemoteUnreachable()).isTrue();

    // The retry of the command shares its build request.
    restartCommand(Duration.ofMinutes(1), "cache");
    int requests = cacheClient.requests.get();
    assertThat(lookup("repo")).isFalse();
    assertThat(repoContentsCache.isUnreachable()).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests);
    assertThat(localHits.read("predeclared-hash-repo")).hasSize(1);

    buildRequestId = "other-build-request";
    cacheClient.failure = null;
    restartCommand(Duration.ofMinutes(1), "cache");
    assertThat(overlay.isRemoteUnreachable()).isFalse();
    assertThat(lookup("repo")).isTrue();
  }

  @Test
  public void lookupCache_storedHit_expiresWithinThisServersRemoteCacheTtl() throws Exception {
    restartCommand(Duration.ofDays(1), "cache");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();

    startServer(Duration.ZERO, "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests);
  }

  @Test
  public void lookupCache_storedHit_keepsPrefetchedFilesOnDisk() throws Exception {
    writeBzlFile("repo", "def f(): pass\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    var bzlFile = nativeFs.getPath(repoDir("repo").getChild("defs.bzl").asFragment());
    var stray = nativeFs.getPath(repoDir("repo").getChild("stray.txt").asFragment());
    FileSystemUtils.writeContent(stray, UTF_8, "stray");
    byte[] stored = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").values());
    stored[Bytes.indexOf(stored, "def f(): pass\n".getBytes(UTF_8))] = 'D';
    int requests = cacheClient.requests.get();

    restartServerInSameOutputBase();

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
    assertThat(FileSystemUtils.readContent(bzlFile, UTF_8)).isEqualTo("def f(): pass\n");
    assertThat(stray.exists()).isFalse();
  }

  @Test
  public void materialize_storedHitWithLostBlob_deletesTheHitAndSkipsStoringReads()
      throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    writeFile("repo", "data.txt", "data");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    upload("other");
    assertThat(lookup("other")).isTrue();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    assertThat(lookup("other")).isTrue();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    cacheClient.removeCasEntry(digestUtil.compute("data".getBytes(UTF_8)));
    overlay.ensureMaterialized(RepositoryName.create("other"), /* requester= */ null);
    assertThat(localHits.read("predeclared-hash-other")).hasSize(1);

    // As when the repo is shared with the local repo contents cache at the end of the command.
    var e =
        assertThrows(
            DetailedIOException.class,
            () -> overlay.ensureMaterialized(RepositoryName.create("repo"), /* requester= */ null));
    assertThat(e.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
        .isEqualTo(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED);
    assertThat(overlay.hasLostFiles("repo")).isTrue();
    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();
    overlay.storeNewReadContents("repo");
    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();

    restartCommand(Duration.ofMinutes(1), "cache");
    assertThat(overlay.hasLostFiles("repo")).isFalse();
    assertThat(lookup("repo")).isFalse();
  }

  @Test
  public void storeNewReadContents_hitDeletedByOtherServer_staysDeleted() throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    var key = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").keySet());
    localHits.delete("predeclared-hash-repo", key);

    overlay.storeNewReadContents("repo");

    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();
  }

  @Test
  public void lookupCache_inMemoryRepoKeptAcrossCommands_releasesCommandCache() throws Exception {
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    var command = new WeakReference<>(repoContentsCache);

    restartCommand(Duration.ofMinutes(1), "cache");

    GcFinalization.awaitClear(command);
    assertThat(readFile("repo", "BUILD.bazel")).isEqualTo("filegroup(name = 'f')\n");
    overlay.storeNewReadContents("repo");
    var stored = Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").values());
    assertThat(Bytes.indexOf(stored, "filegroup(name = 'f')\n".getBytes(UTF_8))).isAtLeast(0);
  }

  @Test
  public void lookupCache_storedHitOfOtherFormatVersion_asksRemoteCache() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    int requests = cacheClient.requests.get();
    var keyAndStored =
        Iterables.getOnlyElement(localHits.read("predeclared-hash-repo").entrySet());
    byte[] stored = keyAndStored.getValue();
    // The format version is the first int.
    stored[3]++;

    startServer(Duration.ofMinutes(1), "cache");

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests + 1);
    // The lookup replaces it with a hit of this format.
    requests = cacheClient.requests.get();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests + 1);
  }

  @Test
  public void lookupCache_withoutFindMissingBlobs_neitherStoresNorUsesHits() throws Exception {
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    assertThat(localHits.read("predeclared-hash-repo")).hasSize(1);
    canFindMissingBlobs = false;
    startServer(Duration.ofMinutes(1), "cache");
    int requests = cacheClient.requests.get();

    assertThat(lookup("repo")).isTrue();
    assertThat(cacheClient.requests.get()).isGreaterThan(requests + 1);

    localHits.hits.clear();
    startServer(Duration.ofMinutes(1), "cache");
    assertThat(lookup("repo")).isTrue();
    assertThat(localHits.read("predeclared-hash-repo")).isEmpty();
  }

  @Test
  public void readFile_httpCacheRefusesConnections_retriedCommandFetchesTheRepo()
      throws Exception {
    canFindMissingBlobs = false;
    restartCommand(Duration.ofMinutes(1), "cache");
    writeFile("repo", "BUILD.bazel", "filegroup(name = 'f')\n");
    upload("repo");
    assertThat(lookup("repo")).isTrue();
    cacheClient.refuseConnections = true;

    var e = assertThrows(DetailedIOException.class, () -> readFile("repo", "BUILD.bazel"));
    assertThat(e.getDetailedExitCode().getFailureDetail().getFilesystem().getCode())
        .isEqualTo(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED);
    assertThat(overlay.isRemoteUnreachable()).isTrue();

    restartCommand(Duration.ofMinutes(1), "cache");
    int requests = cacheClient.requests.get();
    assertThat(lookup("repo")).isFalse();
    assertThat(repoContentsCache.isUnreachable()).isTrue();
    assertThat(cacheClient.requests.get()).isEqualTo(requests);
  }

  @Test
  public void lookupCache_httpCacheRefusesConnections_skipsRemoteCacheForRestOfCommand()
      throws Exception {
    cacheClient.refuseConnections = true;

    var e = assertThrows(IOException.class, () -> lookup("first"));
    assertThat(e).hasMessageThat().contains("not using the remote repo contents cache");
    assertThat(lookup("second")).isFalse();
    assertThat(cacheClient.requests.get()).isEqualTo(1);
  }

  @Test
  public void lookupCache_channelClosedByInterrupt_isInterruptedAndKeepsUsingRemoteCache()
      throws Exception {
    upload("repo");
    cacheClient.closedByInterrupt = true;

    assertThrows(InterruptedException.class, () -> lookup("repo"));
    assertThat(repoContentsCache.isUnreachable()).isFalse();

    cacheClient.closedByInterrupt = false;
    assertThat(lookup("repo")).isTrue();
  }

  @Test
  public void addToCache_channelClosedByInterrupt_isInterruptedAndKeepsUsingRemoteCache()
      throws Exception {
    cacheClient.closedByInterrupt = true;

    assertThrows(InterruptedException.class, () -> upload("repo"));
    assertThat(repoContentsCache.isUnreachable()).isFalse();
    assertThat(events.getEvents()).isEmpty();

    cacheClient.closedByInterrupt = false;
    upload("repo");
    assertThat(lookup("repo")).isTrue();
  }

  private boolean lookup(String name) throws Exception {
    return repoContentsCache.lookupCache(
        RepositoryName.create(name), repoDir(name), "predeclared-hash-" + name, env, localHits);
  }

  private void writeFile(String name, String file, String contents) throws Exception {
    repoDir(name).createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir(name).getChild(file), UTF_8, contents);
  }

  private String readFile(String name, String file) throws Exception {
    return FileSystemUtils.readContent(repoDir(name).getChild(file), UTF_8);
  }

  private void writeBzlFile(String name, String contents) throws Exception {
    repoDir(name).createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir(name).getChild("defs.bzl"), UTF_8, contents);
  }

  private Path markerFile(String name) {
    return overlay.getPath(EXTERNAL_ROOT.getChild("@" + name + ".marker"));
  }

  private void upload(String name) throws Exception {
    var repoDir = repoDir(name);
    repoDir.createDirectoryAndParents();
    FileSystemUtils.writeContent(repoDir.getChild("BUILD"), UTF_8, "");
    var markerFile = markerFile(name);
    String predeclaredInputHash = "predeclared-hash-" + name;
    FileSystemUtils.writeContent(markerFile, UTF_8, predeclaredInputHash + "\n");
    repoContentsCache.addToCache(
        RepositoryName.create(name),
        repoDir,
        markerFile,
        predeclaredInputHash,
        /* movesToLocalCache= */ false,
        events);
  }

  private Path repoDir(String name) {
    return overlay.getPath(EXTERNAL_ROOT.getChild(name));
  }
}
