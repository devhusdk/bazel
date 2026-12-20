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

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.devtools.build.lib.remote.util.Utils.getFromFuture;
import static com.google.devtools.build.lib.remote.util.Utils.waitForBulkTransfer;
import static com.google.devtools.build.lib.util.StringEncoding.unicodeToInternal;
import static com.google.devtools.build.lib.util.StringUtilities.bytesCountToDisplayString;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.AsyncCallable;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.lib.actions.ActionInputHelper;
import com.google.devtools.build.lib.actions.ActionInputPrefetcher;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.concurrent.TaskDeduplicator;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.CacheNotFoundException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.TracingMetadataUtils;
import com.google.devtools.build.lib.server.FailureDetails;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.util.DetailedExitCode;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DetailedIOException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSymlinkLoopException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.LostRepoFileRecorder;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.windows.WindowsPathOperations;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SkyFunctionException;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.channels.SeekableByteChannel;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.annotation.Nullable;

/**
 * A file system that overlays the native file system with a {@link RemoteExternalFileSystem} for
 * the "external" directory, which contains the contents of external repositories.
 *
 * <p>Each external repository can either be materialized to the native file system or kept in
 * memory in the {@link RemoteExternalFileSystem}.
 */
public final class RemoteExternalOverlayFileSystem extends FileSystem
    implements LazyMaterializer, LostRepoFileRecorder {
  public static final String IN_MEMORY_MARKERS_DIRECTORY_NAME = "remote_repo_markers";

  private final PathFragment externalDirectory;
  private final int externalDirectorySegmentCount;
  // Holds a copy of the marker file of each repo kept in memory, named after the repo, so that
  // tools reading the output base can see the inputs of repos without a marker file in
  // externalDirectory. Bazel itself never reads it.
  private final PathFragment inMemoryMarkersDirectory;
  private final FileSystem nativeFs;
  private final RemoteExternalFileSystem externalFs;
  private final TaskDeduplicator<String, Void, Void> materializations = new TaskDeduplicator<>();
  // The names of the repos whose contents have been fully materialized to nativeFs.
  private final Set<String> materializedRepos = ConcurrentHashMap.newKeySet();
  // The names of the repos that are being fully materialized, before they are added to
  // materializedRepos.
  private final Set<String> reposBeingMaterialized = ConcurrentHashMap.newKeySet();
  // As long as a repo name appears as a key in this map, the repo contents are available in
  // externalFs.
  private final ConcurrentHashMap<String, String> markerFileContents = new ConcurrentHashMap<>();
  // The instant after which the remote cache may no longer hold the blobs of an in-memory repo.
  private final ConcurrentHashMap<String, Instant> inMemoryRepoExpirations =
      new ConcurrentHashMap<>();
  private final Set<String> reposWithLostFiles = ConcurrentHashMap.newKeySet();
  // The contents of the files of in-memory repos that Bazel read without them being prefetched,
  // e.g. BUILD files, by digest. A later read is served from here rather than downloaded again.
  private final ConcurrentHashMap<String, ConcurrentHashMap<Digest, byte[]>> readContents =
      new ConcurrentHashMap<>();
  // Contents by digest from the stored hit that an in-memory repo was injected from, which are
  // checked against their digest when first read and then move to readContents.
  private final ConcurrentHashMap<String, ConcurrentHashMap<Digest, byte[]>> unverifiedContents =
      new ConcurrentHashMap<>();
  // The stored hit that keeps an in-memory repo beyond this server, if any.
  private final ConcurrentHashMap<String, StoredHitRecord> storedHitRecords =
      new ConcurrentHashMap<>();
  // The in-memory repos with read contents that their store doesn't have yet.
  private final Set<String> reposWithNewReads = ConcurrentHashMap.newKeySet();
  // A materialization writes to the native directory of its repo until its task ends, which may be
  // after the future of the task has been cancelled. It holds the read locks of both
  // allReposMaterializationLock and the lock of its repo in repoMaterializationLocks for as long as
  // it runs. Tree deletions hold the corresponding write lock so that they neither race with nor
  // are undone by a materialization.
  private final ReadWriteLock allReposMaterializationLock = new ReentrantReadWriteLock();
  private final ConcurrentHashMap<String, ReadWriteLock> repoMaterializationLocks =
      new ConcurrentHashMap<>();
  // The canonical paths of native directories below which reads may reach repos held in memory
  // (see mayReachMemory), by the path they were reached at. An entry is only used while the repos
  // that its resolution read have the generation they had before. Cleared after each command, as
  // other processes may change native files in between.
  private final ConcurrentHashMap<PathFragment, CanonicalDirectory> canonicalDirectories =
      new ConcurrentHashMap<>();
  // The generation of each repo, which is bumped after each change of its native files by this file
  // system or, as far as it is notified of them, by other processes, and of whether the repo is held
  // in memory. Counters are never removed, so that an entry of canonicalDirectories can't miss an
  // invalidation.
  private final ConcurrentHashMap<String, AtomicLong> repoGenerations = new ConcurrentHashMap<>();

  // Per-build information that is set in beforeCommand and cleared in afterCommand.
  @Nullable private CombinedCache cache;
  @Nullable private AbstractActionInputPrefetcher inputPrefetcher;
  @Nullable private Reporter reporter;
  @Nullable private String buildRequestId;
  @Nullable private String commandId;
  @Nullable private Supplier<MemoizingEvaluator> evaluator;
  @Nullable private Duration remoteCacheTtl;
  @Nullable private ListeningExecutorService materializationExecutor;

  // Identifies the cache that the in-memory repos were injected from.
  @Nullable private String cacheId;

  // The build request in which a read from an in-memory repo found the remote cache unreachable.
  // Kept across commands as the retries of a command share its build request.
  @Nullable private volatile String unreachableBuildRequestId;

  public RemoteExternalOverlayFileSystem(PathFragment externalDirectory, FileSystem nativeFs) {
    super(nativeFs.getDigestFunction());
    this.externalDirectory = externalDirectory;
    this.externalDirectorySegmentCount = externalDirectory.segmentCount();
    this.inMemoryMarkersDirectory =
        externalDirectory.getParentDirectory().getChild(IN_MEMORY_MARKERS_DIRECTORY_NAME);
    this.nativeFs = nativeFs;
    this.externalFs = new RemoteExternalFileSystem(nativeFs.getDigestFunction());
  }

  @SuppressWarnings("AllowVirtualThreads")
  public void beforeCommand(
      CombinedCache cache,
      AbstractActionInputPrefetcher inputPrefetcher,
      Reporter reporter,
      String buildRequestId,
      String commandId,
      Supplier<MemoizingEvaluator> evaluator,
      Duration remoteCacheTtl,
      String cacheId) {
    checkState(
        this.cache == null
            && this.inputPrefetcher == null
            && this.reporter == null
            && this.buildRequestId == null
            && this.commandId == null
            && this.evaluator == null
            && this.remoteCacheTtl == null
            && this.materializationExecutor == null);
    // The blobs of in-memory repos are only known to exist in the cache they were injected from.
    if (this.cacheId != null && !this.cacheId.equals(cacheId)) {
      notifyNoCacheAvailable(evaluator.get());
    }
    this.cacheId = cacheId;
    this.cache = cache;
    this.inputPrefetcher = inputPrefetcher;
    this.reporter = reporter;
    this.buildRequestId = buildRequestId;
    this.commandId = commandId;
    this.evaluator = evaluator;
    this.remoteCacheTtl = remoteCacheTtl;
    this.materializationExecutor =
        MoreExecutors.listeningDecorator(
            Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("remote-repo-materialization-", 0).factory()));
  }

  public void afterCommand() {
    canonicalDirectories.clear();
    if (cache == null) {
      // Not all commands cause beforeCommand to be called, but afterCommand is called
      // unconditionally.
      return;
    }

    // Uninterruptibly await the termination of all ongoing materializations to prevent cleanup
    // below from interfering with a user's interrupt of the build.
    materializationExecutor.shutdownNow();
    materializationExecutor.close();

    this.cache = null;
    this.inputPrefetcher = null;
    this.reporter = null;
    this.buildRequestId = null;
    this.commandId = null;
    this.remoteCacheTtl = null;
    this.materializationExecutor = null;
    // Clean up the in-memory contents of materialized repos to save memory, or those that need to
    // be refetched to recover files that the remote cache has lost. This wouldn't be safe to do
    // eagerly as ongoing repo rule evaluations may still refer to the in-memory content and
    // refetching is not atomic.
    materializedRepos.forEach(this::evictInMemoryRepo);
    reposWithLostFiles.forEach(this::evictInMemoryRepo);
    // The evaluator may have been replaced during the command.
    invalidateRepoDirectories(evaluator.get(), reposWithLostFiles);
    reposWithLostFiles.clear();
    this.evaluator = null;
  }

  @Override
  public boolean recordLostRepoFile(PathFragment path) {
    if (!path.startsWith(externalDirectory) || path.equals(externalDirectory)) {
      return false;
    }
    String repoName = path.getSegment(externalDirectorySegmentCount);
    // Only repos injected from the remote cache can lose files. The repo is evicted and its fetch
    // invalidated in afterCommand.
    if (!markerFileContents.containsKey(repoName)) {
      return false;
    }
    recordLostFiles(repoName);
    return true;
  }

  /**
   * Evicts the given in-memory repo after the command, and deletes the stored hit it was injected
   * from or recorded in, as that would otherwise inject the lost files again in later commands and
   * servers.
   */
  private void recordLostFiles(String repoName) {
    reposWithLostFiles.add(repoName);
    var record = storedHitRecords.get(repoName);
    if (record == null) {
      return;
    }
    try {
      record.delete();
    } catch (IOException e) {
      var currentReporter = reporter;
      if (currentReporter != null) {
        currentReporter.handle(
            Event.warn(
                "Failed to delete the stored remote repo contents cache hit for @%s: %s"
                    .formatted(repoName, e.getMessage())));
      }
    }
  }

  /**
   * Whether the given in-memory repo is evicted after this command as the remote cache has lost
   * files of it or was unreachable when they were read.
   */
  public boolean hasLostFiles(String repoName) {
    return reposWithLostFiles.contains(repoName);
  }

  /**
   * Returns the failure to report for a failed command that couldn't read files of in-memory repos,
   * or null if there are none. As these repos are evicted after the command, retrying it fetches
   * them again.
   */
  @Nullable
  public DetailedExitCode getLostFilesFailure() {
    if (reposWithLostFiles.isEmpty()) {
      return null;
    }
    return DetailedExitCode.of(
        FailureDetails.FailureDetail.newBuilder()
            .setMessage(
                "files of these repos can't be read from the remote cache: "
                    + String.join(", ", ImmutableSortedSet.copyOf(reposWithLostFiles)))
            .setFilesystem(
                FailureDetails.Filesystem.newBuilder()
                    .setCode(FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED))
            .build());
  }

  /**
   * Whether a read from an in-memory repo found the remote cache unreachable in this command or an
   * earlier attempt of it.
   */
  public boolean isRemoteUnreachable() {
    var currentBuildRequestId = buildRequestId;
    return currentBuildRequestId != null
        && currentBuildRequestId.equals(unreachableBuildRequestId);
  }

  /** Uses the uploaded digests while retaining the repository's files on disk. */
  void injectUploadedRepo(RepositoryName repo, Tree contents, String markerFile)
      throws IOException {
    evictInMemoryRepo(repo.getName());
    try {
      // Match cache-hit metadata so unchanged files can prune invalidation after a fresh fetch.
      injectRepoContents(
          repo,
          contents,
          unused -> {},
          unused -> {},
          Instant.now().plus(remoteCacheTtl));
      markerFileContents.put(repo.getName(), markerFile);
    } catch (IOException e) {
      evictInMemoryRepo(repo.getName());
      throw e;
    } finally {
      invalidateResolutionsThrough(repo.getName());
    }
  }

  /** Removes the contents of the given repo from the in-memory overlay file system. */
  private void evictInMemoryRepo(String repoName) {
    try {
      externalFs.deleteTree(externalDirectory.getChild(repoName));
    } catch (IOException e) {
      throw new IllegalStateException("In-memory file system is not expected to throw", e);
    }
    materializedRepos.remove(repoName);
    markerFileContents.remove(repoName);
    inMemoryRepoExpirations.remove(repoName);
    forgetReadContents(repoName);
    deleteInMemoryMarker(repoName);
    invalidateResolutionsThrough(repoName);
  }

  private void forgetReadContents(String repoName) {
    readContents.remove(repoName);
    unverifiedContents.remove(repoName);
    storedHitRecords.remove(repoName);
    reposWithNewReads.remove(repoName);
  }

  /** The stored hit that keeps an in-memory repo beyond the server. */
  public interface StoredHitRecord {
    /** Adds the contents of files read from the repo, by digest, to the stored hit. */
    void addContents(Map<Digest, byte[]> contents) throws IOException;

    /** Deletes the stored hit, as the remote cache has lost blobs of the repo. */
    void delete() throws IOException;
  }

  /** Invalidates the {@link SkyFunctions#REPOSITORY_DIRECTORY} nodes of the given repos. */
  private static void invalidateRepoDirectories(
      MemoizingEvaluator evaluator, Set<String> repoNames) {
    if (repoNames.isEmpty()) {
      return;
    }
    evaluator.delete(
        k ->
            k.functionName().equals(SkyFunctions.REPOSITORY_DIRECTORY)
                && repoNames.contains(((RepositoryName) k.argument()).getName()));
  }

  /**
   * Injects the given remote contents, possibly prefetching some files, and returns true on
   * success.
   */
  public boolean injectRemoteRepo(RepositoryName repo, Tree remoteContents, String markerFile)
      throws IOException, InterruptedException {
    return injectRemoteRepo(
        repo,
        remoteContents,
        markerFile,
        Instant.now().plus(remoteCacheTtl),
        ImmutableMap.of(),
        /* prefetchedContents= */ null,
        /* storedHitRecord= */ null,
        /* prefetchStarter= */ null);
  }

  /** Starts the prefetch of files of a repo that is injected. */
  @FunctionalInterface
  public interface PrefetchStarter {
    /** Calls {@code prefetch}, which sends the given number of requests, and returns its result. */
    ListenableFuture<Void> start(int requests, AsyncCallable<Void> prefetch)
        throws InterruptedException;
  }

  /**
   * Injects the given remote contents, possibly prefetching some files, and returns true on
   * success or false if the remote cache has lost a file to prefetch.
   *
   * @param expiration the instant after which the remote cache may no longer hold the blobs
   * @param storedContents contents by digest from a stored hit, which are used instead of
   *     downloaded if a file to prefetch or read has that digest and they match it
   * @param prefetchedContents if not null, receives the contents of the prefetched files by digest
   * @param storedHitRecord if not null, the stored hit that keeps the repo beyond this server
   * @param prefetchStarter if not null, starts the prefetch of files instead of starting it
   *     right away
   */
  public boolean injectRemoteRepo(
      RepositoryName repo,
      Tree remoteContents,
      String markerFile,
      Instant expiration,
      Map<Digest, byte[]> storedContents,
      @Nullable Map<Digest, byte[]> prefetchedContents,
      @Nullable StoredHitRecord storedHitRecord,
      @Nullable PrefetchStarter prefetchStarter)
      throws IOException, InterruptedException {
    try {
      return doInjectRemoteRepo(
          repo,
          remoteContents,
          markerFile,
          expiration,
          storedContents,
          prefetchedContents,
          storedHitRecord,
          prefetchStarter);
    } finally {
      // Both the native directory of the repo and whether it is held in memory change.
      invalidateResolutionsThrough(repo.getName());
    }
  }

  private boolean doInjectRemoteRepo(
      RepositoryName repo,
      Tree remoteContents,
      String markerFile,
      Instant expiration,
      Map<Digest, byte[]> storedContents,
      @Nullable Map<Digest, byte[]> prefetchedContents,
      @Nullable StoredHitRecord storedHitRecord,
      @Nullable PrefetchStarter prefetchStarter)
      throws IOException, InterruptedException {
    var repoDir = externalDirectory.getChild(repo.getName());
    deleteExcludingMaterializations(repoDir, () -> externalFs.deleteTree(repoDir));
    materializedRepos.remove(repo.getName());
    forgetReadContents(repo.getName());
    var unused = delete(externalDirectory.getChild(repo.getMarkerFileName()));
    deleteInMemoryMarker(repo.getName());
    var filesToPrefetch = new LinkedHashSet<PathFragment>();
    var symlinksToPrefetch = new ArrayList<PathFragment>();
    injectRepoContents(
        repo, remoteContents, filesToPrefetch::add, symlinksToPrefetch::add, expiration);
    addSymlinkTargetsToPrefetch(symlinksToPrefetch, filesToPrefetch);
    var digests = new LinkedHashMap<PathFragment, Digest>();
    for (var file : filesToPrefetch) {
      var metadata = externalFs.getMetadata(file);
      digests.put(file, DigestUtil.buildDigest(metadata.getDigest(), metadata.getSize()));
    }
    var filesOnDisk = keepPrefetchedFilesOnDisk(repoDir, digests);
    var repoUnverifiedContents = new ConcurrentHashMap<>(storedContents);
    var filesToDownload = new ArrayList<PathFragment>();
    for (var fileAndDigest : digests.entrySet()) {
      var file = fileAndDigest.getKey();
      var digest = fileAndDigest.getValue();
      repoUnverifiedContents.remove(digest);
      if (filesOnDisk.contains(file)) {
        continue;
      }
      byte[] contents = storedContents.get(digest);
      if (contents != null && cache.digestUtil().compute(contents).equals(digest)) {
        writePrefetchedFile(file, contents);
      } else {
        filesToDownload.add(file);
      }
    }
    try {
      // TODO: This prefetches a large number of small files. Investigate whether BatchReadBlobs
      // would be more efficient.
      var downloads =
          prefetchStarter == null
              ? startPrefetch(filesToDownload)
              : prefetchStarter.start(
                  filesToDownload.size(), () -> startPrefetch(filesToDownload));
      var unusedResult = getFromFuture(downloads);
    } catch (BulkTransferException e) {
      if (e.allCausedByCacheNotFoundException()) {
        // The cache has lost the prefetched files, which should be treated just like a cache miss.
        externalFs.deleteTree(repoDir);
        return false;
      }
      throw e;
    }
    if (prefetchedContents != null) {
      for (var fileAndDigest : digests.entrySet()) {
        prefetchedContents.put(
            fileAndDigest.getValue(),
            FileSystemUtils.readContent(nativeFs.getPath(fileAndDigest.getKey())));
      }
    }
    // Create the repo directory on disk so that readdir reflects the overlaid state of the external
    // directory.
    nativeFs.createDirectoryAndParents(repoDir);
    readContents.put(repo.getName(), new ConcurrentHashMap<>());
    unverifiedContents.put(repo.getName(), repoUnverifiedContents);
    if (storedHitRecord != null) {
      storedHitRecords.put(repo.getName(), storedHitRecord);
    }
    // Keep the marker file contents in memory so that it can be written out when the repo is
    // materialized. This doubles as a presence marker for the in-memory repo contents.
    markerFileContents.put(repo.getName(), markerFile);
    inMemoryRepoExpirations.put(repo.getName(), expiration);
    writeInMemoryMarker(repo.getName(), markerFile);
    return true;
  }

  private void injectRepoContents(
      RepositoryName repo,
      Tree remoteContents,
      Consumer<PathFragment> filesToPrefetch,
      Consumer<PathFragment> symlinksToPrefetch,
      Instant expiration)
      throws IOException {
    var repoDir = externalDirectory.getChild(repo.getName());
    var childMap =
        remoteContents.getChildrenList().stream()
            .collect(
                toImmutableMap(cache.digestUtil()::compute, directory -> directory, (a, b) -> a));
    externalFs.createDirectoryAndParents(repoDir.getParentDirectory());
    injectRecursively(
        externalFs,
        repoDir,
        repoDir,
        remoteContents.getRoot(),
        childMap,
        filesToPrefetch,
        symlinksToPrefetch,
        expiration);
  }

  /**
   * Deletes everything in the native directory of a repo except the files to prefetch that are
   * already there with their digest, e.g. from an earlier server, and returns those. Keeping them
   * saves writing them again.
   */
  private Set<PathFragment> keepPrefetchedFilesOnDisk(
      PathFragment repoDir, Map<PathFragment, Digest> digests) throws IOException {
    var parents = new HashSet<PathFragment>();
    for (var file : digests.keySet()) {
      for (var parent = file.getParentDirectory();
          !parent.equals(repoDir);
          parent = parent.getParentDirectory()) {
        parents.add(parent);
      }
    }
    var kept = new HashSet<PathFragment>();
    deleteExcludingMaterializations(
        repoDir,
        () -> {
          var path = nativeFs.getPath(repoDir);
          if (path.isDirectory(Symlinks.NOFOLLOW)) {
            deleteAllExcept(path, digests, parents, kept);
          } else {
            path.deleteTree();
          }
        });
    return kept;
  }

  private void deleteAllExcept(
      Path dir,
      Map<PathFragment, Digest> digests,
      Set<PathFragment> parents,
      Set<PathFragment> kept)
      throws IOException {
    dir.setWritable(true);
    for (var dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      var child = dir.getChild(dirent.getName());
      var fragment = child.asFragment();
      if (dirent.getType() == Dirent.Type.DIRECTORY && parents.contains(fragment)) {
        deleteAllExcept(child, digests, parents, kept);
        continue;
      }
      var digest = digests.get(fragment);
      if (dirent.getType() == Dirent.Type.FILE
          && digest != null
          && child.getFileSize() == digest.getSizeBytes()
          && DigestUtil.buildDigest(child.getDigest(), digest.getSizeBytes()).equals(digest)) {
        int permissions = getMaterializationPermissions(fragment, 0444);
        int currentPermissions = child.stat(Symlinks.NOFOLLOW).getPermissions() & 07777;
        // A read-only file may be a link to a disk cache entry that other files link too, see
        // DiskCacheClient#linkBlob, so its permissions must not change. It is fetched again.
        // Windows has no such links, and reports every read-only file as 0555, so a non-executable
        // file never has the expected permissions there.
        if (currentPermissions == permissions
            || (currentPermissions & 0222) != 0
            || OS.getCurrent() == OS.WINDOWS) {
          if (currentPermissions != permissions) {
            child.chmod(permissions);
          }
          kept.add(fragment);
          continue;
        }
      }
      child.deleteTree();
    }
  }

  /** Returns the in-memory repos with read contents that their store doesn't have yet. */
  public ImmutableSet<String> getReposWithNewReads() {
    return ImmutableSet.copyOf(reposWithNewReads);
  }

  /**
   * Adds the contents of the files read from the given in-memory repo to its stored hit if that
   * doesn't have them yet. If this fails, a later call tries again.
   */
  public void storeNewReadContents(String repoName) throws IOException {
    if (!reposWithNewReads.remove(repoName)) {
      return;
    }
    var record = storedHitRecords.get(repoName);
    var contents = readContents.get(repoName);
    if (record == null
        || contents == null
        || !markerFileContents.containsKey(repoName)
        || reposWithLostFiles.contains(repoName)) {
      return;
    }
    try {
      record.addContents(ImmutableMap.copyOf(contents));
    } catch (IOException e) {
      reposWithNewReads.add(repoName);
      throw e;
    }
  }

  /**
   * Returns the contents with the given digest of a file read earlier from the given in-memory
   * repo or stored with the hit it was injected from, or null if there are none.
   */
  @Nullable
  private byte[] getReadContents(String repoName, Digest digest) {
    var repoReadContents = readContents.get(repoName);
    if (repoReadContents == null) {
      return null;
    }
    byte[] contents = repoReadContents.get(digest);
    if (contents != null) {
      return contents;
    }
    var repoUnverifiedContents = unverifiedContents.get(repoName);
    contents = repoUnverifiedContents == null ? null : repoUnverifiedContents.remove(digest);
    // A corrupted copy is downloaded again instead.
    if (contents == null || !cache.digestUtil().compute(contents).equals(digest)) {
      return null;
    }
    repoReadContents.put(digest, contents);
    return contents;
  }

  /** Writes a file to prefetch from contents known locally, as the prefetcher would. */
  private void writePrefetchedFile(PathFragment file, byte[] contents) throws IOException {
    var path = nativeFs.getPath(file);
    path.getParentDirectory().createDirectoryAndParents();
    // Renamed into place, as the file may be a read-only one prefetched earlier.
    var temporary =
        path.getParentDirectory().getChild(path.getBaseName() + "." + UUID.randomUUID());
    FileSystemUtils.writeContent(temporary, contents);
    temporary.chmod(getMaterializationPermissions(file, 0444));
    temporary.renameTo(path);
  }

  private void writeInMemoryMarker(String repoName, String markerFile) throws IOException {
    var markers = nativeFs.getPath(inMemoryMarkersDirectory);
    markers.createDirectoryAndParents();
    var marker = markers.getChild(repoName);
    var sibling = markers.getChild(repoName + ".tmp");
    FileSystemUtils.writeContentAsLatin1(sibling, markerFile);
    sibling.renameTo(marker);
  }

  private void deleteInMemoryMarker(String repoName) {
    try {
      nativeFs.getPath(inMemoryMarkersDirectory.getChild(repoName)).delete();
    } catch (IOException e) {
      // A leftover copy only names inputs of a repo that is no longer in memory, which readers
      // can't tell apart from a repo that still is. They then watch more inputs than needed.
    }
  }

  /**
   * Returns the marker file contents of the given repo if an earlier lookup injected it into memory
   * and the remote cache still holds its blobs, or null otherwise.
   *
   * <p>This lets a command reuse the repo without asking the remote cache again after Skyframe
   * dropped its state, e.g. with {@code --nokeep_state_after_build}.
   */
  @Nullable
  public String getInMemoryMarkerFile(RepositoryName repo) {
    var repoName = repo.getName();
    var expiration = inMemoryRepoExpirations.get(repoName);
    if (expiration == null
        || !Instant.now().isBefore(expiration)
        || materializedRepos.contains(repoName)
        || !externalFs.getPath(externalDirectory.getChild(repoName)).exists()) {
      return null;
    }
    return markerFileContents.get(repoName);
  }

  /**
   * Collects the targets of the given symlinks into {@code filesToPrefetch}.
   *
   * <p>Whether a read is served from the native file system is decided by the path it is made
   * through, which for a symlink is not the path of the file that would be prefetched. A symlink
   * that should be prefetched thus requires its target to be materialized, no matter whether the
   * target's own path calls for prefetching.
   *
   * <p>Symlink targets can only be resolved once the entire repo has been injected, which is why
   * this doesn't happen in {@link #injectRecursively}.
   */
  private void addSymlinkTargetsToPrefetch(
      List<PathFragment> symlinks, Set<PathFragment> filesToPrefetch) {
    for (var symlink : symlinks) {
      Path target;
      try {
        target = externalFs.getPath(symlink).resolveSymbolicLinks();
      } catch (IOException e) {
        // Dangling symlinks and symlink loops are reproduced verbatim and only fail when read.
        continue;
      }
      if (target.isFile()) {
        filesToPrefetch.add(target.asFragment());
      }
    }
  }

  /** Returns whether the given name is a single path segment other than "." and "..". */
  private static boolean isValidName(String name) {
    try {
      PathFragment.checkSeparators(name);
    } catch (PathFragment.InvalidBaseNameException e) {
      return false;
    }
    return !name.isEmpty() && PathFragment.isNormalized(name);
  }

  /**
   * Fails if an entry of the given directory could be mistaken for another one on Windows.
   *
   * <p>A name such as {@code grep-1~3.0-7} looks like a generated 8.3 short name, but is also a
   * regular name that a repo can contain. It only refers to a different file if that file is in the
   * same directory and Windows has generated the name for it.
   */
  private static void checkNoShortNameCollision(Directory dir) throws IOException {
    if (OS.getCurrent() != OS.WINDOWS) {
      return;
    }
    var names = new ArrayList<String>();
    dir.getFilesList().forEach(file -> names.add(unicodeToInternal(file.getName())));
    dir.getSymlinksList().forEach(symlink -> names.add(unicodeToInternal(symlink.getName())));
    dir.getDirectoriesList().forEach(subdir -> names.add(unicodeToInternal(subdir.getName())));
    for (String name : names) {
      if (!WindowsPathOperations.isShortPath(name)) {
        continue;
      }
      for (String other : names) {
        if (WindowsPathOperations.mayBeShortPathOf(name, other)) {
          throw new IOException(
              "invalid remote repo tree node name: %s may be the short name of %s"
                  .formatted(name, other));
        }
      }
    }
  }

  private static void injectRecursively(
      RemoteExternalFileSystem fs,
      PathFragment repoDir,
      PathFragment path,
      Directory dir,
      ImmutableMap<Digest, Directory> childMap,
      Consumer<PathFragment> filesToPrefetch,
      Consumer<PathFragment> symlinksToPrefetch,
      Instant expirationTime)
      throws IOException {
    checkNoShortNameCollision(dir);
    // The repo's parent exists before recursion, and children are visited after their parent.
    var unused =
        fs.createDirectory(
            path, dir.getFilesCount() + dir.getSymlinksCount() + dir.getDirectoriesCount());
    for (var file : dir.getFilesList()) {
      String name = unicodeToInternal(file.getName());
      if (!isValidName(name)) {
        throw new IOException("invalid remote repo tree node name: " + name);
      }
      // Unlike getRelative, getChild never expands a name that looks like a Windows short name to
      // the name of a file left over on disk.
      var filePath = path.getChild(name);
      if (!filePath.startsWith(repoDir)) {
        throw new IOException("Path traversal detected: " + filePath + " is outside " + repoDir);
      }
      if (shouldPrefetch(filePath)) {
        filesToPrefetch.accept(filePath);
      }
      fs.injectFile(
          filePath,
          // Using the *WithMaterializationData variant ensures that the file benefits from the
          // FileContentsProxy optimization to avoid widespread invalidation when it is
          // materialized later, even if expiration times aren't relevant (depends on the usage
          // of the lease extension).
          FileArtifactValue.createForRemoteFileWithMaterializationData(
              DigestUtil.toBinaryDigest(file.getDigest()),
              file.getDigest().getSizeBytes(),
              /* locationIndex= */ 1,
              expirationTime,
              /* inMemoryOutput= */ false));
      // The RE API does not track whether a file is readable or writable. We choose to make all
      // files readable and not writable to ensure that other repo rules can't accidentally modify
      // the cached repo.
      fs.chmod(filePath, file.getIsExecutable() ? 0555 : 0444);
    }
    for (var symlink : dir.getSymlinksList()) {
      String name = unicodeToInternal(symlink.getName());
      if (!isValidName(name)) {
        throw new IOException("invalid remote repo tree node name: " + name);
      }
      var linkPath = path.getChild(name);
      if (!linkPath.startsWith(repoDir)) {
        throw new IOException("Path traversal detected: " + linkPath + " is outside " + repoDir);
      }
      if (shouldPrefetch(linkPath)) {
        symlinksToPrefetch.accept(linkPath);
      }
      String target = unicodeToInternal(symlink.getTarget());
      PathFragment targetFragment = PathFragment.create(target);
      PathFragment resolvedTarget;
      if (targetFragment.isAbsolute()) {
        resolvedTarget = targetFragment;
      } else {
        resolvedTarget = linkPath.getParentDirectory().getRelative(targetFragment);
      }
      if (!resolvedTarget.startsWith(repoDir)) {
        throw new IOException(
            "Path traversal detected: symlink target " + resolvedTarget + " is outside " + repoDir);
      }
      fs.createSymbolicLink(linkPath, targetFragment);
    }
    for (var subdirNode : dir.getDirectoriesList()) {
      String name = unicodeToInternal(subdirNode.getName());
      if (!isValidName(name)) {
        throw new IOException("invalid remote repo tree node name: " + name);
      }
      var subdirPath = path.getChild(name);
      if (!subdirPath.startsWith(repoDir)) {
        throw new IOException("Path traversal detected: " + subdirPath + " is outside " + repoDir);
      }
      var subdir = childMap.get(subdirNode.getDigest());
      if (subdir == null) {
        throw new IOException(
            "Directory %s with digest %s not found in tree"
                .formatted(subdirPath, subdirNode.getDigest().getHash()));
      }
      injectRecursively(
          fs,
          repoDir,
          subdirPath,
          subdir,
          childMap,
          filesToPrefetch,
          symlinksToPrefetch,
          expirationTime);
    }
  }

  /**
   * Materializes the given external repository to the native file system if it hasn't been
   * materialized yet. This method blocks until the materialization is complete.
   *
   * <p>This should only be used for cases in which the given repo is accessed non-hermetically,
   * such as when another repo rule that depends on its files executes a command. Selective reads by
   * Bazel or local actions are handled automatically by the file system or {@link
   * AbstractActionInputPrefetcher}.
   */
  @Override
  public void ensureMaterialized(RepositoryName repo, @Nullable String requester)
      throws IOException, InterruptedException {
    if (!markerFileContents.containsKey(repo.getName())) {
      // The repo has not been injected into the in-memory file system.
      return;
    }
    var unused =
        getFromFuture(
            materializations.execute(
                repo.getName(),
                /* attributes= */ null,
                /* canJoin= */ unusedAttributes -> true,
                () -> {
                  // Another caller may have finished since the presence check above.
                  if (!markerFileContents.containsKey(repo.getName())) {
                    return immediateVoidFuture();
                  }
                  return materializationExecutor.submit(
                      () -> {
                        doMaterialize(repo, requester);
                        return null;
                      });
                }));
  }

  private void doMaterialize(RepositoryName repo, @Nullable String requester)
      throws IOException, InterruptedException {
    Lock allReposLock = allReposMaterializationLock.readLock();
    allReposLock.lockInterruptibly();
    try {
      Lock repoLock = repoMaterializationLock(repo.getName()).readLock();
      repoLock.lockInterruptibly();
      try {
        doMaterializeLocked(repo, requester);
      } finally {
        repoLock.unlock();
      }
    } finally {
      allReposLock.unlock();
    }
  }

  private void doMaterializeLocked(RepositoryName repo, @Nullable String requester)
      throws IOException, InterruptedException {
    // Show the materialization in the progress bar only while it is ongoing. This uses the reporter
    // of the command rather than a Skyframe listener of the requester, as the requesting
    // SkyFunction may no longer be running by the time the materialization finishes (e.g. after an
    // interrupt).
    reporter.post(new MaterializationProgress(repo, requester, /* finished= */ false));
    // Downloads that finish from now on copy rather than link (see mayLinkRepoFile).
    reposBeingMaterialized.add(repo.getName());
    try {
      var repoDir = externalDirectory.getChild(repo.getName());
      materializeSubtree(repoDir);
      unshareFilesBelow(nativeFs.getPath(repoDir));
      materializedRepos.add(repo.getName());
    } finally {
      reposBeingMaterialized.remove(repo.getName());
      reporter.post(new MaterializationProgress(repo, requester, /* finished= */ true));
    }
    // Reads now follow symlinks into the repo on the native file system.
    invalidateResolutionsThrough(repo.getName());

    // After the repo has been copied, atomically materialize the marker file. This ensures that the
    // repo doesn't have to be refetched after the next server restart.
    var markerFile = nativeFs.getPath(externalDirectory.getChild(repo.getMarkerFileName()));
    var markerFileSibling =
        nativeFs.getPath(externalDirectory.getChild(repo.getMarkerFileName() + ".tmp"));
    inMemoryRepoExpirations.remove(repo.getName());
    FileSystemUtils.writeContentAsLatin1(
        markerFileSibling, markerFileContents.remove(repo.getName()));
    markerFileSibling.renameTo(markerFile);
    forgetReadContents(repo.getName());
    deleteInMemoryMarker(repo.getName());
  }

  /**
   * Replaces the files below the given native directory that share their contents with a cache
   * entry by copies. A materialized repo is read natively, e.g. by the check of the repo contents
   * cache for identical entries, which skips files with other links, and may be edited, e.g. once
   * it is vendored, which must not change the entry.
   */
  private void unshareFilesBelow(Path dir) throws IOException {
    for (var dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      Path child = dir.getChild(dirent.getName());
      switch (dirent.getType()) {
        case DIRECTORY -> unshareFilesBelow(child);
        case FILE -> inputPrefetcher.unshareRepoFile(child);
        default -> {}
      }
    }
  }

  /** Shows the ongoing materialization of a repo served from memory in the progress bar. */
  private record MaterializationProgress(
      RepositoryName repo, @Nullable String requester, boolean finished)
      implements ExtendedEventHandler.FetchProgress {
    @Override
    public String getResourceIdentifier() {
      return "remote repo " + repo;
    }

    @Override
    public String getProgress() {
      return requester == null ? "materializing" : "materializing for " + requester;
    }

    @Override
    public boolean isFinished() {
      return finished;
    }
  }

  private void prefetch(Iterable<PathFragment> paths) throws IOException, InterruptedException {
    var unused = getFromFuture(startPrefetch(paths));
  }

  private ListenableFuture<Void> startPrefetch(Iterable<PathFragment> paths) {
    // These paths may have been prefetched and then deleted again earlier in this invocation, e.g.
    // by an injection whose fetch was subsequently restarted due to memory pressure. The
    // prefetcher's download cache would otherwise consider them downloaded already and not even
    // verify they exist on the local file system.
    inputPrefetcher.invalidateDownloads(paths);
    return inputPrefetcher.prefetchFilesInterruptibly(
        /* action= */ null,
        Iterables.transform(paths, ActionInputHelper::fromPath),
        actionInput -> externalFs.getMetadata(actionInput.getExecPath()),
        ActionInputPrefetcher.Priority.CRITICAL,
        ActionInputPrefetcher.Reason.INPUTS);
  }

  /**
   * Informs the FS that no cache is available and in-memory repos can no longer be used.
   *
   * <p>Must not be called while accessing external repos.
   */
  public void notifyNoCacheAvailable(MemoizingEvaluator evaluator) {
    checkState(materializationExecutor == null, "must not be called when active");
    var reposToDiscard = ImmutableSet.copyOf(markerFileContents.keySet());
    reposToDiscard.forEach(this::evictInMemoryRepo);
    invalidateRepoDirectories(evaluator, reposToDiscard);
  }

  @Override
  public int getMaterializationPermissions(PathFragment path, int defaultPermissions)
      throws IOException {
    if (path.startsWith(externalDirectory)) {
      // injectRemoteRepo prefetches before setting markerFileContents, so fsForPath would select
      // nativeFs. Read externalFs directly so prefetched files preserve the cached executable bit.
      var stat = externalFs.statIfFound(path, /* followSymlinks= */ true);
      if (stat != null && stat.isFile()) {
        return (stat.getPermissions() & 0100) != 0 ? 0555 : 0444;
      }
    }
    return defaultPermissions;
  }

  @Override
  public boolean mayLinkRepoFile(PathFragment path) {
    // A repo that is being injected isn't held in memory yet, but its files that are prefetched
    // then are only read through the in-memory file system once it is.
    String repoName = repoOf(path);
    return repoName != null
        && !materializedRepos.contains(repoName)
        && !reposBeingMaterialized.contains(repoName);
  }

  /**
   * Materializes the subtree rooted at the given path to the native file system if it lies in a
   * repo whose contents are currently only available in memory, possibly through a symlink in a
   * native repo, and otherwise the targets of the symlinks below it that lie in such a repo.
   *
   * <p>This is used to make the files below a source directory action input available to local
   * actions, which access them through the native file system.
   */
  @Override
  public void ensureSubtreeMaterialized(PathFragment path)
      throws IOException, InterruptedException {
    if (fsForPath(path) == externalFs) {
      materializeSubtree(path);
      return;
    }
    if (!mayReachMemory(path)) {
      return;
    }
    PathFragment dir = canonicalDirectory(path);
    if (dir == null) {
      return;
    }
    if (isHeldInMemory(dir)) {
      materializeSubtree(dir);
      return;
    }
    // A local action reads the native directory natively, which follows a symlink below it into a
    // repo held in memory to the native directory of that repo, which lacks most files.
    materializeSymlinkTargetsBelow(dir, new HashSet<>());
  }

  /**
   * Materializes the targets of the symlinks below the given canonical native directory that lie in
   * repos held in memory, also below the native directories that symlinks below it point to.
   */
  private void materializeSymlinkTargetsBelow(PathFragment dir, Set<PathFragment> visited)
      throws IOException, InterruptedException {
    if (!visited.add(dir)) {
      return;
    }
    for (var dirent : nativeFs.readdir(dir, /* followSymlinks= */ false)) {
      PathFragment child = dir.getChild(dirent.getName());
      if (dirent.getType() == Dirent.Type.DIRECTORY) {
        materializeSymlinkTargetsBelow(child, visited);
        continue;
      }
      if (dirent.getType() != Dirent.Type.SYMLINK) {
        continue;
      }
      var resolution = new Resolution();
      PathFragment target = followSymlink(dir, child, resolution);
      if (target == null) {
        // Dangling symlinks and symlink loops are left as they are.
        continue;
      }
      if (isHeldInMemory(target)) {
        if (visited.add(target)) {
          materializeSubtree(target);
        }
      } else if (target.startsWith(externalDirectory)
          && resolution.nativeStatus != null
          && resolution.nativeStatus.isDirectory()) {
        // Symlinks out of the external directory aren't followed, as they may point to large system
        // directories and only lead back into a repo through another symlink.
        materializeSymlinkTargetsBelow(target, visited);
      }
    }
  }

  private void materializeSubtree(PathFragment path) throws IOException, InterruptedException {
    var files = new LinkedHashSet<PathFragment>();
    var symlinks = new LinkedHashSet<PathFragment>();
    // The path or any of the directories above it may be a symlink. Reproduce these symlinks on the
    // native file system and materialize the subtree at the path they resolve to, as creating the
    // directories along the given path instead would turn the symlinks into regular directories.
    var root = externalFs.getPath(path.subFragment(0, externalDirectorySegmentCount + 1));
    for (String segment : path.subFragment(externalDirectorySegmentCount + 1).segments()) {
      root = root.getChild(segment);
      if (root.isSymbolicLink()) {
        symlinks.add(root.asFragment());
        root = root.resolveSymbolicLinks();
      }
    }
    if (root.isFile(Symlinks.NOFOLLOW)) {
      // The target of a symlink in a native repo.
      nativeFs.createDirectoryAndParents(root.getParentDirectory().asFragment());
      files.add(root.asFragment());
    } else {
      collectAndCreateDirectories(root, files, symlinks, new HashSet<>());
    }
    try {
      prefetch(files);
      // Create symlinks last as some platforms don't allow creating a symlink to a non-existent
      // target.
      prefetch(symlinks);
    } catch (BulkTransferException e) {
      String rootRepo = repoOf(root.asFragment());
      throw remoteReadFailure(
          reposOwningLostFiles(
              rootRepo != null ? rootRepo : path.getSegment(externalDirectorySegmentCount), e),
          "the files below " + path,
          e);
    }
  }

  private ImmutableSet<String> reposOwningLostFiles(String fallbackRepo, BulkTransferException e) {
    var repos = ImmutableSet.<String>builder();
    if (e.allCausedByCacheNotFoundException()) {
      for (Throwable suppressed : e.getSuppressed()) {
        var execPath = ((CacheNotFoundException) suppressed).getExecPath();
        String repo = execPath == null ? null : repoOf(execPath);
        if (repo != null) {
          repos.add(repo);
        }
      }
    }
    var lostRepos = repos.build();
    return lostRepos.isEmpty() ? ImmutableSet.of(fallbackRepo) : lostRepos;
  }

  @Nullable
  private String repoOf(PathFragment path) {
    return path.startsWith(externalDirectory)
            && path.segmentCount() > externalDirectorySegmentCount
        ? path.getSegment(externalDirectorySegmentCount)
        : null;
  }

  /**
   * Returns the failure to report for a download of files of the given in-memory repos. If the
   * remote cache has lost them or is unreachable, the repos are evicted after the command and the
   * command is retried, which fetches the repos again.
   */
  private IOException remoteReadFailure(
      ImmutableSet<String> repoNames, String files, BulkTransferException e) {
    if (e.allCausedByCacheNotFoundException()) {
      repoNames.forEach(this::recordLostFiles);
      return new DetailedIOException(
          files + " is no longer available in the remote cache",
          e,
          FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED,
          SkyFunctionException.Transience.TRANSIENT);
    }
    if (RemoteRepoContentsCacheImpl.isUnreachable(e)) {
      // The lookup of the repo in the retry finds the remote cache unreachable and fetches it.
      reposWithLostFiles.addAll(repoNames);
      unreachableBuildRequestId = buildRequestId;
      return new DetailedIOException(
          "%s can't be read as the remote cache is unreachable: %s"
              .formatted(files, e.getMessage()),
          e,
          FailureDetails.Filesystem.Code.REMOTE_FILE_EVICTED,
          SkyFunctionException.Transience.TRANSIENT);
    }
    return e;
  }

  private void collectAndCreateDirectories(
      Path dir, Set<PathFragment> files, Set<PathFragment> symlinks, Set<PathFragment> visitedDirs)
      throws IOException {
    if (!visitedDirs.add(dir.asFragment())) {
      return;
    }
    nativeFs.createDirectoryAndParents(dir.asFragment());
    for (var dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      var child = dir.getChild(dirent.getName());
      switch (dirent.getType()) {
        case FILE -> files.add(child.asFragment());
        case SYMLINK -> {
          symlinks.add(child.asFragment());
          // The symlink chain is reproduced verbatim on the native file system, but its target may
          // lie outside the materialized subtree and has to be materialized as well so that the
          // chain doesn't dangle.
          Path target;
          try {
            target = child.resolveSymbolicLinks();
          } catch (FileNotFoundException | FileSymlinkLoopException e) {
            // Dangling symlinks and symlink loops are reproduced verbatim.
            continue;
          }
          // TODO(#30160): RepositoryUtils.replantSymlinks currently ensures that all symlinks
          // within a remotely cacheable external repo stay within that repo. If that changes, new
          // logic has to be added here to prefetch such files correctly.
          if (target.isDirectory(Symlinks.NOFOLLOW)) {
            collectAndCreateDirectories(target, files, symlinks, visitedDirs);
          } else {
            files.add(target.asFragment());
          }
        }
        case DIRECTORY -> collectAndCreateDirectories(child, files, symlinks, visitedDirs);
        default -> throw new IOException("Unsupported file type: " + dirent);
      }
    }
  }

  /**
   * Whether the given repo is held in memory: it has been injected and neither materialized in full
   * nor evicted since.
   */
  public boolean isHeldInMemory(String repoName) {
    return markerFileContents.containsKey(repoName);
  }

  /**
   * Whether reads of the given path should be served from the native file system, which requires
   * its contents to be materialized eagerly when injecting a repo.
   *
   * <p>This is decided by the path a read is made through, which for a symlink is not the path of
   * the file that ends up being materialized.
   */
  private static boolean shouldPrefetch(PathFragment path) {
    // .bzl files are typically small and the loads between them can form complex DAGs that can only
    // be discovered layer by layer, so prefetching is worthwhile to reduce the number of sequential
    // cache requests.
    // The REPO.bazel and .bazelignore files, if present, are dependencies of any package and will
    // thus have to be fetched anyway. Prefetching them also ensures that their loss from the remote
    // cache results in a cache miss rather than a build failure.
    return path.getFileExtension().equals("bzl")
        || path.getBaseName().equals("REPO.bazel")
        || path.getBaseName().equals(".bazelignore");
  }

  @Override
  public FileSystem getHostFileSystem() {
    return nativeFs.getHostFileSystem();
  }

  private ReadWriteLock repoMaterializationLock(String repoName) {
    return repoMaterializationLocks.computeIfAbsent(
        repoName, unused -> new ReentrantReadWriteLock());
  }

  // Always mirror tree deletions to the underlying native file system to support bazel clean and
  // repository refetching.

  @Override
  public void deleteTree(PathFragment path) throws IOException {
    try {
      deleteExcludingMaterializations(
          path,
          () -> {
            nativeFs.deleteTree(path);
            externalFs.deleteTree(path);
          });
    } finally {
      invalidateResolutionsThrough(path);
    }
  }

  @Override
  public void deleteTreesBelow(PathFragment dir) throws IOException {
    try {
      deleteExcludingMaterializations(
          dir,
          () -> {
            nativeFs.deleteTreesBelow(dir);
            externalFs.deleteTreesBelow(dir);
          });
    } finally {
      invalidateResolutionsThrough(dir);
    }
  }

  private interface Deletion {
    void run() throws IOException;
  }

  /**
   * Runs the given deletion of the tree at the given path once no materialization writes below it.
   *
   * <p>The materialization of a repo may still be running after all its requesters have been
   * interrupted. Deleting its directory concurrently would fail on files it adds in the meantime
   * or leave them behind.
   */
  private void deleteExcludingMaterializations(PathFragment path, Deletion deletion)
      throws IOException {
    Lock lock;
    if (externalDirectory.startsWith(path)) {
      lock = allReposMaterializationLock.writeLock();
    } else if (path.startsWith(externalDirectory)) {
      lock = repoMaterializationLock(path.getSegment(externalDirectorySegmentCount)).writeLock();
    } else {
      deletion.run();
      return;
    }
    try {
      lock.lockInterruptibly();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException(
          "Interrupted while waiting for materializations to finish before deleting " + path);
    }
    try {
      deletion.run();
    } finally {
      lock.unlock();
    }
  }

  // All other methods delegate to the file system given by this method. It is important to override
  // each non-final FileSystem method to benefit from optimizations implemented in the respective
  // underlying file systems.
  private FileSystem fsForPath(PathFragment path) {
    if (path.startsWith(externalDirectory) && !path.equals(externalDirectory)) {
      String repoName = path.getSegment(externalDirectorySegmentCount);
      var hasBeenInjected = markerFileContents.containsKey(repoName);
      var hasBeenMaterialized = materializedRepos.contains(repoName);
      if (hasBeenInjected && !hasBeenMaterialized) {
        // The repo may have been deleted due to refetching. Clean up in-memory state if that is the
        // case.
        if (externalFs.getPath(externalDirectory.getChild(repoName)).exists()) {
          return externalFs;
        }
        materializedRepos.remove(repoName);
        markerFileContents.remove(repoName);
        inMemoryRepoExpirations.remove(repoName);
        forgetReadContents(repoName);
        deleteInMemoryMarker(repoName);
        invalidateResolutionsThrough(repoName);
      }
      // Fall back to the native file system if the repo has been materialized, deleted, or never
      // injected.
    }
    return nativeFs;
  }

  /** Whether the given path lies in a repo whose contents are served from memory. */
  private boolean isHeldInMemory(PathFragment path) {
    return path.segmentCount() > externalDirectorySegmentCount
        && path.startsWith(externalDirectory)
        && fsForPath(path) == externalFs;
  }

  /**
   * Whether a read of the given path may have to be served from a repo held in memory although
   * the path lies in a native repo.
   *
   * <p>A native repo can reach a repo held in memory through a symlink, e.g. one that a repo rule
   * created into another repo while the latter was materialized. The native file system would
   * resolve such a symlink to the native directory of the repo held in memory, which only has the
   * files that have been prefetched, so the read is served from the path in that repo instead. The
   * path only has to be resolved up to the first such repo, as the file system holding it resolves
   * any further symlinks itself. Writes aren't redirected, as the repos held in memory are
   * read-only.
   */
  private boolean mayReachMemory(PathFragment path) {
    return !markerFileContents.isEmpty()
        && path.segmentCount() > externalDirectorySegmentCount
        && path.startsWith(externalDirectory)
        && fsForPath(path) != externalFs;
  }

  /**
   * Returns the path that a read of the given path that doesn't follow a symlink at the path itself
   * has to be served from. This costs no syscalls once the parent directory has been resolved.
   */
  private PathFragment forReadNoFollow(PathFragment path) {
    if (!mayReachMemory(path)) {
      return path;
    }
    PathFragment dir = canonicalDirectory(path.getParentDirectory());
    if (dir == null) {
      return path;
    }
    PathFragment child = dir.getChild(path.getBaseName());
    return isHeldInMemory(child) ? child : path;
  }

  /**
   * Returns the path that a read of the given directory has to be served from. This costs no
   * syscalls once the directory has been resolved.
   */
  private PathFragment forDirectoryRead(PathFragment path) {
    if (!mayReachMemory(path)) {
      return path;
    }
    PathFragment dir = canonicalDirectory(path);
    return dir != null && isHeldInMemory(dir) ? dir : path;
  }

  /**
   * Returns the path that a read of the contents of the given path, which follows symlinks, has to
   * be served from. This costs a single lstat once the parent directory has been resolved, and more
   * only if the path is a symlink. Reads of metadata use {@link #statFollowingSymlinks} instead,
   * which costs no more than the native stat.
   */
  private PathFragment forContentRead(PathFragment path) {
    if (!mayReachMemory(path)) {
      return path;
    }
    PathFragment dir = canonicalDirectory(path.getParentDirectory());
    if (dir == null) {
      return path;
    }
    PathFragment child = dir.getChild(path.getBaseName());
    if (isHeldInMemory(child)) {
      return child;
    }
    FileStatus stat = nativeFs.statNullable(child, /* followSymlinks= */ false);
    if (stat == null || !stat.isSymbolicLink()) {
      return path;
    }
    PathFragment target = followSymlink(dir, child, new Resolution());
    return target != null && isHeldInMemory(target) ? target : path;
  }

  /**
   * Stats the given path in a native repo following symlinks, which are followed into repos held in
   * memory there. Unless the path is a symlink, this costs no more than the native stat, as the
   * native lstat that tells whether the path is a symlink is its result.
   *
   * @param throwUnlessNotFound whether errors other than a missing path are thrown, as by {@link
   *     #statIfFound}, rather than result in null, as for {@link #statNullable}
   */
  @Nullable
  private FileStatus statFollowingSymlinks(PathFragment path, boolean throwUnlessNotFound)
      throws IOException {
    PathFragment dir = canonicalDirectory(path.getParentDirectory());
    if (dir == null) {
      // The native file system fails the stat as well, in the way the caller expects.
      return statWith(nativeFs, path, /* followSymlinks= */ true, throwUnlessNotFound);
    }
    PathFragment child = dir.getChild(path.getBaseName());
    if (isHeldInMemory(child)) {
      return statWith(externalFs, child, /* followSymlinks= */ true, throwUnlessNotFound);
    }
    FileStatus stat = statWith(nativeFs, child, /* followSymlinks= */ false, throwUnlessNotFound);
    if (stat == null || !stat.isSymbolicLink()) {
      return stat;
    }
    var resolution = new Resolution();
    PathFragment target = followSymlink(dir, child, resolution);
    if (target == null) {
      return statWith(nativeFs, path, /* followSymlinks= */ true, throwUnlessNotFound);
    }
    if (isHeldInMemory(target)) {
      return statWith(externalFs, target, /* followSymlinks= */ true, throwUnlessNotFound);
    }
    // The resolution ends with the lstat of the target unless that is a root directory.
    return resolution.nativeStatus != null
        ? resolution.nativeStatus
        : statWith(nativeFs, path, /* followSymlinks= */ true, throwUnlessNotFound);
  }

  @Nullable
  private static FileStatus statWith(
      FileSystem fs, PathFragment path, boolean followSymlinks, boolean throwUnlessNotFound)
      throws IOException {
    return throwUnlessNotFound
        ? fs.statIfFound(path, followSymlinks)
        : fs.statNullable(path, followSymlinks);
  }

  /**
   * Returns the canonical path of the given directory, up to the first repo held in memory and
   * taking {@link #externalDirectory} as canonical, or null if it can't be resolved.
   */
  @Nullable
  private PathFragment canonicalDirectory(PathFragment dir) {
    if (dir.equals(externalDirectory)) {
      return dir;
    }
    CanonicalDirectory cached = canonicalDirectories.get(dir);
    if (cached != null && cached.isCurrent()) {
      return cached.path();
    }
    return canonicalDirectory(dir, new Resolution());
  }

  @Nullable
  private PathFragment canonicalDirectory(PathFragment dir, Resolution resolution) {
    PathFragment parent = dir.getParentDirectory();
    if (parent == null || dir.equals(externalDirectory)) {
      return dir;
    }
    CanonicalDirectory cached = canonicalDirectories.get(dir);
    if (cached != null && cached.isCurrent()) {
      resolution.dependOnAll(cached.dependencies());
      return cached.path();
    }
    // The entry only depends on the repos that resolving this directory reads, not on those that
    // the resolution it is part of reads.
    var ownResolution = resolution.nested();
    PathFragment canonicalParent = canonicalDirectory(parent, ownResolution);
    if (canonicalParent == null) {
      return null;
    }
    PathFragment canonical =
        appendCanonicalSegment(canonicalParent, dir.getBaseName(), ownResolution);
    if (canonical == null) {
      return null;
    }
    var dependencies = ImmutableList.copyOf(ownResolution.dependencies);
    canonicalDirectories.put(dir, new CanonicalDirectory(canonical, dependencies));
    resolution.dependOnAll(dependencies);
    return canonical;
  }

  /**
   * Returns the canonical path of the given child of a canonical directory, resolved like {@link
   * FileSystem#appendSegment}, or null if it can't be resolved, e.g. because it doesn't exist.
   */
  @Nullable
  private PathFragment appendCanonicalSegment(
      PathFragment dir, String name, Resolution resolution) {
    PathFragment child = dir.getChild(name);
    resolution.nativeStatus = null;
    // Taken before the state of the repo is read, so that a concurrent change invalidates the
    // result.
    resolution.dependOn(child);
    if (isHeldInMemory(child)) {
      return child;
    }
    FileStatus stat = nativeFs.statNullable(child, /* followSymlinks= */ false);
    if (stat == null) {
      // The native file system fails the read in the same way.
      return null;
    }
    if (!stat.isSymbolicLink()) {
      resolution.nativeStatus = stat;
      return child;
    }
    return followSymlink(dir, child, resolution);
  }

  /**
   * Returns the canonical path that the given native symlink in the given canonical directory
   * resolves to, or null if it can't be resolved.
   */
  @Nullable
  private PathFragment followSymlink(PathFragment dir, PathFragment link, Resolution resolution) {
    resolution.nativeStatus = null;
    if (resolution.linksLeft[0]-- == 0) {
      return null;
    }
    PathFragment target;
    try {
      target = nativeFs.readSymbolicLink(link);
    } catch (IOException e) {
      // The symlink has been removed since it was found, which bumps the generation of its repo.
      return null;
    }
    // The directory is canonical, so the leading ".." segments of a relative target, which are the
    // only ones in a normalized path, can be applied to it lexically.
    PathFragment targetPath = dir.getRelative(target);
    PathFragment targetParent = targetPath.getParentDirectory();
    if (targetParent == null) {
      return targetPath;
    }
    PathFragment targetDir = canonicalDirectory(targetParent, resolution);
    return targetDir == null
        ? null
        : appendCanonicalSegment(targetDir, targetPath.getBaseName(), resolution);
  }

  /** The generation of a repo that a resolution read. */
  private record RepoGeneration(AtomicLong counter, long generation) {}

  /** A canonical directory and the generations of the repos that its resolution read. */
  private record CanonicalDirectory(PathFragment path, ImmutableList<RepoGeneration> dependencies) {
    boolean isCurrent() {
      for (var dependency : dependencies) {
        if (dependency.counter().get() != dependency.generation()) {
          return false;
        }
      }
      return true;
    }
  }

  /** The state of the resolution of a path through native symlinks. */
  private final class Resolution {
    // The number of symlinks that may still be followed, shared by all steps of a resolution so
    // that symlink loops end it.
    private final int[] linksLeft;
    private final ArrayList<RepoGeneration> dependencies = new ArrayList<>(2);
    // The native status of the path that the last step resolved to if it isn't a symlink.
    @Nullable private FileStatus nativeStatus;

    Resolution() {
      this(new int[] {MAX_SYMLINKS});
    }

    private Resolution(int[] linksLeft) {
      this.linksLeft = linksLeft;
    }

    Resolution nested() {
      return new Resolution(linksLeft);
    }

    /** Records the current generation of the repo of the given path, if any. */
    void dependOn(PathFragment path) {
      if (path.segmentCount() <= externalDirectorySegmentCount
          || !path.startsWith(externalDirectory)) {
        // Paths outside of the external directory only change between commands.
        return;
      }
      var counter =
          repoGenerations.computeIfAbsent(
              path.getSegment(externalDirectorySegmentCount), unused -> new AtomicLong());
      dependOn(new RepoGeneration(counter, counter.get()));
    }

    void dependOnAll(List<RepoGeneration> repoGenerations) {
      repoGenerations.forEach(this::dependOn);
    }

    private void dependOn(RepoGeneration repoGeneration) {
      for (int i = 0; i < dependencies.size(); i++) {
        var dependency = dependencies.get(i);
        if (dependency.counter() == repoGeneration.counter()) {
          // Keep the older generation, so that a result that read either is invalidated.
          if (repoGeneration.generation() < dependency.generation()) {
            dependencies.set(i, repoGeneration);
          }
          return;
        }
      }
      dependencies.add(repoGeneration);
    }
  }

  /**
   * Invalidates the canonical directories that were resolved through the repo of the given path,
   * or through any repo if the path contains the external directory.
   *
   * <p>This has to be called after the change, as a resolution that reads the old state while the
   * change is ongoing would otherwise be cached as current.
   */
  private void invalidateResolutionsThrough(PathFragment path) {
    if (externalDirectory.startsWith(path)) {
      repoGenerations.values().forEach(AtomicLong::incrementAndGet);
    } else if (path.startsWith(externalDirectory)) {
      invalidateResolutionsThrough(path.getSegment(externalDirectorySegmentCount));
    }
  }

  private void invalidateResolutionsThrough(String repoName) {
    // A resolution creates the counter before it reads the repo, so a missing counter means that
    // no current resolution has read it.
    var counter = repoGenerations.get(repoName);
    if (counter != null) {
      counter.incrementAndGet();
    }
  }

  @Override
  public void notifyModifiedByOtherProcess(PathFragment path) {
    invalidateResolutionsThrough(path);
  }

  @Override
  public boolean delete(PathFragment path) throws IOException {
    try {
      return fsForPath(path).delete(path);
    } finally {
      invalidateResolutionsThrough(path);
    }
  }

  @Override
  public byte[] getDigest(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).getDigest(p);
  }

  @Nullable
  @Override
  public byte[] getFastDigest(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).getFastDigest(p);
  }

  @Override
  public boolean supportsModifications(PathFragment path) {
    return fsForPath(path).supportsModifications(path);
  }

  @Override
  public boolean supportsSymbolicLinksNatively(PathFragment path) {
    return fsForPath(path).supportsSymbolicLinksNatively(path);
  }

  @Override
  public boolean supportsHardLinksNatively(PathFragment path) {
    return fsForPath(path).supportsHardLinksNatively(path);
  }

  @Override
  public boolean mayBeCaseOrNormalizationInsensitive() {
    return fsForPath(externalDirectory).mayBeCaseOrNormalizationInsensitive();
  }

  @Override
  public boolean createDirectory(PathFragment path) throws IOException {
    return fsForPath(path).createDirectory(path);
  }

  @Override
  public void createDirectoryAndParents(PathFragment path) throws IOException {
    fsForPath(path).createDirectoryAndParents(path);
  }

  @Override
  public long getFileSize(PathFragment path, boolean followSymlinks) throws IOException {
    if (followSymlinks && mayReachMemory(path)) {
      return stat(path, /* followSymlinks= */ true).getSize();
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).getFileSize(p, followSymlinks);
  }

  @Override
  public long getLastModifiedTime(PathFragment path, boolean followSymlinks) throws IOException {
    if (followSymlinks && mayReachMemory(path)) {
      return stat(path, /* followSymlinks= */ true).getLastModifiedTime();
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).getLastModifiedTime(p, followSymlinks);
  }

  @Override
  public void setLastModifiedTime(PathFragment path, long newTime) throws IOException {
    fsForPath(path).setLastModifiedTime(path, newTime);
  }

  @Override
  public FileStatus stat(PathFragment path, boolean followSymlinks) throws IOException {
    if (followSymlinks && mayReachMemory(path)) {
      FileStatus stat = statFollowingSymlinks(path, /* throwUnlessNotFound= */ true);
      if (stat == null) {
        throw new FileNotFoundException(path + " (No such file or directory)");
      }
      return stat;
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).stat(p, followSymlinks);
  }

  @Override
  public void createSymbolicLink(
      PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType hint)
      throws IOException {
    try {
      fsForPath(linkPath).createSymbolicLink(linkPath, targetFragment, hint);
    } finally {
      invalidateResolutionsThrough(linkPath);
    }
  }

  @Override
  public PathFragment readSymbolicLink(PathFragment path) throws IOException {
    var p = forReadNoFollow(path);
    return fsForPath(p).readSymbolicLink(p);
  }

  @Override
  public boolean hasExactSymlinkTarget(PathFragment path, PathFragment target) throws IOException {
    var p = forReadNoFollow(path);
    return fsForPath(p).hasExactSymlinkTarget(p, target);
  }

  @Override
  public String readSymbolicLinkRaw(PathFragment path) throws IOException {
    var p = forReadNoFollow(path);
    return fsForPath(p).readSymbolicLinkRaw(p);
  }

  @Override
  public boolean exists(PathFragment path, boolean followSymlinks) {
    if (followSymlinks && mayReachMemory(path)) {
      return statNullable(path, /* followSymlinks= */ true) != null;
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).exists(p, followSymlinks);
  }

  @Override
  public boolean exists(PathFragment path) {
    return exists(path, /* followSymlinks= */ true);
  }

  @Override
  public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
    var p = forDirectoryRead(path);
    return fsForPath(p).getDirectoryEntries(p);
  }

  @Override
  public boolean isReadable(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).isReadable(p);
  }

  @Override
  public void setReadable(PathFragment path, boolean readable) throws IOException {
    fsForPath(path).setReadable(path, readable);
  }

  @Override
  public boolean isWritable(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).isWritable(p);
  }

  @Override
  public void setWritable(PathFragment path, boolean writable) throws IOException {
    fsForPath(path).setWritable(path, writable);
  }

  @Override
  public boolean isExecutable(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).isExecutable(p);
  }

  @Override
  public void setExecutable(PathFragment path, boolean executable) throws IOException {
    fsForPath(path).setExecutable(path, executable);
  }

  @Override
  public InputStream getInputStream(PathFragment path) throws IOException {
    var p = forContentRead(path);
    return fsForPath(p).getInputStream(p);
  }

  @Override
  public SeekableByteChannel createReadWriteByteChannel(PathFragment path) throws IOException {
    return fsForPath(path).createReadWriteByteChannel(path);
  }

  @Override
  public OutputStream getOutputStream(PathFragment path, boolean append, boolean internal)
      throws IOException {
    return fsForPath(path).getOutputStream(path, append, internal);
  }

  @Override
  public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
    try {
      fsForPath(sourcePath).renameTo(sourcePath, targetPath);
    } finally {
      invalidateResolutionsThrough(sourcePath);
      invalidateResolutionsThrough(targetPath);
    }
  }

  @Override
  public void createFSDependentHardLink(PathFragment linkPath, PathFragment originalPath)
      throws IOException {
    fsForPath(originalPath).createFSDependentHardLink(linkPath, originalPath);
  }

  @Override
  public File getIoFile(PathFragment path) {
    return fsForPath(path).getIoFile(path);
  }

  @Override
  public java.nio.file.Path getNioPath(PathFragment path) {
    return fsForPath(path).getNioPath(path);
  }

  @Override
  public String getFileSystemType(PathFragment path) {
    return fsForPath(path).getFileSystemType(path);
  }

  @Override
  public byte[] getxattr(PathFragment path, String name, boolean followSymlinks)
      throws IOException {
    var p = followSymlinks ? forContentRead(path) : forReadNoFollow(path);
    return fsForPath(p).getxattr(p, name, followSymlinks);
  }

  @Nullable
  @Override
  public PathFragment resolveOneLink(PathFragment path) throws IOException {
    var p = forReadNoFollow(path);
    return fsForPath(p).resolveOneLink(p);
  }

  @Override
  public Path resolveSymbolicLinks(PathFragment path) throws IOException {
    var p = forContentRead(path);
    // Ensure that the return value doesn't leave the overlay file system.
    return getPath(fsForPath(p).resolveSymbolicLinks(p).asFragment());
  }

  @Nullable
  @Override
  public FileStatus statNullable(PathFragment path, boolean followSymlinks) {
    if (followSymlinks && mayReachMemory(path)) {
      try {
        return statFollowingSymlinks(path, /* throwUnlessNotFound= */ false);
      } catch (IOException e) {
        throw new IllegalStateException("statNullable is not expected to throw", e);
      }
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).statNullable(p, followSymlinks);
  }

  @Nullable
  @Override
  public FileStatus statIfFound(PathFragment path, boolean followSymlinks) throws IOException {
    if (followSymlinks && mayReachMemory(path)) {
      return statFollowingSymlinks(path, /* throwUnlessNotFound= */ true);
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).statIfFound(p, followSymlinks);
  }

  @Override
  public boolean isFile(PathFragment path, boolean followSymlinks) {
    if (followSymlinks && mayReachMemory(path)) {
      FileStatus stat = statNullable(path, /* followSymlinks= */ true);
      return stat != null && stat.isFile();
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).isFile(p, followSymlinks);
  }

  @Override
  public boolean isSpecialFile(PathFragment path, boolean followSymlinks) {
    if (followSymlinks && mayReachMemory(path)) {
      FileStatus stat = statNullable(path, /* followSymlinks= */ true);
      return stat != null && stat.isSpecialFile();
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).isSpecialFile(p, followSymlinks);
  }

  @Override
  public boolean isSymbolicLink(PathFragment path) {
    var p = forReadNoFollow(path);
    return fsForPath(p).isSymbolicLink(p);
  }

  @Override
  public boolean isDirectory(PathFragment path, boolean followSymlinks) {
    if (followSymlinks && mayReachMemory(path)) {
      FileStatus stat = statNullable(path, /* followSymlinks= */ true);
      return stat != null && stat.isDirectory();
    }
    var p = followSymlinks ? path : forReadNoFollow(path);
    return fsForPath(p).isDirectory(p, followSymlinks);
  }

  @Override
  public PathFragment readSymbolicLinkUnchecked(PathFragment path) throws IOException {
    var p = forReadNoFollow(path);
    return fsForPath(p).readSymbolicLinkUnchecked(p);
  }

  @Override
  public Collection<Dirent> readdir(PathFragment path, boolean followSymlinks) throws IOException {
    var p = forDirectoryRead(path);
    var fs = fsForPath(p);
    if (!followSymlinks || fs == externalFs || !mayReachMemory(p)) {
      return fs.readdir(p, followSymlinks);
    }
    // The native file system would follow a symlink into a repo held in memory to its native
    // directory, so symlinks are followed by this file system instead. Other entries cost no more
    // than with the native file system.
    var dirents = fs.readdir(p, /* followSymlinks= */ false);
    var result = ImmutableList.<Dirent>builderWithExpectedSize(dirents.size());
    for (var dirent : dirents) {
      if (dirent.getType() != Dirent.Type.SYMLINK) {
        result.add(dirent);
        continue;
      }
      FileStatus stat;
      try {
        stat =
            statFollowingSymlinks(p.getChild(dirent.getName()), /* throwUnlessNotFound= */ true);
      } catch (FileSymlinkLoopException e) {
        stat = null;
      }
      result.add(new Dirent(dirent.getName(), direntFromStat(stat)));
    }
    return result.build();
  }

  @Override
  public void chmod(PathFragment path, int mode) throws IOException {
    fsForPath(path).chmod(path, mode);
  }

  @Override
  public void createHardLink(PathFragment linkPath, PathFragment originalPath) throws IOException {
    fsForPath(linkPath).createHardLink(linkPath, originalPath);
  }

  @Override
  public void prefetchPackageAsync(PathFragment path, int maxDirs) {
    fsForPath(path).prefetchPackageAsync(path, maxDirs);
  }

  @Override
  @Nullable
  public ListenableFuture<Void> prefetchFileAsync(PathFragment path) {
    var p = forContentRead(path);
    return fsForPath(p).prefetchFileAsync(p);
  }

  @Override
  public PathFragment createTempDirectory(PathFragment parent, String prefix) throws IOException {
    return fsForPath(parent).createTempDirectory(parent, prefix);
  }

  private final class RemoteExternalFileSystem
      extends RemoteActionFileSystem.RemoteInMemoryFileSystem {

    RemoteExternalFileSystem(DigestHashFunction hashFunction) {
      super(hashFunction);
    }

    private RemoteActionExecutionContext makeRemoteContext(PathFragment relativePath) {
      String repoName = relativePath.subFragment(0, 1).getBaseName();
      var metadata =
          TracingMetadataUtils.buildMetadata(
              buildRequestId, commandId, repoName, /* actionMetadata= */ null);
      // Files in the remote external repo that Bazel reads are worth writing through to the
      // disk cache, as they are likely to be read again on future cold builds.
      return RemoteActionExecutionContext.create(metadata)
          .withReadCachePolicy(RemoteActionExecutionContext.CachePolicy.ANY_CACHE)
          .withWriteCachePolicy(RemoteActionExecutionContext.CachePolicy.ANY_CACHE);
    }

    private FileArtifactValue getMetadata(PathFragment path) throws IOException {
      var status = stat(path, /* followSymlinks= */ false);
      if (!status.isSymbolicLink()) {
        return ((RemoteActionFileSystem.RemoteInMemoryFileInfo) status).getMetadata();
      }
      return FileArtifactValue.createForUnresolvedSymlink(externalFs.getPath(path));
    }

    /**
     * The file that a read resolves to, with its metadata if the read takes it from memory rather
     * than from the prefetched copy on the native file system.
     */
    private record ResolvedRead(
        PathFragment path, @Nullable RemoteActionFileSystem.RemoteInMemoryFileInfo inMemoryFile) {}

    private ResolvedRead resolveRead(PathFragment path) throws IOException {
      // Symlinks are never prefetched to the native file system themselves, only the regular file
      // they resolve to, so follow them before reading a prefetched file. Either end of the chain
      // can be what makes the read eligible: a symlink named `helper.bzl` pointing at `helper.txt`
      // as well as one named `helper.txt` pointing at `helper.bzl`.
      boolean prefetched = shouldPrefetch(path);
      path = resolveSymbolicLinks(path).asFragment();
      if (prefetched || shouldPrefetch(path)) {
        return new ResolvedRead(path, null);
      }
      if (!(stat(path, /* followSymlinks= */ true)
          instanceof RemoteActionFileSystem.RemoteInMemoryFileInfo info)) {
        throw Errno.EISDIR.exception(path);
      }
      return new ResolvedRead(path, info);
    }

    /**
     * Downloads a file of a repo held in memory that a read would otherwise wait for, so that the
     * read takes its contents from memory.
     */
    @Override
    @Nullable
    public ListenableFuture<Void> prefetchFileAsync(PathFragment path) {
      ResolvedRead read;
      try {
        read = resolveRead(path);
        if (read.inMemoryFile() == null) {
          return null;
        }
        try (var downloadedFile =
            inputPrefetcher.openRepoFileIfAvailable(
                nativeFs.getPath(read.path()), read.inMemoryFile().getMetadata())) {
          if (downloadedFile != null) {
            return null;
          }
        }
      } catch (IOException e) {
        return null;
      }
      var relativePath = read.path().relativeTo(externalDirectory);
      var repoName = relativePath.getSegment(0);
      var repoReadContents = readContents.get(repoName);
      var info = read.inMemoryFile();
      var digest = DigestUtil.buildDigest(info.getMetadata().getDigest(), info.getSize());
      if (repoReadContents == null || getReadContents(repoName, digest) != null) {
        return null;
      }
      ListenableFuture<Void> download =
          Futures.transform(
              cache.downloadBlob(
                  makeRemoteContext(relativePath),
                  read.path().getPathString(),
                  /* execPath= */ null,
                  digest),
              contents -> {
                repoReadContents.put(digest, contents);
                reposWithNewReads.add(repoName);
                return (Void) null;
              },
              directExecutor());
      // A failed download is left to the read, which downloads the file again and reports it.
      return Futures.catching(download, Exception.class, e -> (Void) null, directExecutor());
    }

    @Override
    public InputStream getInputStream(PathFragment path) throws IOException {
      var read = resolveRead(path);
      path = read.path();
      var info = read.inMemoryFile();
      if (info == null) {
        return nativeFs.getInputStream(path);
      }
      var relativePath = path.relativeTo(externalDirectory);
      // The file may have been downloaded before, e.g. as an input of an action.
      var downloadedFile =
          inputPrefetcher.openRepoFileIfAvailable(nativeFs.getPath(path), info.getMetadata());
      if (downloadedFile != null) {
        return downloadedFile;
      }
      var repoName = relativePath.getSegment(0);
      var digest = DigestUtil.buildDigest(info.getMetadata().getDigest(), info.getSize());
      byte[] knownContents = getReadContents(repoName, digest);
      if (knownContents != null) {
        return new ByteArrayInputStream(knownContents);
      }
      reporter.post(
          new ExtendedEventHandler.FetchProgress() {
            @Override
            public String getResourceIdentifier() {
              return relativePath.getPathString();
            }

            @Override
            public String getProgress() {
              return "(%s)".formatted(bytesCountToDisplayString(info.getSize()));
            }

            @Override
            public boolean isFinished() {
              return false;
            }
          });
      try {
        var contentFuture =
            cache.downloadBlob(
                makeRemoteContext(relativePath),
                path.getPathString(),
                /* execPath= */ null,
                digest);
        waitForBulkTransfer(ImmutableList.of(contentFuture));
        byte[] contents = contentFuture.get();
        var repoReadContents = readContents.get(repoName);
        if (repoReadContents != null) {
          repoReadContents.put(digest, contents);
          reposWithNewReads.add(repoName);
        }
        return new ByteArrayInputStream(contents);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("interrupted while waiting for remote file transfer");
      } catch (BulkTransferException e) {
        throw remoteReadFailure(
            ImmutableSet.of(repoName),
            "%s/%s with digest %s"
                .formatted(
                    externalDirectory.getBaseName(), relativePath, DigestUtil.toString(digest)),
            e);
      } catch (ExecutionException e) {
        throw new IllegalStateException("waitForBulkTransfer should have thrown", e);
      } finally {
        reporter.post(
            new ExtendedEventHandler.FetchProgress() {
              @Override
              public String getResourceIdentifier() {
                return relativePath.getPathString();
              }

              @Override
              public String getProgress() {
                return "";
              }

              @Override
              public boolean isFinished() {
                return true;
              }
            });
      }
    }

    @Override
    public byte[] getDigest(PathFragment path) throws IOException {
      // All regular files in this file system are remote files, whose digest is known in advance
      // and returned by the base implementation of getFastDigest, which also correctly reports
      // errors such as EISDIR for paths that don't resolve to regular files. The base
      // implementation of getDigest would instead download the file contents to hash them.
      return getFastDigest(path);
    }
  }
}
