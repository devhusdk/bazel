// Copyright 2025 The Bazel Authors. All rights reserved.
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
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.common.util.concurrent.Futures.transformAsync;
import static com.google.common.util.concurrent.Futures.whenAllSucceed;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.devtools.build.lib.remote.util.Utils.getFromFuture;
import static com.google.devtools.build.lib.remote.util.Utils.waitForBulkTransfer;
import static com.google.devtools.build.lib.unsafe.StringUnsafe.getInternalStringBytes;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

import build.bazel.remote.execution.v2.Action;
import build.bazel.remote.execution.v2.ActionResult;
import build.bazel.remote.execution.v2.Command;
import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.OutputDirectory;
import build.bazel.remote.execution.v2.OutputFile;
import build.bazel.remote.execution.v2.Platform;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.base.Throwables;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.AsyncCallable;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ExecException;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.bazel.repository.DigestWriter;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.exec.SpawnRunner;
import com.google.devtools.build.lib.remote.RemoteRequestLimiter.Priority;
import com.google.devtools.build.lib.remote.Retrier.CircuitBreakerException;
import com.google.devtools.build.lib.remote.common.CacheNotFoundException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext.CachePolicy;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient.ActionKey;
import com.google.devtools.build.lib.remote.common.RemoteCacheClient.Blob;
import com.google.devtools.build.lib.remote.common.RemotePathResolver;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.TracingMetadataUtils;
import com.google.devtools.build.lib.rules.repository.RepoRecordedInput;
import com.google.devtools.build.lib.runtime.RemoteRepoContentsCache;
import com.google.devtools.build.lib.unsafe.StringUnsafe;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;

/**
 * A cache for the contents of external repositories that is backed by an ordinary remote cache.
 *
 * <p>Upon a cache hit, the metadata of the files comprising the repository is downloaded and
 * injected into a {@link RemoteExternalOverlayFileSystem}. Downloads of file contents only occur
 * when Bazel needs to read a file (e.g., a BUILD or .bzl file) or if a file is an input to an
 * action executed locally. This can save both time taken to execute repo rules and compute file
 * digests and disk space required to store the contents of external repositories.
 *
 * <p>Repositories are cached as AC entries for a synthetic command with a special hash as the salt.
 * The contents are represented as an output file for the marker file and an output directory for
 * the contents.
 *
 * <p>If a repo rule does not record any {@link RepoRecordedInput}s during its execution, this hash
 * is just the predeclared inputs hash {@link DigestWriter}. Otherwise, the AC entry for the
 * predeclared inputs hash will be an intermediate entry that lists one or more sets of {@link
 * RepoRecordedInput}s that a previously cached repo consumed during the evaluation of its rule. The
 * cache requests the current values of these inputs and computes the next hash to look up by a
 * rolling construction that combines the previous hash with the string representations of the
 * {@link RepoRecordedInput.WithValue}. This process is repeated until a final entry with the repo
 * contents is found or no matching entry exists.
 *
 * <p>By representing repos with recorded inputs as DAGs of AC entries, lookups are efficient (they
 * don't scale with the number of cached repos per predeclared inputs hash) and regular LRU eviction
 * policies remain effective for the most part. If a repo rule often requests different inputs even
 * with the same predeclared inputs hash and previously requested inputs and values, it could result
 * in large action results that grow over time. This is considered an acceptable trade-off for
 * simplicity for now and could be mitigated in the future by an explicit GC mechanism such as
 * "least recently added" eviction when the size of action result exceeds a certain threshold.
 */
public final class RemoteRepoContentsCacheImpl implements RemoteRepoContentsCache {
  // Salts all cache keys; change it whenever previously cached entries may no longer be valid.
  private static final UUID GUID = UUID.fromString("5ab0ac92-9cd5-4d8a-ae69-efde245bef88");
  private static final String MARKER_FILE_PATH = ".recorded_inputs";
  private static final String REPO_DIRECTORY_PATH = "repo_contents";
  private static final Splitter SPLIT_ON_SPACE = Splitter.on(' ');
  private static final Splitter SPLIT_ON_NEWLINE = Splitter.on('\n').omitEmptyStrings();

  private static final Command COMMAND =
      Command.newBuilder()
          // A unique but nonsensical command that is valid on all platforms. It is never executed,
          // but should pass all checks that an RE backend may apply to commands.
          .addArguments(GUID.toString())
          .addOutputPaths(MARKER_FILE_PATH)
          .addOutputPaths(REPO_DIRECTORY_PATH)
          .addOutputFiles(MARKER_FILE_PATH)
          .addOutputDirectories(REPO_DIRECTORY_PATH)
          .setPlatform(Platform.getDefaultInstance())
          .build();
  private static final ByteString COMMAND_BYTES = COMMAND.toByteString();
  private static final Directory INPUT_ROOT = Directory.getDefaultInstance();

  private final BlazeDirectories directories;
  private final CombinedCache cache;
  private final String buildRequestId;
  private final String commandId;
  private final boolean acceptCached;
  private final boolean uploadLocalResults;
  private final boolean verboseFailures;
  private final boolean canFindMissingBlobs;
  private final Duration remoteTimeout;
  private final ScheduledExecutorService timeoutScheduler;
  private final RemoteRequestLimiter requests;
  private final Duration remoteCacheTtl;
  private final String cacheId;
  private final Action baseAction;
  private final Digest commandDigest;

  /**
   * Set once a lookup or upload finds the remote cache unreachable. From then on, lookups are
   * treated as misses and uploads are skipped, so that every repo fetched in this command doesn't
   * wait for {@code --remote_timeout} again. A new instance is created for every command, so the
   * next command tries the remote cache again.
   */
  private final AtomicBoolean unreachable = new AtomicBoolean();

  /**
   * The request that checks whether the remote cache answers, sent once per command before the
   * first stored hit is used, as using one doesn't contact the remote cache otherwise.
   */
  private final AtomicReference<ListenableFuture<ImmutableSet<Digest>>> reachabilityProbe =
      new AtomicReference<>();

  /**
   * The stored hits read in this command by predeclared inputs hash, so that a Skyframe restart of
   * a lookup doesn't read and parse them again.
   */
  private final ConcurrentHashMap<String, ImmutableMap<String, StoredHit>> storedHits =
      new ConcurrentHashMap<>();

  public RemoteRepoContentsCacheImpl(
      BlazeDirectories directories,
      CombinedCache cache,
      String buildRequestId,
      String commandId,
      boolean acceptCached,
      boolean uploadLocalResults,
      boolean verboseFailures,
      boolean canFindMissingBlobs,
      Duration remoteTimeout,
      ScheduledExecutorService timeoutScheduler,
      int maxConnections,
      Duration remoteCacheTtl,
      String cacheId) {
    this.directories = directories;
    this.cache = cache;
    this.buildRequestId = buildRequestId;
    this.commandId = commandId;
    this.acceptCached = acceptCached;
    this.uploadLocalResults = uploadLocalResults;
    this.verboseFailures = verboseFailures;
    this.canFindMissingBlobs = canFindMissingBlobs;
    this.remoteTimeout = remoteTimeout;
    this.timeoutScheduler = timeoutScheduler;
    // Lookups give up their Skyframe thread while they wait, so the limit is all that keeps them
    // from queueing inside the cache client, where --remote_timeout would already run, and from
    // holding the contents of many repos at once. Uploads share the limit, so that all requests
    // together stay within --remote_max_connections. An upload waits on its Skyframe thread, which
    // can't deadlock: a request in flight never waits for a Skyframe thread to complete.
    var sendThreads = Thread.ofVirtual().name("remote-repo-contents-cache-", 0).factory();
    this.requests =
        new RemoteRequestLimiter(maxConnections, command -> sendThreads.newThread(command).start());
    this.remoteCacheTtl = remoteCacheTtl;
    this.cacheId = cacheId;
    this.baseAction =
        Action.newBuilder()
            .setCommandDigest(cache.digestUtil().compute(COMMAND))
            .setInputRootDigest(cache.digestUtil().compute(INPUT_ROOT))
            .setPlatform(Platform.getDefaultInstance())
            .build();
    this.commandDigest = cache.digestUtil().compute(COMMAND);
  }

  @Override
  public void addToCache(
      RepositoryName repoName,
      Path fetchedRepoDir,
      Path fetchedRepoMarkerFile,
      String predeclaredInputHash,
      boolean movesToLocalCache,
      ExtendedEventHandler reporter)
      throws InterruptedException {
    if (!(fetchedRepoDir.getFileSystem() instanceof RemoteExternalOverlayFileSystem remoteFs)
        || unreachable.get()) {
      return;
    }
    var context = buildContext(repoName, CacheOp.UPLOAD);
    if (!context.getWriteCachePolicy().allowRemoteCache()) {
      return;
    }
    List<RepoRecordedInput.WithValue> recordedInputValues;
    String markerFileContent;
    try {
      markerFileContent = FileSystemUtils.readContent(fetchedRepoMarkerFile, ISO_8859_1);
      var maybeRecordedInputValues =
          DigestWriter.readMarkerFile(markerFileContent, predeclaredInputHash);
      if (maybeRecordedInputValues.isEmpty()) {
        return;
      }
      recordedInputValues = maybeRecordedInputValues.get();
    } catch (IOException e) {
      reporter.handle(
          Event.warn(
              "Failed to read marker file for repo %s, skipping: %s"
                  .formatted(repoName, maybeGetStackTrace(e))));
      return;
    }
    try {
      // TODO: Consider uploading asynchronously.
      var finalHash =
          uploadIntermediateActionResults(context, predeclaredInputHash, recordedInputValues);
      var action = buildAction(finalHash);
      var actionKey = new ActionKey(cache.digestUtil().compute(action));
      var remotePathResolver = new RepoRemotePathResolver(fetchedRepoMarkerFile, fetchedRepoDir);
      var manifest =
          UploadManifest.create(
              cache.getRemoteCacheCapabilities(),
              cache.digestUtil(),
              remotePathResolver,
              actionKey,
              action,
              COMMAND,
              ImmutableList.of(fetchedRepoMarkerFile, fetchedRepoDir),
              /* outErr= */ null,
              /* exitCode= */ 0,
              /* startTime= */ Instant.now(),
              /* wallTimeInMs= */ 0,
              /* preserveExecutableBit= */ true);
      var result =
          manifest.upload(context, cache, reporter, /* force= */ false, this::sendUploadRequest);
      // Relative repository-root symlinks have no directory Tree to install. A repo served from
      // memory can't be renamed into the local repo contents cache, only copied file by file.
      if (movesToLocalCache || result.getOutputDirectoriesCount() != 1) {
        return;
      }
      remoteFs.injectUploadedRepo(
          repoName,
          manifest.getDirectoryTree(result.getOutputDirectories(0).getTreeDigest()),
          markerFileContent);
    } catch (ExecException | IOException e) {
      throwIfInterrupted(e);
      String unreachableNote = maybeMarkUnreachable(e);
      if (unreachableNote.isEmpty() && isUnreachable(e)) {
        return;
      }
      reporter.handle(
          Event.warn(
              "Failed to upload repo contents to remote cache for repo %s: %s%s"
                  .formatted(repoName, maybeGetStackTrace(e), unreachableNote)));
    }
  }

  @Override
  public boolean isUnreachable() {
    return unreachable.get();
  }

  @Override
  public boolean lookupCache(
      RepositoryName repoName,
      Path repoDir,
      String predeclaredInputHash,
      SkyFunction.Environment env,
      @Nullable LocalHitStore localHits)
      throws IOException, InterruptedException {
    if (unreachable.get()) {
      return false;
    }
    try {
      // Without a request that tells whether the remote cache answers, as for an HTTP cache, a
      // stored hit can't be used safely, so none is stored or used.
      return doLookupCache(
          repoName, repoDir, predeclaredInputHash, env, canFindMissingBlobs ? localHits : null);
    } catch (IOException e) {
      throwIfInterrupted(e);
      String unreachableNote = maybeMarkUnreachable(e);
      if (unreachableNote.isEmpty() && isUnreachable(e)) {
        return false;
      }
      throw new IOException(
          "Failed to look up repo %s in the remote repo contents cache: %s%s"
              .formatted(repoName, maybeGetStackTrace(e), unreachableNote),
          e);
    }
  }

  private boolean doLookupCache(
      RepositoryName repoName,
      Path repoDir,
      String predeclaredInputHash,
      SkyFunction.Environment env,
      @Nullable LocalHitStore localHits)
      throws IOException, InterruptedException {
    if (!(repoDir.getFileSystem() instanceof RemoteExternalOverlayFileSystem remoteFs)) {
      return false;
    }

    var context = buildContext(repoName, CacheOp.DOWNLOAD);
    if (!context.getReadCachePolicy().allowRemoteCache()) {
      return false;
    }
    var inMemoryMarkerFile = remoteFs.getInMemoryMarkerFile(repoName);
    if (inMemoryMarkerFile != null) {
      var inMemoryRecordedInputs =
          DigestWriter.readMarkerFile(inMemoryMarkerFile, predeclaredInputHash);
      if (inMemoryRecordedInputs.isPresent()) {
        var outdatedReason =
            RepoRecordedInput.isAnyValueOutdated(env, directories, inMemoryRecordedInputs.get());
        if (env.valuesMissing()) {
          return false;
        }
        if (outdatedReason.isEmpty()) {
          return true;
        }
      }
    }
    if (remoteFs.isRemoteUnreachable()) {
      // A read from an in-memory repo found the remote cache unreachable in an earlier attempt of
      // this command, which was retried to fetch the repos instead.
      unreachable.set(true);
      return false;
    }
    if (localHits != null) {
      var storedHitsByKey = readStoredHits(localHits, predeclaredInputHash);
      for (var keyAndStored : storedHitsByKey.entrySet()) {
        var stored = keyAndStored.getValue();
        // The blobs of a stored hit are only known to exist in the cache it was looked up in, and
        // only until the TTL that started with that lookup ends, as for a repo kept in memory. The
        // TTL of this server applies if it is shorter than that of the server that stored the hit.
        var expiration = stored.lookedUp().plus(remoteCacheTtl);
        if (stored.expiration().isBefore(expiration)) {
          expiration = stored.expiration();
        }
        if (!stored.cacheId().equals(storedHitCacheId()) || !Instant.now().isBefore(expiration)) {
          continue;
        }
        var storedRecordedInputs =
            DigestWriter.readMarkerFile(stored.markerFile(), predeclaredInputHash);
        if (storedRecordedInputs.isEmpty()) {
          continue;
        }
        var outdatedReason =
            RepoRecordedInput.isAnyValueOutdated(env, directories, storedRecordedInputs.get());
        if (env.valuesMissing()) {
          return false;
        }
        if (outdatedReason.isPresent()) {
          continue;
        }
        checkReachable(env, context);
        var record = storedHitRecord(localHits, predeclaredInputHash, keyAndStored.getKey());
        if (remoteFs.injectRemoteRepo(
            repoName,
            stored.tree(),
            stored.markerFile(),
            expiration,
            stored.contents(),
            /* prefetchedContents= */ null,
            record,
            prefetchStarter(env))) {
          return true;
        }
        // The remote cache has lost blobs of the repo, which the lookup below finds as well.
        record.delete();
      }
    }
    // Taken before the remote cache confirms that it holds the blobs, so the TTL ends no later than
    // the one the remote cache guarantees.
    var lookedUp = Instant.now();
    var expiration = lookedUp.plus(remoteCacheTtl);
    var finalEntry = fetchFinalCacheEntry(env, context, predeclaredInputHash);
    if (env.valuesMissing() || finalEntry == null) {
      return false;
    }

    ListenableFuture<byte[]> markerFileContentFuture;
    var markerFile = finalEntry.markerFile();
    // Inlining is an optional feature, so we have to be prepared to download the marker file.
    if (markerFile.getContents().isEmpty()) {
      markerFileContentFuture =
          withRemoteTimeout(
              Priority.HIGH,
              () ->
                  cache.downloadBlob(
                      context, MARKER_FILE_PATH, /* execPath= */ null, markerFile.getDigest()));
    } else {
      markerFileContentFuture = immediateFuture(markerFile.getContents().toByteArray());
    }
    var repoDirectory = finalEntry.repoDirectory();
    var repoDirectoryContentFuture =
        transformAsync(
            withRemoteTimeout(
                Priority.HIGH,
                () ->
                    cache.downloadBlobAsByteString(
                        context,
                        REPO_DIRECTORY_PATH,
                        /* execPath= */ null,
                        repoDirectory.getTreeDigest())),
            (treeBytes) -> immediateFuture(Tree.parseFrom(treeBytes)),
            directExecutor());
    releaseThreadUntilDone(env, markerFileContentFuture, repoDirectoryContentFuture);
    waitForBulkTransfer(ImmutableList.of(markerFileContentFuture, repoDirectoryContentFuture));

    String markerFileContent = new String(markerFileContentFuture.resultNow(), ISO_8859_1);
    var maybeRecordedInputs = DigestWriter.readMarkerFile(markerFileContent, predeclaredInputHash);
    if (maybeRecordedInputs.isEmpty()) {
      return false;
    }
    var outdatedReason =
        RepoRecordedInput.isAnyValueOutdated(env, directories, maybeRecordedInputs.get());
    if (env.valuesMissing() || outdatedReason.isPresent()) {
      env.getListener()
          .handle(
              Event.warn(
                  "Unexpectedly outdated cached repo %s: %s"
                      .formatted(repoName, outdatedReason.orElse("unknown reason"))));
      return false;
    }

    Tree repoContents = repoDirectoryContentFuture.resultNow();
    if (canFindMissingBlobs) {
      var missingDigestsFuture =
          withRemoteTimeout(
              Priority.HIGH,
              () -> cache.findMissingDigests(context, getFileDigests(repoContents)));
      releaseThreadUntilDone(env, missingDigestsFuture);
      if (!getFromFuture(missingDigestsFuture).isEmpty()) {
        // The remote cache has lost files of the repo. Materializing the repo, e.g. when another
        // repo rule uses one of its files by path, can't recover from that
        // (https://github.com/bazelbuild/bazel/issues/30218), so treat this as a cache miss.
        // Fetching the repo uploads the lost files again.
        return false;
      }
    }

    var prefetchedContents = localHits == null ? null : new LinkedHashMap<Digest, byte[]>();
    var key = cache.digestUtil().compute(markerFileContent.getBytes(ISO_8859_1)).getHash();
    if (!remoteFs.injectRemoteRepo(
        repoName,
        repoContents,
        markerFileContent,
        expiration,
        ImmutableMap.of(),
        prefetchedContents,
        localHits == null ? null : storedHitRecord(localHits, predeclaredInputHash, key),
        prefetchStarter(env))) {
      return false;
    }
    if (localHits != null) {
      var stored =
          new StoredHit(
              storedHitCacheId(),
              lookedUp,
              expiration,
              markerFileContent,
              repoContents,
              ImmutableMap.copyOf(prefetchedContents));
      try {
        storedHits.remove(predeclaredInputHash);
        localHits.write(predeclaredInputHash, key, stored.serialize());
      } catch (IOException e) {
        // Only a later lookup in another server or output base gets slower.
        env.getListener()
            .handle(
                Event.warn(
                    "Failed to store the remote repo contents cache hit for %s locally: %s"
                        .formatted(repoName, e.getMessage())));
      }
    }
    return true;
  }

  /** Returns the stored hits for the given hash that can be parsed, by key. */
  private ImmutableMap<String, StoredHit> readStoredHits(
      LocalHitStore localHits, String predeclaredInputHash) {
    var cached = storedHits.get(predeclaredInputHash);
    if (cached != null) {
      return cached;
    }
    var parsed = ImmutableMap.<String, StoredHit>builder();
    for (var keyAndBytes : localHits.read(predeclaredInputHash).entrySet()) {
      var stored = StoredHit.parse(keyAndBytes.getValue());
      if (stored != null) {
        parsed.put(keyAndBytes.getKey(), stored);
      }
    }
    var result = parsed.buildOrThrow();
    storedHits.put(predeclaredInputHash, result);
    return result;
  }

  /**
   * Throws if the remote cache doesn't answer within {@code --remote_timeout}, which a lookup that
   * uses a stored hit wouldn't notice otherwise. Only whether it answers matters, not the answer.
   */
  private void checkReachable(SkyFunction.Environment env, RemoteActionExecutionContext context)
      throws IOException, InterruptedException {
    var probe = reachabilityProbe.get();
    if (probe == null) {
      var newProbe = SettableFuture.<ImmutableSet<Digest>>create();
      if (reachabilityProbe.compareAndSet(null, newProbe)) {
        newProbe.setFuture(
            withRemoteTimeout(
                Priority.HIGH,
                () -> cache.findMissingDigests(context, ImmutableList.of(commandDigest))));
      }
      probe = reachabilityProbe.get();
    }
    // Lookups of other repos wait for the same probe, which an interrupt of this one keeps.
    releaseThreadUntilDone(env, Futures.nonCancellationPropagating(probe));
    var unused = getFromFuture(probe, /* cancelOnInterrupt= */ false);
  }

  /**
   * Returns the stored hit with the given key, which adds the contents of the files read from an
   * in-memory repo to it, so that another server or output base that injects the repo from it
   * doesn't download them again.
   */
  private RemoteExternalOverlayFileSystem.StoredHitRecord storedHitRecord(
      LocalHitStore localHits, String predeclaredInputHash, String key) {
    return new LocalStoredHitRecord(
        localHits, predeclaredInputHash, key, new WeakReference<>(storedHits));
  }

  /**
   * Outlives the command, as the in-memory repo it records does, so it must not hold this cache,
   * which keeps the command's remote cache client and reporter alive. The parsed stored hits of
   * the command are only held weakly, as only that command reads them.
   */
  private record LocalStoredHitRecord(
      LocalHitStore localHits,
      String predeclaredInputHash,
      String key,
      WeakReference<ConcurrentHashMap<String, ImmutableMap<String, StoredHit>>> parsedHits)
      implements RemoteExternalOverlayFileSystem.StoredHitRecord {
    @Override
    public void addContents(Map<Digest, byte[]> readContents) throws IOException {
      forgetParsedHits();
      localHits.update(
          predeclaredInputHash,
          key,
          storedBytes -> {
            // A copy that can't be read stays as it is. The repo is then looked up in the
            // remote cache again, which stores a new hit.
            var stored = StoredHit.parse(storedBytes);
            if (stored == null) {
              return null;
            }
            var contents = new LinkedHashMap<>(stored.contents());
            readContents.forEach(contents::putIfAbsent);
            return new StoredHit(
                    stored.cacheId(),
                    stored.lookedUp(),
                    stored.expiration(),
                    stored.markerFile(),
                    stored.tree(),
                    ImmutableMap.copyOf(contents))
                .serialize();
          });
    }

    @Override
    public void delete() throws IOException {
      forgetParsedHits();
      localHits.delete(predeclaredInputHash, key);
    }

    private void forgetParsedHits() {
      var hits = parsedHits.get();
      if (hits != null) {
        hits.remove(predeclaredInputHash);
      }
    }
  }

  /**
   * Identifies the remote cache of a stored hit. Unlike a repo kept in memory, a stored hit
   * outlives the server, and so a change of the digest function, which is a startup option.
   */
  private String storedHitCacheId() {
    return cacheId + "\n" + cache.digestUtil().getDigestFunction();
  }

  /**
   * A hit of the remote cache as stored locally: the marker file and the tree of the repo, the
   * contents of the files that injecting it prefetches and of those that Bazel read later by their
   * digest, when the remote cache was asked for it and when its blobs may expire. The contents are
   * only checked against their digest when used.
   */
  private record StoredHit(
      String cacheId,
      Instant lookedUp,
      Instant expiration,
      String markerFile,
      Tree tree,
      ImmutableMap<Digest, byte[]> contents) {
    private static final int FORMAT_VERSION = 2;

    byte[] serialize() {
      var bytes = new ByteArrayOutputStream();
      try (var out = new DataOutputStream(bytes)) {
        out.writeInt(FORMAT_VERSION);
        writeBytes(out, cacheId.getBytes(UTF_8));
        out.writeLong(lookedUp.toEpochMilli());
        out.writeLong(expiration.toEpochMilli());
        writeBytes(out, markerFile.getBytes(ISO_8859_1));
        writeBytes(out, tree.toByteArray());
        out.writeInt(contents.size());
        for (var digestAndContents : contents.entrySet()) {
          writeBytes(out, digestAndContents.getKey().getHash().getBytes(ISO_8859_1));
          out.writeLong(digestAndContents.getKey().getSizeBytes());
          writeBytes(out, digestAndContents.getValue());
        }
      } catch (IOException e) {
        throw new IllegalStateException("ByteArrayOutputStream is not expected to throw", e);
      }
      return bytes.toByteArray();
    }

    /** Returns null for a stored hit of another format, or one that is cut short. */
    @Nullable
    static StoredHit parse(byte[] bytes) {
      try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
        if (in.readInt() != FORMAT_VERSION) {
          return null;
        }
        var cacheId = new String(readBytes(in), UTF_8);
        var lookedUp = Instant.ofEpochMilli(in.readLong());
        var expiration = Instant.ofEpochMilli(in.readLong());
        var markerFile = new String(readBytes(in), ISO_8859_1);
        var tree = Tree.parseFrom(readBytes(in));
        int count = in.readInt();
        if (count < 0) {
          return null;
        }
        var contents = ImmutableMap.<Digest, byte[]>builderWithExpectedSize(count);
        for (int i = 0; i < count; i++) {
          var hash = new String(readBytes(in), ISO_8859_1);
          var digest = DigestUtil.buildDigest(hash, in.readLong());
          contents.put(digest, readBytes(in));
        }
        if (in.available() != 0) {
          return null;
        }
        return new StoredHit(
            cacheId, lookedUp, expiration, markerFile, tree, contents.buildKeepingLast());
      } catch (IOException e) {
        return null;
      }
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
      out.writeInt(bytes.length);
      out.write(bytes);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
      int length = in.readInt();
      if (length < 0 || length > in.available()) {
        throw new EOFException();
      }
      return in.readNBytes(length);
    }
  }

  /** Returns the digests of the files in the given tree that would have to be downloaded. */
  private static ImmutableSet<Digest> getFileDigests(Tree tree) {
    var digests = ImmutableSet.<Digest>builder();
    addFileDigests(tree.getRoot(), digests);
    for (Directory directory : tree.getChildrenList()) {
      addFileDigests(directory, digests);
    }
    return digests.build();
  }

  private static void addFileDigests(Directory directory, ImmutableSet.Builder<Digest> digests) {
    for (FileNode file : directory.getFilesList()) {
      // Empty files are never downloaded.
      if (file.getDigest().getSizeBytes() > 0) {
        digests.add(file.getDigest());
      }
    }
  }

  private enum CacheOp {
    DOWNLOAD,
    UPLOAD,
  }

  private RemoteActionExecutionContext buildContext(RepositoryName repoName, CacheOp cacheOp) {
    var metadata =
        TracingMetadataUtils.buildMetadata(
            buildRequestId, commandId, repoName.getName(), /* actionMetadata= */ null);
    // Don't upload local repo contents to the disk cache as the (local) `--repo_contents_cache` is
    // a better alternative for local caching. Do write through the disk cache for downloads from
    // the remote cache to speed up future usage.
    return RemoteActionExecutionContext.create(metadata)
        .withReadCachePolicy(acceptCached ? CachePolicy.ANY_CACHE : CachePolicy.NO_CACHE)
        .withWriteCachePolicy(
            switch (cacheOp) {
              case DOWNLOAD -> CachePolicy.ANY_CACHE;
              case UPLOAD ->
                  uploadLocalResults ? CachePolicy.REMOTE_CACHE_ONLY : CachePolicy.NO_CACHE;
            });
  }

  private Action buildAction(String inputHash) {
    // We choose to embed the hash into the salt simply because that results in a constant Command
    // message.
    return baseAction.toBuilder()
        .setSalt(ByteString.copyFrom(StringUnsafe.getByteArray(inputHash)))
        .build();
  }

  /**
   * Uploads the intermediate action results representing the inputs recorded at runtime and returns
   * the input hash to use for the final action result.
   */
  private String uploadIntermediateActionResults(
      RemoteActionExecutionContext context,
      String predeclaredInputHash,
      List<RepoRecordedInput.WithValue> recordedInputValues)
      throws IOException, InterruptedException {
    // The command is shared by all action results and small enough that FindMissingBlobs is not
    // worthwhile. The REAPI spec requires the command to be uploaded before an action result that
    // references it.
    waitForBulkTransfer(
        ImmutableSet.of(
            withRemoteTimeout(
                Priority.LOW,
                () ->
                    cache.uploadBlob(
                        context,
                        commandDigest,
                        (Blob) COMMAND_BYTES::newInput,
                        /* force= */ false))));

    String rollingHash = predeclaredInputHash;
    var batches = RepoRecordedInput.WithValue.splitIntoBatches(recordedInputValues);
    var futures = new ArrayList<ListenableFuture<Void>>(batches.size());
    for (var batch : batches) {
      futures.add(
          addToActionResult(
              context,
              buildAction(rollingHash),
              Collections2.transform(batch, RepoRecordedInput.WithValue::input)));
      for (var recordedInputValue : batch) {
        rollingHash =
            rollForwardHash(rollingHash, recordedInputValue.input(), recordedInputValue.value());
      }
    }
    waitForBulkTransfer(futures);
    return rollingHash;
  }

  /**
   * Adds the given set of recorded inputs as one of the alternative paths to the action result for
   * the given action, if not already present.
   *
   * <p>Most repo rule evaluations with a fixed previous batch of hashes (in particular, the same
   * predeclared inputs hash) will request a fixed set of inputs in the next batch. Thus, most
   * intermediate action results will only contain a single set of recorded inputs.
   */
  private ListenableFuture<Void> addToActionResult(
      RemoteActionExecutionContext context,
      Action action,
      Collection<RepoRecordedInput> newInputs) {
    var actionKey = cache.digestUtil().computeActionKey(action);
    var currentInputsFuture =
        Futures.transformAsync(
            withRemoteTimeout(
                Priority.LOW,
                () ->
                    cache.downloadActionResultAsync(
                        context, actionKey, /* inlineOutErr= */ true, ImmutableSet.of())),
            (currentResult) -> {
              if (currentResult == null || !hasStdout(currentResult.actionResult())) {
                return immediateFuture("");
              }
              // A cache may evict the stdout blob while it still serves the action result.
              // Overwriting the result is then the only way to make the entry usable again.
              return Futures.catching(
                  fetchStdout(context, currentResult.actionResult()),
                  CacheNotFoundException.class,
                  e -> "",
                  directExecutor());
            },
            directExecutor());
    return Futures.transformAsync(
        currentInputsFuture,
        currentInputsString -> {
          // RepoRecordedInput.toString() is guaranteed to return a string that doesn't contain
          // spaces or newlines. We can thus safely use spaces to separate inputs within a batch
          // and newlines to separate different batches.
          var newInputString =
              newInputs.stream().map(RepoRecordedInput::toString).collect(joining(" "));
          if (SPLIT_ON_NEWLINE
              .splitToStream(currentInputsString)
              .anyMatch(newInputString::equals)) {
            // The current batch of inputs is already present, no need to update the action result.
            return immediateFuture(null);
          }
          // Add the new inputs to the top so that the most recently added inputs stay at the top.
          // This could be used to implement a simple "least recently added" eviction strategy in
          // the future in case the size of action results becomes a concern.
          //
          // Note that this update is inherently racy: multiple clients may add inputs concurrently,
          // resulting in some added inputs being lost since the REAPI does not provide a way to
          // update action results atomically. However, since different batches of inputs are
          // already rare and them being added concurrently even more so, the temporary loss of a
          // cache entry is an acceptable trade-off for simplicity.
          var newInputsString = newInputString + '\n' + currentInputsString;
          var stdoutBytes = getInternalStringBytes(newInputsString);
          var stdoutDigest = cache.digestUtil().compute(stdoutBytes);
          var actionResult =
              ActionResult.newBuilder().setExitCode(0).setStdoutDigest(stdoutDigest).build();
          return whenAllSucceed(
                  withRemoteTimeout(
                      Priority.LOW,
                      () ->
                          cache.uploadBlob(
                              context,
                              actionKey.digest(),
                              (Blob) action.toByteString()::newInput,
                              /* force= */ false)),
                  withRemoteTimeout(
                      Priority.LOW,
                      () ->
                          cache.uploadBlob(
                              context,
                              stdoutDigest,
                              (Blob) ByteString.copyFrom(stdoutBytes)::newInput,
                              /* force= */ false)))
              .callAsync(
                  () ->
                      withRemoteTimeout(
                          Priority.LOW,
                          () -> cache.uploadActionResult(context, actionKey, actionResult)),
                  directExecutor());
        },
        directExecutor());
  }

  /** Represents a single AC entry in the internal format used by the remote repo contents cache. */
  private sealed interface CacheEntry {
    /**
     * A final cache entry containing the contents of a repository.
     *
     * <p>Represented as an ActionResult with one output directory and one output file.
     *
     * @param repoDirectory the contents of the repository directory
     * @param markerFile the contents of the repository's marker file
     */
    record Final(OutputDirectory repoDirectory, OutputFile markerFile) implements CacheEntry {}

    /**
     * An intermediate cache entry that points to the keys of any number of further AC entries,
     * which can themselves be intermediate or final entries. The remote repo contents cache will
     * try them in order.
     *
     * @param nextInputHashes the keys under which the next AC entries should be looked up
     */
    record Intermediate(ImmutableList<String> nextInputHashes) implements CacheEntry {}

    /**
     * The cache entry didn't match any of the formats expected by this version of the remote repo
     * contents cache for the given human-readable reason.
     */
    record Invalid(String reason) implements CacheEntry {}
  }

  /**
   * Fetches a final cache entry for the given predeclared input hash by recursively following
   * intermediate entries if needed or returns null if no final entry could be found or a Skyframe
   * restart is needed.
   */
  @Nullable
  private CacheEntry.Final fetchFinalCacheEntry(
      SkyFunction.Environment env,
      RemoteActionExecutionContext context,
      String predeclaredInputHash)
      throws IOException, InterruptedException {
    var currentHashes = ImmutableList.of(predeclaredInputHash);
    while (!currentHashes.isEmpty()) {
      var nextHashes = ImmutableList.<String>builder();
      for (var hash : currentHashes) {
        switch (fetchCacheEntry(env, context, hash)) {
          case CacheEntry.Final finalEntry -> {
            return finalEntry;
          }
          case CacheEntry.Intermediate(ImmutableList<String> nextInputHashes) ->
              nextHashes.addAll(nextInputHashes);
          case CacheEntry.Invalid(String reason) -> env.getListener().handle(Event.warn(reason));
          case null -> {
            // Keep checking hashes to batch missing values in fewer restarts.
            Preconditions.checkState(env.valuesMissing());
          }
        }
      }
      if (env.valuesMissing()) {
        return null;
      }
      currentHashes = nextHashes.build();
    }
    return null;
  }

  // Returns null if and only if values are missing.
  @Nullable
  private CacheEntry fetchCacheEntry(
      SkyFunction.Environment env, RemoteActionExecutionContext context, String inputHash)
      throws IOException, InterruptedException {
    var actionKey = new ActionKey(cache.digestUtil().compute(buildAction(inputHash)));
    // The marker file is read right after and thus requested to be inlined. If the action result
    // is an intermediate node, the full result will be contained in the stdout, which should thus
    // also be inlined.
    var cachedActionResultFuture =
        withRemoteTimeout(
            Priority.NORMAL,
            () ->
                cache.downloadActionResultAsync(
                    context,
                    actionKey,
                    /* inlineOutErr= */ true,
                    ImmutableSet.of(MARKER_FILE_PATH)));
    releaseThreadUntilDone(env, cachedActionResultFuture);
    var cachedActionResult = getFromFuture(cachedActionResultFuture);
    if (cachedActionResult == null) {
      return new CacheEntry.Intermediate(ImmutableList.of());
    }
    var actionResult = cachedActionResult.actionResult();

    if (actionResult.getExitCode() != 0) {
      return new CacheEntry.Invalid(
          "Unexpected exit code in action result for remotely cached repo %s:\n%s"
              .formatted(context.getRequestMetadata().getActionId(), actionResult));
    }
    if (actionResult.getOutputFilesCount() == 1
        && actionResult.getOutputDirectoriesCount() == 1
        && actionResult.getOutputSymlinksCount() == 0) {
      return new CacheEntry.Final(
          actionResult.getOutputDirectories(0), actionResult.getOutputFiles(0));
    }
    if (!(actionResult.getOutputFilesCount() == 0
        && actionResult.getOutputDirectoriesCount() == 0
        && actionResult.getOutputSymlinksCount() == 0
        && hasStdout(actionResult))) {
      return new CacheEntry.Invalid(
          "Unexpected intermediate action result for remotely cached repo %s:\n%s"
              .formatted(context.getRequestMetadata().getActionId(), actionResult));
    }
    var stdoutFuture = fetchStdout(context, actionResult);
    releaseThreadUntilDone(env, stdoutFuture);
    waitForBulkTransfer(ImmutableList.of(stdoutFuture));

    // The action result's stdout contains multiple lines, each representing a batch of
    // RepoRecordedInputs separated by spaces. A given batch is valid only if all inputs in the
    // batch are, but separate batches are tried independently.
    var nextInputBatches =
        SPLIT_ON_NEWLINE
            .splitToStream(stdoutFuture.resultNow())
            .map(
                line ->
                    SPLIT_ON_SPACE
                        .splitToStream(line)
                        .map(RepoRecordedInput::parse)
                        .collect(toImmutableList()))
            .collect(toImmutableList());
    var uniqueNextInputs =
        nextInputBatches.stream().flatMap(List::stream).collect(toImmutableSet());
    RepoRecordedInput.prefetch(env, directories, uniqueNextInputs);
    if (env.valuesMissing()) {
      return null;
    }
    var nextHashes = ImmutableList.<String>builder();
    nextBatch:
    for (var batch : nextInputBatches) {
      var rollingHash = inputHash;
      for (var input : batch) {
        var value = input.getValue(env, directories);
        // Values have been prefetched above.
        Preconditions.checkState(!env.valuesMissing());
        if (!(value instanceof RepoRecordedInput.MaybeValue.Valid(String valueString))) {
          continue nextBatch;
        }
        rollingHash = rollForwardHash(rollingHash, input, valueString);
      }
      nextHashes.add(rollingHash);
    }
    return new CacheEntry.Intermediate(nextHashes.build());
  }

  private String rollForwardHash(String hash, RepoRecordedInput input, @Nullable String value) {
    return new Fingerprint()
        .addString(hash)
        .addString(new RepoRecordedInput.WithValue(input, value).toString())
        .hexDigestAndReset();
  }

  /** Returns whether the action result has stdout, inline or in the CAS. */
  private static boolean hasStdout(ActionResult actionResult) {
    return !actionResult.getStdoutRaw().isEmpty()
        || actionResult.getStdoutDigest().getSizeBytes() > 0;
  }

  private ListenableFuture<String> fetchStdout(
      RemoteActionExecutionContext context, ActionResult actionResult) {
    if (!actionResult.getStdoutRaw().isEmpty()) {
      return immediateFuture(
          StringUnsafe.newInstance(actionResult.getStdoutRaw().toByteArray(), StringUnsafe.LATIN1));
    }
    return Futures.transform(
        withRemoteTimeout(
            Priority.NORMAL, () -> cache.downloadBlob(context, actionResult.getStdoutDigest())),
        stdout -> StringUnsafe.newInstance(stdout, StringUnsafe.LATIN1),
        directExecutor());
  }

  /**
   * Prefetches the files of a repo once the requests for them fit within {@code
   * --remote_max_connections}, giving up the Skyframe thread until they are done.
   */
  private RemoteExternalOverlayFileSystem.PrefetchStarter prefetchStarter(
      SkyFunction.Environment env) {
    return (prefetchRequests, prefetch) -> {
      var downloads = requests.submit(Priority.HIGH, prefetchRequests, prefetch);
      releaseThreadUntilDone(env, downloads);
      return downloads;
    };
  }

  /**
   * Lets Skyframe use the current thread for other work until the given futures are done, so that
   * the number of concurrent lookups isn't limited by the number of Skyframe threads. The futures
   * are cancelled if the lookup is interrupted before they are done.
   */
  private static void releaseThreadUntilDone(
      SkyFunction.Environment env, ListenableFuture<?>... futures) throws InterruptedException {
    env.releaseThreadUntilDone(
        Futures.whenAllComplete(futures).call(() -> null, directExecutor()));
  }

  /**
   * Makes the given remote cache call once it fits within {@code --remote_max_connections}, then
   * fails it with {@code DEADLINE_EXCEEDED} and cancels it if it doesn't complete within {@code
   * --remote_timeout}, even if it is stuck before or outside a gRPC call.
   *
   * <p>Calls that finish a lookup that has found its entry use {@link Priority#HIGH}, so that
   * lookups that hold the contents of a repo finish before others start to download theirs. Calls
   * that upload a repo use {@link Priority#LOW}, as for {@link #sendUploadRequest}.
   */
  private <T> ListenableFuture<T> withRemoteTimeout(
      Priority priority, AsyncCallable<T> remoteCall) {
    return requests.submit(priority, 1, () -> failAfterRemoteTimeout(remoteCall.call()));
  }

  /**
   * Sends a request that uploads repo contents once it fits within {@code
   * --remote_max_connections}, with {@link Priority#LOW} so that uploads take at most half of the
   * connections and lookups never wait for them while they use less than the other half.
   *
   * <p>Unlike {@link #withRemoteTimeout}, it doesn't fail the request after {@code
   * --remote_timeout}, as uploading a large file may take longer than that across retries. Each
   * gRPC call still has a deadline of {@code --remote_timeout}.
   */
  private <T> ListenableFuture<T> sendUploadRequest(AsyncCallable<T> request) {
    return requests.submit(Priority.LOW, 1, request);
  }

  private <T> ListenableFuture<T> failAfterRemoteTimeout(ListenableFuture<T> future) {
    return Futures.catchingAsync(
        Futures.withTimeout(future, remoteTimeout, timeoutScheduler),
        TimeoutException.class,
        e -> {
          // Futures.withTimeout fails its future before it cancels the call, so a caller could
          // see the failure while the call still runs.
          future.cancel(true);
          return immediateFailedFuture(
              new IOException(
                  Status.DEADLINE_EXCEEDED
                      .withDescription("no response from the remote cache within --remote_timeout")
                      .asRuntimeException()));
        },
        directExecutor());
  }

  /**
   * Stops using the remote cache for the rest of the command if the given failure shows that it is
   * unreachable and returns a note to append to the warning about the failure, if this call was
   * the one that stopped it.
   */
  private String maybeMarkUnreachable(Exception e) {
    if (isUnreachable(e) && unreachable.compareAndSet(false, true)) {
      return "\nThe remote cache is unreachable, not using the remote repo contents cache for the"
          + " rest of this command.";
    }
    return "";
  }

  private static void throwIfInterrupted(Exception e) throws InterruptedException {
    if (causedByInterrupt(e)) {
      Thread.interrupted();
      var interrupted = new InterruptedException(e.getMessage());
      interrupted.initCause(e);
      throw interrupted;
    }
  }

  private static boolean causedByInterrupt(Throwable e) {
    if (e instanceof ClosedByInterruptException) {
      return true;
    }
    for (Throwable suppressed : e.getSuppressed()) {
      if (causedByInterrupt(suppressed)) {
        return true;
      }
    }
    return e.getCause() != null && causedByInterrupt(e.getCause());
  }

  static boolean isUnreachable(Throwable e) {
    return !causedByInterrupt(e) && causedByUnreachableRemote(e);
  }

  private static boolean causedByUnreachableRemote(Throwable e) {
    // An HTTP cache fails with the exceptions of the connection, which have no gRPC status.
    if (e instanceof CircuitBreakerException
        || e instanceof ConnectException
        || e instanceof NoRouteToHostException
        || e instanceof UnknownHostException
        || e instanceof SocketTimeoutException
        || e instanceof ClosedChannelException
        || RemoteRetrierUtils.causedByStatus(e, Status.Code.UNAVAILABLE)
        || RemoteRetrierUtils.causedByStatus(e, Status.Code.DEADLINE_EXCEEDED)) {
      return true;
    }
    // BulkTransferException reports the failures of its transfers as suppressed exceptions.
    for (Throwable suppressed : e.getSuppressed()) {
      if (causedByUnreachableRemote(suppressed)) {
        return true;
      }
    }
    return e.getCause() != null && causedByUnreachableRemote(e.getCause());
  }

  private String maybeGetStackTrace(Exception e) {
    return verboseFailures ? Throwables.getStackTraceAsString(e) : e.getMessage();
  }

  private record RepoRemotePathResolver(Path fetchedRepoMarkerFile, Path fetchedRepoDir)
      implements RemotePathResolver {

    @Override
    public String localPathToOutputPath(Path path) {
      // Map repo marker file and contents to fixed locations under the fake remote exec root.
      if (path.equals(fetchedRepoMarkerFile)) {
        return MARKER_FILE_PATH;
      }
      if (path.equals(fetchedRepoDir)) {
        return REPO_DIRECTORY_PATH;
      }
      return REPO_DIRECTORY_PATH + "/" + path.relativeTo(fetchedRepoDir).getPathString();
    }

    @Override
    public String localPathToOutputPath(PathFragment execPath) {
      throw new UnsupportedOperationException("Not used");
    }

    @Override
    public PathFragment getWorkingDirectory() {
      throw new UnsupportedOperationException("Not used");
    }

    @Override
    public Path outputPathToLocalPath(String outputPath) {
      throw new UnsupportedOperationException("Not used");
    }

    @Override
    public PathFragment localPathToExecPath(PathFragment localPath) {
      throw new UnsupportedOperationException("Not used");
    }

    @Override
    public SortedMap<PathFragment, ActionInput> getInputMapping(
        SpawnRunner.SpawnExecutionContext context, boolean willAccessRepeatedly) {
      throw new UnsupportedOperationException("Not used");
    }
  }
}
