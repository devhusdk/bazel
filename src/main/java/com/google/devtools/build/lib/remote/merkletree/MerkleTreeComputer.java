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
package com.google.devtools.build.lib.remote.merkletree;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Predicates.alwaysFalse;
import static com.google.common.base.Predicates.alwaysTrue;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.util.concurrent.Futures.allAsList;
import static com.google.common.util.concurrent.Futures.immediateCancelledFuture;
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.common.util.concurrent.Futures.transform;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static com.google.devtools.build.lib.util.StringEncoding.internalToUnicode;
import static com.google.devtools.build.lib.vfs.PathFragment.HIERARCHICAL_COMPARATOR;
import static java.util.Comparator.comparing;
import static java.util.Map.entry;

import build.bazel.remote.execution.v2.Action;
import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.NodeProperties;
import build.bazel.remote.execution.v2.NodeProperty;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Iterators;
import com.google.common.collect.Lists;
import com.google.common.hash.HashCode;
import com.google.common.util.concurrent.AsyncCallable;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionInputHelper.BasicActionInput;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactPathResolver;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileStateType;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.LostInputsExecException;
import com.google.devtools.build.lib.actions.MissingDepExecException;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.StaticInputMetadataProvider;
import com.google.devtools.build.lib.actions.cache.VirtualActionInput;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.concurrent.TaskDeduplicator;
import com.google.devtools.build.lib.exec.SpawnRunner.SpawnExecutionContext;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.remote.Scrubber;
import com.google.devtools.build.lib.remote.Scrubber.SpawnScrubber;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext.CachePolicy;
import com.google.devtools.build.lib.remote.common.RemotePathResolver;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.TracingMetadataUtils;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.util.TestType;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.IOException;
import java.util.AbstractCollection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Computes a Merkle tree for a set of inputs, as expected by {@link Action#getInputRootDigest()}
 *
 * <p>Remote execution should allow a developer to run up to thousands of actions remotely in
 * parallel on a regular machine. As a result, this class is optimized with the following goals in
 * the order of decreasing importance:
 *
 * <ul>
 *   <li>Above all else, keep peak memory usage as low as possible so that Bazel doesn't OOM when
 *       running many remote execution actions in parallel. Allocations with sizes linear in the
 *       number of spawn inputs should be avoided if possible and kept as small as possible.
 *   <li>Make incremental builds as fast as possible.
 *   <li>Keep the size of caches kept between builds as small as possible.
 */
public final class MerkleTreeComputer {
  // This class achieves its goals via the following observations:
  //
  // * Incremental builds typically have a large number of cache hits and the only information about
  //   a Merkle tree needed to check for a cache hit is the root digest. We can thus avoid
  //   materializing the full tree unless the cache check fails.
  // * Certain special artifacts are known to form self-contained Merkle trees that never intersect
  //   with any other Merkle tree. This includes tree artifacts, runfiles directories and source
  //   directories. The Merkle trees for such artifacts can be computed and uploaded to the remote
  //   cache independently. Only their root digest has to be kept around for inclusion in other
  //   Merkle trees.
  // * FileArtifactValue's fully describe their contents and can thus be used as cache keys for
  //   inter-build caches. By using a weak reference for the key, they can be cleaned up
  //   automatically as soon as their contents change or they are no longer relevant.
  // * Instead of basing caching decisions on a particular remote cache TTL, we can optimistically
  //   assume that every blob that has been uploaded is still in the cache if we support a mode in
  //   which all blobs can be forcibly recomputed and re-uploaded on missing digests.
  // * While the inputs of a spawn naturally form a map of paths to contents, this map doesn't have
  //   to be materialized in memory. Instead, it suffices to maintain a list of inputs that is
  //   sorted by lazily computed paths. This drastically reduces peak memory usage.
  // * When visiting the inputs of a spawn in hierarchical order, once a directory is left once,
  //   it will never be entered again. At that point, the proto describing it can be built and
  //   digested and intermediate structures are no longer needed.

  private static final NodeProperties TOOL_NODE_PROPERTIES =
      NodeProperties.newBuilder()
          .addProperties(NodeProperty.newBuilder().setName("bazel_tool_input"))
          .build();
  private static final ImmutableList<Map.Entry<PathFragment, ActionInput>> END_OF_INPUTS_SENTINEL =
      ImmutableList.of(entry(PathFragment.EMPTY_FRAGMENT, VirtualActionInput.EMPTY_MARKER));
  private static final PathFragment ROOT_FAKE_PATH_SEGMENT = PathFragment.create("root");

  // Run with reduced parallelism in tests to reproduce potential deadlocks more easily.
  private static final int MERKLE_TREE_POOL_SIZE =
      Math.min(
          TestType.isInTest() ? 4 : Integer.MAX_VALUE, Runtime.getRuntime().availableProcessors());

  // Building Merkle trees mostly involves computing hashes of protos and is thus CPU-bound.
  // A remote cache lookup can't start before its Merkle tree is built, so these threads run at a
  // higher priority than the local actions that would otherwise starve them while all cores are
  // busy. The JVM only maps Java thread priorities to the OS on some platforms, notably Windows.
  private static final ExecutorService MERKLE_TREE_BUILD_POOL =
      Executors.newFixedThreadPool(
          MERKLE_TREE_POOL_SIZE,
          Thread.ofPlatform()
              .name("merkle-tree-build-", 0)
              .priority(Thread.MAX_PRIORITY)
              .factory());

  // Listing a source directory and digesting its files is I/O-bound and runs on this pool, so that
  // the build pool only does CPU-bound work and never waits for the file system: a subtree that is
  // already cached doesn't queue behind a source directory that is still being read.
  private static final ExecutorService MERKLE_TREE_DIGEST_POOL =
      Executors.newFixedThreadPool(
          MERKLE_TREE_POOL_SIZE,
          Thread.ofPlatform()
              .name("merkle-tree-digest-", 0)
              .priority(Thread.MAX_PRIORITY)
              .factory());

  // The number of files of a source directory digested by one task on the digest pool.
  private static final int SOURCE_DIRECTORY_DIGEST_BATCH_SIZE = 64;

  // The source directories that are listed or digested at once. A listed directory holds an input
  // per file until its tree is built, so a directory is only listed once an earlier one has been
  // digested, rather than all directories that spawns need being listed first.
  private static final ConcurrencyLimiter SOURCE_DIRECTORY_LIMITER =
      new ConcurrencyLimiter(MERKLE_TREE_POOL_SIZE);

  // Uploading Merkle trees mostly involves waiting on networking futures, for which virtual threads
  // are ideal.
  @SuppressWarnings("AllowVirtualThreads")
  private static final ExecutorService MERKLE_TREE_UPLOAD_POOL =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("merkle-tree-upload-", 0).factory());

  // Keyed on FileArtifactValue-like object describing the contents of the subtree. Since weak keys
  // imply identity comparison, the key type can't be just FileArtifactValue as not every aggregate
  // input has a FileArtifactValue that is retained alongside its contents.
  private static final Cache<Object, MerkleTree.RootOnly> persistentToolSubTreeCache =
      Caffeine.newBuilder().weakKeys().build();
  private static final Cache<Object, MerkleTree.RootOnly> persistentNonToolSubTreeCache =
      Caffeine.newBuilder().weakKeys().build();

  // Keyed on a value that describes the contents of the subtree and compares by value. This finds
  // the subtree of an aggregate input whose metadata is equal to, but not the same instance as, the
  // one used by an earlier computation, e.g. a tree artifact with unchanged contents whose
  // generating action reran or a tracked source directory whose metadata was recreated. Unlike weak
  // keys, these keys don't track the lifetime of the metadata, so the cache is bounded.
  private static final Cache<ContentKey, MerkleTree.RootOnly> persistentContentSubTreeCache =
      Caffeine.newBuilder().maximumSize(100_000).build();

  // @GuardedBy("MerkleTreeComputer.class") for writes, reads use double-checked locking.
  @Nullable private static volatile Scrubber lastScrubber;

  private final DigestUtil digestUtil;
  @Nullable private final MerkleTreeUploader merkleTreeUploader;
  private final String buildRequestId;
  private final String commandId;
  private final String workspaceName;
  private final Digest emptyDigest;
  private final MerkleTree.Uploadable emptyTree;
  private final TaskDeduplicator<InFlightCacheKey, InFlightAttributes, MerkleTree.RootOnly>
      inFlightComputations = new TaskDeduplicator<>();
  private final AtomicLong inFlightComputationSequence = new AtomicLong();
  @Nullable private volatile Consumer<Collection<?>> sortedInputsObserver;
  // Cache keys retain file metadata, so bound them by input count and the command lifetime.
  private final Cache<ExternalSubtreeKey, MerkleTree.RootOnly> externalSubtreeCache =
      Caffeine.newBuilder()
          .maximumWeight(8_000_000)
          .<ExternalSubtreeKey, MerkleTree.RootOnly>weigher(
              (key, root) -> 1 + key.inputs.length / 2)
          .build();

  public MerkleTreeComputer(
      DigestUtil digestUtil,
      @Nullable MerkleTreeUploader remoteExecutionCache,
      String buildRequestId,
      String commandId,
      String workspaceName) {
    this.digestUtil = digestUtil;
    this.merkleTreeUploader = remoteExecutionCache;
    this.buildRequestId = buildRequestId;
    this.commandId = commandId;
    this.workspaceName = workspaceName;
    var emptyBlob = new byte[0];
    this.emptyDigest = digestUtil.compute(emptyBlob);
    this.emptyTree =
        new MerkleTree.Uploadable(
            new MerkleTree.RootOnly.BlobsUploaded(emptyDigest, 0, 0), ImmutableSortedMap.of());
  }

  /**
   * Specifies which blobs should be retained in the Merkle tree.
   *
   * <p>The constants are ordered from the weakest to the strongest policy: the result of a
   * computation performed with a given policy also satisfies every preceding one. Deduplication of
   * ongoing sub-Merkle tree computations relies on this order to decide whether an ongoing
   * computation can be joined.
   */
  public enum BlobPolicy {
    /**
     * No blobs are retained and the returned MerkleTree is a {@link MerkleTree.RootOnly}.
     *
     * <p>This is the most lightweight policy. It always suffices when checking for a remote cache
     * hit and may suffice for remote execution when a cache hit is expected.
     */
    DISCARD,

    /**
     * Retains all blobs in the tree that aren't contained in subtrees that have already been
     * uploaded.
     *
     * <p>Only blobs that have been uploaded to the remote cache during the lifetime of the Bazel
     * server are omitted from this tree. This usually suffices for remote execution unless the
     * remote cache loses entries.
     */
    KEEP,

    /**
     * Retains all blobs in the tree and also forces the reupload of all subtrees.
     *
     * <p>This is only needed in exceptional cases, such as when the remote cache has lost entries
     * while the Bazel server is running.
     */
    KEEP_AND_REUPLOAD,
  }

  /**
   * The key type for the cache used to deduplicate ongoing computations and possibly uploading of
   * sub-Merkle trees.
   *
   * @param cacheKey the value describing the contents of the aggregate {@link ActionInput} that
   *     forms the subtree, compared by value
   * @param isTool whether the subtree consists of tool inputs
   * @param uploadBlobs whether the blobs in this tree will be uploaded
   * @param unmappedExecPath the exec path of the aggregate input, included only when path mapping
   *     is used and reusing an ongoing computation for an identical mapped subtree with a different
   *     unmapped exec path would be incorrect (currently only because the failure case of a lost
   *     input depends on the unmapped path)
   */
  private record InFlightCacheKey(
      Object cacheKey,
      boolean isTool,
      boolean uploadBlobs,
      @Nullable PathFragment unmappedExecPath) {}

  /**
   * The key of {@link #persistentContentSubTreeCache}.
   *
   * @param content a value that describes the contents of the subtree, compared by value
   * @param isTool whether the subtree consists of tool inputs
   */
  private record ContentKey(Object content, boolean isTool) {}

  /**
   * The in-flight key of a source directory and, if its metadata has a digest, its content key.
   *
   * <p>With source directory tracking, the metadata of a source directory has a digest of the
   * relative path and digest of every file below it, which is all that its subtree consists of.
   * Without tracking, the metadata only consists of a modification time. Unrelated directories may
   * share it, hence the exec path, and the contents of a directory may change without changing it,
   * e.g. when a file is edited in place, so it can't find a subtree by value.
   */
  private record SourceDirectoryKey(PathFragment execPath, FileArtifactValue metadata) {}

  /**
   * Describes what an ongoing sub-Merkle tree computation produces, which determines whether other
   * computations can join it, and whether those that join wait for the file system.
   */
  private static final class InFlightAttributes {
    private final BlobPolicy blobPolicy;
    private final long sequenceNumber;
    // Whether the computation may wait for a source directory to be read, see Pending. Null until
    // the thread that started the computation has done its in-memory part.
    @Nullable private volatile Boolean readsSourceDirectories;

    /**
     * @param blobPolicy the policy the computation was started with
     * @param sequenceNumber a number assigned before the computation is registered, so that a
     *     computation started before a given call to {@link #computeIfAbsent} has a lower number
     *     than the one that call assigns to itself
     */
    InFlightAttributes(BlobPolicy blobPolicy, long sequenceNumber) {
      this.blobPolicy = blobPolicy;
      this.sequenceNumber = sequenceNumber;
    }

    BlobPolicy blobPolicy() {
      return blobPolicy;
    }

    long sequenceNumber() {
      return sequenceNumber;
    }

    /** Whether a computation that is still running may wait for a source directory. */
    boolean readsSourceDirectories() {
      // Not knowing yet is treated like knowing that it may, so that a joining spawn never holds
      // its sorted inputs while the file system is read.
      return !Boolean.FALSE.equals(readsSourceDirectories);
    }
  }

  /**
   * Whether an ongoing computation with the attributes {@code ongoing} produces a result that also
   * satisfies a call with the attributes {@code requested}.
   */
  private static boolean canJoin(InFlightAttributes ongoing, InFlightAttributes requested) {
    // BlobPolicy constants are ordered from the weakest to the strongest policy, so an ongoing
    // computation is reusable if its policy retains at least as much as the requested one. In
    // particular, a KEEP_AND_REUPLOAD computation never joins a KEEP one, which wouldn't reupload
    // the blobs that the remote cache lost.
    if (ongoing.blobPolicy().compareTo(requested.blobPolicy()) < 0) {
      return false;
    }
    // A KEEP_AND_REUPLOAD computation additionally has to reupload the blobs after the request
    // discovered that they are missing. An ongoing computation that started earlier may already
    // have uploaded them before they were lost, so only a later one will do.
    return requested.blobPolicy() != BlobPolicy.KEEP_AND_REUPLOAD
        || ongoing.sequenceNumber() > requested.sequenceNumber();
  }

  /**
   * Builds a Merkle tree for the inputs of a {@link Spawn}.
   *
   * @param toolInputs the set of paths of inputs that are considered tools. Note that these paths
   *     are not exec paths, but those returned as keys by {@link
   *     com.google.devtools.build.lib.exec.SpawnInputExpander#getInputMapping}, i.e., they have
   *     already been subject to path mapping and runfiles tree as well as tree artifact expansion.
   *     Callers have to ensure that paths within an aggregate artifact are either all tools or all
   *     non-tools.
   * @param scrubber the invocation-global scrubber, or null if no scrubbing should be performed
   * @param blobPolicy used to decide which blobs should be retained in the returned Merkle tree. If
   *     {@code KEEP_AND_REUPLOAD} is used, all blobs in the tree are retained and the resulting
   *     Merkle tree will be a {@link MerkleTree.Uploadable}.
   * @throws LostInputsExecException if inputs to this spawn that are remote-only have been
   *     discovered to be missing from the remote cache. Action or build rewinding may be able to
   *     recover from this.
   */
  public MerkleTree buildForSpawn(
      Spawn spawn,
      Set<PathFragment> toolInputs,
      @Nullable Scrubber scrubber,
      SpawnExecutionContext spawnExecutionContext,
      RemotePathResolver remotePathResolver,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException, LostInputsExecException {
    try (SilentCloseable c = Profiler.instance().profile("MerkleTreeComputer.buildForSpawn")) {
      return doBuildForSpawn(
          spawn, toolInputs, scrubber, spawnExecutionContext, remotePathResolver, blobPolicy);
    }
  }

  private MerkleTree doBuildForSpawn(
      Spawn spawn,
      Set<PathFragment> toolInputs,
      @Nullable Scrubber scrubber,
      SpawnExecutionContext spawnExecutionContext,
      RemotePathResolver remotePathResolver,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException, LostInputsExecException {
    // The scrubber is a per-invocation setting and invocations do not overlap, so it can be tracked
    // in a static variable.
    if (!Objects.equals(scrubber, lastScrubber)) {
      synchronized (MerkleTreeComputer.class) {
        if (!Objects.equals(scrubber, lastScrubber)) {
          persistentToolSubTreeCache.invalidateAll();
          persistentNonToolSubTreeCache.invalidateAll();
          persistentContentSubTreeCache.invalidateAll();
          lastScrubber = scrubber;
        }
      }
    }
    // Add output directories to inputs so that they are created as empty directories by the
    // executor. The spec only requires the executor to create the parent directory of an output
    // directory, which differs from the behavior of both local and sandboxed execution.
    var outputDirectories =
        spawn.getOutputFiles().stream()
            .filter(output -> output instanceof Artifact artifact && artifact.isTreeArtifact())
            .map(outputDir -> new EmptyInputDirectory((Artifact) outputDir))
            .collect(toImmutableList());
    var metadata =
        TracingMetadataUtils.buildMetadata(
            buildRequestId, commandId, "subtree", spawn.getResourceOwner());
    var remoteActionExecutionContext =
        RemoteActionExecutionContext.create(
            spawn,
            spawnExecutionContext,
            metadata,
            CachePolicy.REMOTE_CACHE_ONLY,
            // Inputs missing from the remote cache may be uploaded from the disk cache.
            CachePolicy.DISK_CACHE_ONLY);
    Predicate<PathFragment> isToolInput;
    if (toolInputs.isEmpty() || remotePathResolver.getWorkingDirectory().isEmpty()) {
      isToolInput = toolInputs::contains;
    } else {
      isToolInput =
          path -> toolInputs.contains(path.relativeTo(remotePathResolver.getWorkingDirectory()));
    }
    var spawnScrubber = scrubber != null ? scrubber.forSpawn(spawn) : null;
    SortedInputsSupplier sortInputs =
        () -> {
          // Reduce peak memory usage by avoiding the allocation of intermediate arrays and sorted
          // map, as well as the prolonged retention of mapped paths. All of these can be
          // reconstructed on-the-fly while iterating over the inputs, only the sorted order has to
          // be retained.
          var allInputs =
              ImmutableList.sortedCopyOf(
                  comparing(
                      input -> getOutputPath(input, remotePathResolver, spawn.getPathMapper()),
                      HIERARCHICAL_COMPARATOR),
                  concat(spawn.getInputFiles().toList(), outputDirectories));
          List<ActionInput> inputsToBuild = allInputs;
          if (blobPolicy == BlobPolicy.DISCARD && toolInputs.isEmpty() && scrubber == null) {
            inputsToBuild =
                collapseExternalSubtrees(
                    allInputs,
                    spawn.getPathMapper(),
                    spawnExecutionContext.getInputMetadataProvider(),
                    spawnExecutionContext.getPathResolver());
          }
          return immediateFuture(
              Lists.transform(
                  inputsToBuild,
                  input ->
                      entry(
                          getOutputPath(input, remotePathResolver, spawn.getPathMapper()),
                          input)));
        };
    try {
      // Sorting the inputs and building the tree are CPU-bound, so they run on the build pool
      // rather than on the potentially many threads that call this method.
      return getFromFuture(
          Futures.submitAsync(
              () -> {
                try {
                  return build(
                          sortInputs,
                          /* knownSubTrees= */ ImmutableMap.of(),
                          isToolInput,
                          spawnScrubber,
                          spawnExecutionContext.getInputMetadataProvider(),
                          spawnExecutionContext.getPathResolver(),
                          remoteActionExecutionContext,
                          blobPolicy)
                      .future();
                } catch (IOException e) {
                  throw new WrappedException(e);
                } catch (InterruptedException e) {
                  throw new WrappedException(e);
                }
              },
              MERKLE_TREE_BUILD_POOL));
    } catch (BulkTransferException e) {
      e.getLostArtifacts(spawnExecutionContext.getInputMetadataProvider()::getInput)
          .throwIfNotEmpty();
      throw e;
    }
  }

  /** Paths compare by value, while immutable file metadata compares by identity. */
  private static final class ExternalSubtreeKey {
    private final PathFragment directory;
    private final Object[] inputs;
    private final int hash;

    ExternalSubtreeKey(PathFragment directory, Object[] inputs) {
      this.directory = directory;
      this.inputs = inputs;
      int hash = directory.hashCode();
      for (int i = 0; i < inputs.length; i += 2) {
        hash = 31 * (31 * hash + inputs[i].hashCode()) + System.identityHashCode(inputs[i + 1]);
      }
      this.hash = hash;
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object obj) {
      if (!(obj instanceof ExternalSubtreeKey other)
          || hash != other.hash
          || !directory.equals(other.directory)
          || inputs.length != other.inputs.length) {
        return false;
      }
      for (int i = 0; i < inputs.length; i += 2) {
        if (!inputs[i].equals(other.inputs[i]) || inputs[i + 1] != other.inputs[i + 1]) {
          return false;
        }
      }
      return true;
    }
  }

  /**
   * Reuses repository source trees shared by spawns that only need their input root digest.
   *
   * <p>Inputs are grouped by their mapped path, which is the order they are sorted in, and a group
   * is only collapsed if the path mapper leaves every path in it unchanged.
   */
  private List<ActionInput> collapseExternalSubtrees(
      List<ActionInput> sortedInputs,
      PathMapper pathMapper,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver pathResolver)
      throws IOException, InterruptedException {
    List<ActionInput> collapsed = null;
    for (int start = 0; start < sortedInputs.size(); ) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      var path = pathMapper.map(sortedInputs.get(start).getExecPath());
      if (path.segmentCount() < 3 || !path.getSegment(0).equals("external")) {
        if (collapsed != null) {
          collapsed.add(sortedInputs.get(start));
        }
        start++;
        continue;
      }
      var directory = path.subFragment(0, 2);
      int end = start + 1;
      while (end < sortedInputs.size()
          && pathMapper.map(sortedInputs.get(end).getExecPath()).startsWith(directory)) {
        end++;
      }
      var inputs = sortedInputs.subList(start, end);
      var sourceArtifactMetadata = new SourceArtifactMetadata(inputs.size());
      var key =
          externalSubtreeKey(
              directory, inputs, pathMapper, metadataProvider, sourceArtifactMetadata);
      if (key == null) {
        if (collapsed != null) {
          collapsed.addAll(inputs);
        }
      } else {
        var root = externalSubtreeCache.getIfPresent(key);
        if (root == null) {
          root =
              buildWithPrecomputedSubTrees(
                      ImmutableMap.of(),
                      Lists.transform(
                          inputs, input -> entry(input.getExecPath().relativeTo(directory), input)),
                      alwaysFalse(),
                      /* spawnScrubber= */ null,
                      metadataProvider,
                      sourceArtifactMetadata,
                      pathResolver,
                      BlobPolicy.DISCARD)
                  .root();
          externalSubtreeCache.put(key, root);
        }
        if (collapsed == null) {
          collapsed = new ArrayList<>(sortedInputs.size());
          collapsed.addAll(sortedInputs.subList(0, start));
        }
        collapsed.add(new PrecomputedDirectory(directory, root));
      }
      start = end;
    }
    return collapsed != null ? collapsed : sortedInputs;
  }

  @Nullable
  private static ExternalSubtreeKey externalSubtreeKey(
      PathFragment directory,
      List<ActionInput> inputs,
      PathMapper pathMapper,
      InputMetadataProvider metadataProvider,
      SourceArtifactMetadata sourceArtifactMetadata)
      throws IOException, InterruptedException {
    var refs = new Object[2 * inputs.size()];
    for (int i = 0; i < inputs.size(); i++) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      if (!(inputs.get(i) instanceof Artifact artifact)
          || !artifact.isSourceArtifact()
          || !pathMapper.map(artifact.getExecPath()).equals(artifact.getExecPath())) {
        return null;
      }
      FileArtifactValue metadata = getInputMetadata(metadataProvider, artifact);
      if (metadata == null
          || metadata.getType() != FileStateType.REGULAR_FILE
          || metadata.getDigest() == null) {
        return null;
      }
      sourceArtifactMetadata.put(i, metadata);
      refs[2 * i] = artifact.getExecPath();
      refs[2 * i + 1] = metadata;
    }
    return new ExternalSubtreeKey(directory, refs);
  }

  private static final class PrecomputedDirectory extends BasicActionInput {
    private final PathFragment path;
    private final MerkleTree.RootOnly root;

    PrecomputedDirectory(PathFragment path, MerkleTree.RootOnly root) {
      this.path = path;
      this.root = root;
    }

    @Override
    public PathFragment getExecPath() {
      return path;
    }

    @Override
    public String getExecPathString() {
      return path.getPathString();
    }
  }

  private static PathFragment getOutputPath(
      ActionInput input, RemotePathResolver remotePathResolver, PathMapper pathMapper) {
    return remotePathResolver
        .getWorkingDirectory()
        .getRelative(pathMapper.map(input.getExecPath()));
  }

  /**
   * An {@link ActionInput} that is a child of another one at a given relative path.
   *
   * <p>This is used as a memory optimization as it avoids storing full absolute paths for children
   * of a source directory.
   */
  private static class ChildActionInput extends BasicActionInput {
    private final ActionInput parent;
    private final String relativePath;
    // Set by explodeAndDigestDirectory before the tree is built.
    @Nullable private Digest digest;

    ChildActionInput(ActionInput parent, PathFragment relativePath) {
      this.parent = parent;
      // Unwrap the PathFragment to save memory - it is not retained elsewhere.
      this.relativePath = relativePath.getPathString();
    }

    @Override
    public PathFragment getExecPath() {
      return parent.getExecPath().getRelative(relativePath);
    }

    @Override
    public String getExecPathString() {
      return getExecPath().getPathString();
    }
  }

  static Path resolveInputPath(ActionInput input, RemoteActionExecutionContext context) {
    // Trees built by buildForFiles have no spawn. Their inputs carry the file paths directly.
    var spawnContext = context.getSpawnExecutionContext();
    return resolveInputPath(
        input, spawnContext == null ? PATH_ACTION_INPUT_RESOLVER : spawnContext.getPathResolver());
  }

  private static Path resolveInputPath(ActionInput input, ArtifactPathResolver pathResolver) {
    if (input instanceof ChildActionInput child) {
      // Read children from the directory that was enumerated. A cached external repository can
      // be available through the parent artifact without a corresponding execroot symlink.
      return pathResolver.toPath(child.parent).getRelative(child.relativePath);
    }
    return pathResolver.toPath(input);
  }

  /**
   * Adapts a {@link Path} to an {@link ActionInput}.
   *
   * <p>This is only used for remote repository execution and tests and thus its memory usage
   * doesn't matter.
   */
  private static class PathActionInput extends BasicActionInput {
    private final PathFragment execPath;
    private final Path path;

    PathActionInput(PathFragment execPath, Path path) {
      this.execPath = execPath;
      this.path = path;
    }

    @Override
    public PathFragment getExecPath() {
      return execPath;
    }

    @Override
    public String getExecPathString() {
      return execPath.getPathString();
    }

    Path getPath() {
      return path;
    }
  }

  private static final ArtifactPathResolver PATH_ACTION_INPUT_RESOLVER =
      new ArtifactPathResolver() {
        @Override
        public Path toPath(ActionInput actionInput) {
          return ((PathActionInput) actionInput).getPath();
        }

        @Override
        public Path convertPath(Path path) {
          throw new UnsupportedOperationException();
        }

        @Override
        public Root transformRoot(Root root) {
          throw new UnsupportedOperationException();
        }
      };

  /**
   * Builds a Merkle tree for a set of files and their logical paths.
   *
   * <p>The only use outside testing is by repository rules. Use {@link #buildForSpawn} for
   * everything else.
   */
  public MerkleTree.Uploadable buildForFiles(Map<PathFragment, Path> inputs)
      throws IOException, InterruptedException {
    try (SilentCloseable c = Profiler.instance().profile("MerkleTreeComputer.buildForFiles")) {
      var sortedInputs =
          Lists.transform(
              ImmutableList.sortedCopyOf(
                  Map.Entry.comparingByKey(HIERARCHICAL_COMPARATOR), inputs.entrySet()),
              e -> entry(e.getKey(), new PathActionInput(e.getKey(), e.getValue())));
      // BlobPolicy.KEEP_AND_REUPLOAD always results in a MerkleTree.Uploadable.
      return (MerkleTree.Uploadable)
          getFromFuture(
              build(
                      () -> immediateFuture(sortedInputs),
                      /* knownSubTrees= */ ImmutableMap.of(),
                      alwaysFalse(),
                      /* spawnScrubber= */ null,
                      StaticInputMetadataProvider.empty(),
                      PATH_ACTION_INPUT_RESOLVER,
                      /* remoteActionExecutionContext= */ null,
                      BlobPolicy.KEEP_AND_REUPLOAD)
                  .future());
    }
  }

  /**
   * Builds the tree of the inputs that {@code sortedInputsSupplier} returns.
   *
   * <p>The sorted inputs, and the metadata of their source artifacts, take memory proportional to
   * the number of inputs. They are held by the build pool thread that works on them, which computes
   * the subtrees of uncached tree artifacts and runfiles trees inline, so there are about as many
   * as the pool has threads, however many spawns wait for their trees: --jobs can be in the
   * hundreds. While a subtree waits for a source directory to be listed and digested, which takes
   * arbitrarily long, they are dropped rather than retained, and the inputs are sorted again once
   * all subtrees are known. A permit held while waiting would instead make spawns whose subtrees
   * are cached wait for the file system. Subtrees that only wait for in-memory work of another
   * thread or for their upload are awaited with the sorted inputs, which is cheaper than sorting
   * them again; a spawn that uploads its subtrees keeps its whole tree for its own upload anyway.
   *
   * <p>Must be called on a build pool thread, unless the inputs contain no aggregate inputs.
   *
   * @param knownSubTrees the subtrees of aggregate inputs that an earlier attempt computed
   */
  private Pending<MerkleTree> build(
      SortedInputsSupplier sortedInputsSupplier,
      ImmutableMap<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
          knownSubTrees,
      Predicate<PathFragment> isToolInput,
      @Nullable SpawnScrubber spawnScrubber,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException {
    var sortedInputsFuture = sortedInputsSupplier.compute();
    if (!sortedInputsFuture.isDone()) {
      // A source directory is being listed and digested. Its files contain no aggregate inputs,
      // so the tree is built as soon as they are known.
      return new Pending<>(
          Futures.transformAsync(
              sortedInputsFuture,
              sortedInputs -> {
                try {
                  return buildSorted(
                          sortedInputs,
                          sortedInputsSupplier,
                          knownSubTrees,
                          isToolInput,
                          spawnScrubber,
                          metadataProvider,
                          artifactPathResolver,
                          remoteActionExecutionContext,
                          blobPolicy)
                      .future();
                } catch (IOException e) {
                  throw new WrappedException(e);
                } catch (InterruptedException e) {
                  throw new WrappedException(e);
                }
              },
              MERKLE_TREE_BUILD_POOL),
          /* readsSourceDirectories= */ true);
    }
    Collection<? extends Map.Entry<PathFragment, ? extends ActionInput>> sortedInputs;
    try {
      sortedInputs = Futures.getDone(sortedInputsFuture);
    } catch (ExecutionException e) {
      return Pending.failed(e.getCause());
    } catch (CancellationException e) {
      return Pending.cancelled();
    }
    return buildSorted(
        sortedInputs,
        sortedInputsSupplier,
        knownSubTrees,
        isToolInput,
        spawnScrubber,
        metadataProvider,
        artifactPathResolver,
        remoteActionExecutionContext,
        blobPolicy);
  }

  private Pending<MerkleTree> buildSorted(
      Collection<? extends Map.Entry<PathFragment, ? extends ActionInput>> sortedInputs,
      SortedInputsSupplier sortedInputsSupplier,
      ImmutableMap<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
          knownSubTrees,
      Predicate<PathFragment> isToolInput,
      @Nullable SpawnScrubber spawnScrubber,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException {
    var observer = sortedInputsObserver;
    if (observer != null) {
      observer.accept(sortedInputs);
    }
    var sourceArtifactMetadata = new SourceArtifactMetadata(sortedInputs.size());
    var subTrees =
        precomputeSubTrees(
            sortedInputs,
            knownSubTrees,
            isToolInput,
            metadataProvider,
            sourceArtifactMetadata,
            artifactPathResolver,
            remoteActionExecutionContext,
            blobPolicy);
    var aggregateInputs = ImmutableList.copyOf(subTrees.keySet());
    var subTreeFutures =
        subTrees.values().stream().map(Pending::future).collect(toImmutableList());
    if (subTreeFutures.stream().allMatch(Future::isDone)) {
      ImmutableMap<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
          subTreeRoots;
      try {
        subTreeRoots = subTreeRoots(aggregateInputs, Futures.getDone(allAsList(subTreeFutures)));
      } catch (ExecutionException e) {
        return Pending.failed(e.getCause());
      } catch (CancellationException e) {
        return Pending.cancelled();
      }
      return new Pending<>(
          immediateFuture(
              buildWithPrecomputedSubTrees(
                  subTreeRoots,
                  sortedInputs,
                  isToolInput,
                  spawnScrubber,
                  metadataProvider,
                  sourceArtifactMetadata,
                  artifactPathResolver,
                  blobPolicy)),
          /* readsSourceDirectories= */ false);
    }
    if (subTrees.values().stream()
        .anyMatch(subTree -> !subTree.future().isDone() && subTree.readsSourceDirectories())) {
      // Drop the sorted inputs while the file system is read. The lambda must not capture
      // sortedInputs or sourceArtifactMetadata.
      return new Pending<>(
          Futures.transformAsync(
              allAsList(subTreeFutures),
              roots -> {
                try {
                  return build(
                          sortedInputsSupplier,
                          subTreeRoots(aggregateInputs, roots),
                          isToolInput,
                          spawnScrubber,
                          metadataProvider,
                          artifactPathResolver,
                          remoteActionExecutionContext,
                          blobPolicy)
                      .future();
                } catch (IOException e) {
                  throw new WrappedException(e);
                } catch (InterruptedException e) {
                  throw new WrappedException(e);
                }
              },
              MERKLE_TREE_BUILD_POOL),
          /* readsSourceDirectories= */ true);
    }
    return new Pending<>(
        Futures.transform(
            allAsList(subTreeFutures),
            roots -> {
              try {
                return buildWithPrecomputedSubTrees(
                    subTreeRoots(aggregateInputs, roots),
                    sortedInputs,
                    isToolInput,
                    spawnScrubber,
                    metadataProvider,
                    sourceArtifactMetadata,
                    artifactPathResolver,
                    blobPolicy);
              } catch (IOException e) {
                throw new WrappedException(e);
              } catch (InterruptedException e) {
                throw new WrappedException(e);
              }
            },
            MERKLE_TREE_BUILD_POOL),
        /* readsSourceDirectories= */ false);
  }

  private static ImmutableMap<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
      subTreeRoots(
          List<Map.Entry<PathFragment, ? extends ActionInput>> aggregateInputs,
          List<MerkleTree.RootOnly> roots) {
    var subTreeRoots =
        ImmutableMap.<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
            builderWithExpectedSize(roots.size());
    for (int i = 0; i < roots.size(); i++) {
      subTreeRoots.put(aggregateInputs.get(i), roots.get(i));
    }
    return subTreeRoots.buildKeepingLast();
  }

  /**
   * Makes the computer pass every collection of inputs that it sorts to {@code observer}, so that
   * tests can check when it is no longer retained.
   */
  @VisibleForTesting
  void setSortedInputsObserverForTesting(Consumer<Collection<?>> observer) {
    this.sortedInputsObserver = observer;
  }

  /**
   * A computation that may still be ongoing.
   *
   * @param readsSourceDirectories whether the computation may wait for a source directory to be
   *     listed and digested, rather than only for in-memory work or uploads; see {@link #build}
   */
  private record Pending<T>(ListenableFuture<T> future, boolean readsSourceDirectories) {
    static <T> Pending<T> done(T value) {
      return new Pending<>(immediateFuture(value), /* readsSourceDirectories= */ false);
    }

    static <T> Pending<T> failed(Throwable t) {
      return new Pending<>(immediateFailedFuture(t), /* readsSourceDirectories= */ false);
    }

    static <T> Pending<T> cancelled() {
      return new Pending<>(immediateCancelledFuture(), /* readsSourceDirectories= */ false);
    }
  }

  private MerkleTree buildWithPrecomputedSubTrees(
      ImmutableMap<? extends Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
          subTreeRoots,
      Collection<? extends Map.Entry<PathFragment, ? extends ActionInput>> sortedInputs,
      Predicate<PathFragment> isToolInput,
      @Nullable SpawnScrubber spawnScrubber,
      InputMetadataProvider metadataProvider,
      SourceArtifactMetadata sourceArtifactMetadata,
      ArtifactPathResolver artifactPathResolver,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException {
    if (sortedInputs.isEmpty()) {
      return emptyTree;
    }

    long inputFiles = 0;
    long inputBytes = 0;
    var blobs =
        new TreeMap<
            /* Digest | FileArtifactValue */ Object,
            /* byte[] | ActionInput | DeterministicWriter */ Object>(
            MerkleTree.Uploadable.DIGEST_AND_METADATA_COMPARATOR);
    Deque<Directory.Builder> directoryStack = new ArrayDeque<>();
    directoryStack.push(Directory.newBuilder());

    PathFragment currentParent = PathFragment.EMPTY_FRAGMENT;
    PathFragment lastSourceDirPath = null;
    Map.Entry<PathFragment, ? extends ActionInput> lastEntry = null;
    int index = -1;
    for (var entry : Iterables.concat(sortedInputs, END_OF_INPUTS_SENTINEL)) {
      index++;
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }

      PathFragment path = entry.getKey();
      // The same path may appear multiple times if the inputs are outputs of shared actions,
      // if identical inputs are not deduplicated or if path mapping maps artifacts from
      // different configurations to the same path. Only stage the first one as we assume
      // that the inputs have been validated before.
      if (lastEntry != null && path.equals(lastEntry.getKey())) {
        continue;
      }
      lastEntry = entry;
      if (spawnScrubber != null && spawnScrubber.shouldOmitInput(path)) {
        continue;
      }
      if (lastSourceDirPath != null) {
        if (path.startsWith(lastSourceDirPath)) {
          // The input is part of a source directory that has already been added to the tree.
          continue;
        }
        lastSourceDirPath = null;
      }
      ActionInput input = entry.getValue();
      PathFragment newParent = path.getParentDirectory();
      if (!currentParent.equals(newParent)) {
        PathFragment commonPrefix;
        PathFragment fragmentToPop;
        if (newParent != null) {
          commonPrefix = findCommonPrefix(currentParent, newParent);
          fragmentToPop = currentParent.relativeTo(commonPrefix);
        } else {
          fragmentToPop = ROOT_FAKE_PATH_SEGMENT.getRelative(currentParent);
          // Unused.
          commonPrefix = null;
        }
        for (String dirToPop : fragmentToPop.splitToListOfSegments().reverse()) {
          byte[] directoryBlob = directoryStack.pop().build().toByteArray();
          Digest directoryBlobDigest = digestUtil.compute(directoryBlob);
          if (blobPolicy != BlobPolicy.DISCARD && directoryBlobDigest.getSizeBytes() != 0) {
            blobs.putIfAbsent(directoryBlobDigest, directoryBlob);
          }
          inputBytes += directoryBlobDigest.getSizeBytes();
          var topDirectory = directoryStack.peek();
          if (topDirectory == null) {
            if (blobPolicy == BlobPolicy.DISCARD) {
              // Make sure that we didn't unnecessarily retain any blobs.
              checkState(blobs.isEmpty());
              return new MerkleTree.RootOnly.BlobsDiscarded(
                  directoryBlobDigest, inputFiles, inputBytes);
            } else {
              return new MerkleTree.Uploadable(
                  new MerkleTree.RootOnly.BlobsUploaded(
                      directoryBlobDigest, inputFiles, inputBytes),
                  blobs);
            }
          }
          topDirectory
              .addDirectoriesBuilder()
              .setName(internalToUnicode(dirToPop))
              .setDigest(directoryBlobDigest);
        }
        for (int i = 0; i < newParent.segmentCount() - commonPrefix.segmentCount(); i++) {
          directoryStack.push(Directory.newBuilder());
        }
        currentParent = newParent;
      }

      Directory.Builder currentDirectory = checkNotNull(directoryStack.peek());
      String name = internalToUnicode(path.getBaseName());
      var nodeProperties = isToolInput.test(path) ? TOOL_NODE_PROPERTIES : null;

      switch (input) {
        case Artifact.SpecialArtifact specialArtifact
            when specialArtifact.isTreeArtifact() || specialArtifact.isRunfilesTree() -> {
          var subTreeRoot =
              Preconditions.checkNotNull(subTreeRoots.get(entry), "missing subtree for %s", input);
          currentDirectory.addDirectoriesBuilder().setName(name).setDigest(subTreeRoot.digest());
          inputFiles += subTreeRoot.inputFiles();
          inputBytes += subTreeRoot.inputBytes();
        }
        case Artifact.SpecialArtifact symlink when symlink.isSymlink() -> {
          var metadata =
              checkNotNull(
                  getInputMetadata(metadataProvider, symlink), "missing metadata: %s", symlink);
          var builder =
              currentDirectory
                  .addSymlinksBuilder()
                  .setName(name)
                  .setTarget(internalToUnicode(metadata.getUnresolvedSymlinkTarget()));
          if (nodeProperties != null) {
            builder.setNodeProperties(nodeProperties);
          }
          inputFiles++;
        }
        case Artifact fileOrSourceDirectory -> {
          var metadata = sourceArtifactMetadata.get(index);
          if (metadata == null) {
            metadata =
                checkNotNull(
                    getInputMetadata(metadataProvider, fileOrSourceDirectory),
                    "missing metadata: %s",
                    fileOrSourceDirectory);
          }
          if (metadata.getType() == FileStateType.DIRECTORY) {
            var subTreeRoot =
                Preconditions.checkNotNull(
                    subTreeRoots.get(entry), "missing subtree for %s", input);
            currentDirectory.addDirectoriesBuilder().setName(name).setDigest(subTreeRoot.digest());
            inputFiles += subTreeRoot.inputFiles();
            inputBytes += subTreeRoot.inputBytes();
            // The source directory subsumes all children paths, which may be staged separately as
            // individual files or subdirectories. We rely on the inputs being sorted such that a
            // path is directly succeeded by all its children.
            // Note that this has subtle implications for the distinction between tool/non-tool
            // inputs:
            // - If a directory is added as a tool, then all files in it will be considered as tools
            //   by the worker logic and are included in the combined worker hash. This applies even
            //   if a file in that directory is also added as a non-tool input and thus skipping
            //   over that file here is correct.
            // - If a directory is added as a non-tool and a file in it is added as a tool, then
            //   the file (but not the rest of the directory) will be considered as a tool and
            //   included in the combined worker hash by the worker logic. However, since the file
            //   is skipped over in the current method, its FileNode is not marked as a tool. Since
            //   the worker hash still tracks the file, this doesn't cause staleness issues.
            //   However, if the RE backend relies on the bazel_tool_input NodeProperty, it may
            //   attempt to replace the file while the worker is still running, which can cause
            //   issues.
            //   TODO: Improve test coverage for remote persistent workers to catch these edge cases
            //    and either fix them or prevent an action from having a directory as well as a file
            //    in it as separate inputs.
            lastSourceDirPath = path;
          } else {
            var digest = DigestUtil.buildDigest(metadata.getDigest(), metadata.getSize());
            addFile(currentDirectory, name, digest, nodeProperties);
            if (blobPolicy != BlobPolicy.DISCARD && digest.getSizeBytes() != 0) {
              // If there is both a Digest and a FileArtifactValue key for the same content, prefer
              // the FileArtifactValue as it is retained anyway.
              blobs.put(metadata, fileOrSourceDirectory);
            }
            inputFiles++;
            inputBytes += digest.getSizeBytes();
          }
        }
        case VirtualActionInput virtualActionInput -> {
          var digest = digestUtil.compute(virtualActionInput);
          addFile(currentDirectory, name, digest, nodeProperties);
          if (blobPolicy != BlobPolicy.DISCARD && digest.getSizeBytes() != 0) {
            blobs.putIfAbsent(digest, virtualActionInput);
          }
          inputFiles++;
          inputBytes += digest.getSizeBytes();
        }
        case PrecomputedDirectory directory -> {
          var root = directory.root;
          currentDirectory.addDirectoriesBuilder().setName(name).setDigest(root.digest());
          inputFiles += root.inputFiles();
          inputBytes += root.inputBytes();
        }
        case EmptyInputDirectory ignored ->
            currentDirectory.addDirectoriesBuilder().setName(name).setDigest(emptyDigest);
        case null -> {
          // This is a sentinel value for an empty file. This case only occurs when this method is
          // called from computeForRunfilesTreeIfAbsent.
          addFile(currentDirectory, name, emptyDigest, nodeProperties);
          inputFiles++;
        }
        default -> {
          // The input is not represented by a known subtype of ActionInput. Bare ActionInputs
          // arise from exploded source directories, repository rules or tests.
          var digest =
              input instanceof ChildActionInput child
                  ? checkNotNull(child.digest, "missing digest for %s", child)
                  : computeDigest(input, artifactPathResolver);
          addFile(currentDirectory, name, digest, nodeProperties);
          if (blobPolicy != BlobPolicy.DISCARD && digest.getSizeBytes() != 0) {
            blobs.putIfAbsent(digest, input);
          }
          inputFiles++;
          inputBytes += digest.getSizeBytes();
        }
      }
    }

    throw new IllegalStateException("not reached");
  }

  /** Returns the subtrees of the aggregate inputs, in the order of the inputs. */
  private Map<Map.Entry<PathFragment, ? extends ActionInput>, Pending<MerkleTree.RootOnly>>
      precomputeSubTrees(
          Collection<? extends Map.Entry<PathFragment, ? extends ActionInput>> sortedInputs,
          ImmutableMap<Map.Entry<PathFragment, ? extends ActionInput>, MerkleTree.RootOnly>
              knownSubTrees,
          Predicate<PathFragment> isToolInput,
          InputMetadataProvider metadataProvider,
          SourceArtifactMetadata sourceArtifactMetadata,
          ArtifactPathResolver artifactPathResolver,
          RemoteActionExecutionContext remoteActionExecutionContext,
          BlobPolicy blobPolicy)
          throws IOException, InterruptedException {
    var subTrees =
        new LinkedHashMap<
            Map.Entry<PathFragment, ? extends ActionInput>, Pending<MerkleTree.RootOnly>>();
    int index = -1;
    for (var entry : sortedInputs) {
      index++;
      var subTree =
          maybeCacheSubtree(
              entry.getValue(),
              index,
              entry.getKey(),
              knownSubTrees.get(entry),
              isToolInput,
              metadataProvider,
              sourceArtifactMetadata,
              artifactPathResolver,
              remoteActionExecutionContext,
              blobPolicy);
      if (subTree != null) {
        subTrees.put(entry, subTree);
      }
    }
    return subTrees;
  }

  @Nullable
  private Pending<MerkleTree.RootOnly> maybeCacheSubtree(
      @Nullable ActionInput input,
      int index,
      PathFragment mappedExecPath,
      @Nullable MerkleTree.RootOnly knownSubTree,
      Predicate<PathFragment> isToolInput,
      InputMetadataProvider metadataProvider,
      SourceArtifactMetadata sourceArtifactMetadata,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws IOException, InterruptedException {
    return switch (input) {
      case Artifact artifact
          when knownSubTree != null && (artifact.isTreeArtifact() || artifact.isRunfilesTree()) ->
          Pending.done(knownSubTree);
      case Artifact artifact when artifact.isTreeArtifact() ->
          computeForTreeArtifactIfAbsent(
              artifact.getExecPath(),
              metadataProvider.getTreeMetadata(artifact),
              mappedExecPath,
              isToolInput,
              metadataProvider,
              artifactPathResolver,
              remoteActionExecutionContext,
              blobPolicy);
      case Artifact artifact when artifact.isRunfilesTree() ->
          computeForRunfilesTreeIfAbsent(
              metadataProvider.getRunfilesMetadata(artifact),
              mappedExecPath,
              isToolInput,
              metadataProvider,
              artifactPathResolver,
              remoteActionExecutionContext,
              blobPolicy);
      case Artifact artifact when artifact.isSourceArtifact() -> {
        var metadata =
            checkNotNull(
                getInputMetadata(metadataProvider, artifact), "missing metadata: %s", artifact);
        // Whether a source artifact is a directory is only known from its metadata. Keep the
        // metadata so that the tree doesn't have to be built with a second lookup per source file.
        sourceArtifactMetadata.put(index, metadata);
        if (metadata.getType() != FileStateType.DIRECTORY) {
          yield null;
        }
        if (knownSubTree != null) {
          yield Pending.done(knownSubTree);
        }
        var sourceDirectoryKey = new SourceDirectoryKey(artifact.getExecPath(), metadata);
        yield computeIfAbsent(
            metadata,
            sourceDirectoryKey,
            metadata.getDigest() != null ? sourceDirectoryKey : null,
            // Source artifacts are not path mapped.
            /* unmappedExecPath= */ null,
            () -> explodeAndDigestDirectory(artifact, artifactPathResolver),
            isToolInput.test(mappedExecPath),
            metadataProvider,
            artifactPathResolver,
            remoteActionExecutionContext,
            blobPolicy);
      }
      case null, default -> null;
    };
  }

  private Pending<MerkleTree.RootOnly> computeForRunfilesTreeIfAbsent(
      RunfilesArtifactValue runfilesArtifactValue,
      PathFragment mappedExecPath,
      Predicate<PathFragment> isToolInput,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws InterruptedException {
    // A runfiles tree contains either only tool inputs or only non-tool inputs. It always contains
    // at least one artifact at its canonical location: the executable for which it has been
    // created.
    var artifactAtCanonicalLocation =
        checkNotNull(
            getOneElement(
                runfilesArtifactValue
                    .getRunfilesTree()
                    .getArtifactsAtCanonicalLocationsForLogging()),
            "runfiles tree contains no artifacts at canonical location: %s",
            mappedExecPath);
    var fullPath =
        mappedExecPath
            .getChild(workspaceName)
            .getRelative(artifactAtCanonicalLocation.getRunfilesPath());
    boolean isTool = isToolInput.test(fullPath);
    // mappedExecPath and isToolInput must not be used below as they aren't part of the cache key -
    // use isTool instead.
    return computeIfAbsent(
        // The metadata is a field of the RunfilesArtifactValue and thus just as suitable as a weak
        // key, but hashes and compares in constant time, whereas RunfilesArtifactValue does so in
        // time linear in the size of the runfiles tree.
        runfilesArtifactValue.getMetadata(),
        runfilesArtifactValue.getMetadata(),
        // The runfiles metadata fingerprints files with constant metadata by path only, so it
        // doesn't describe their contents.
        /* contentKey= */ null,
        // Runfiles metadata already encodes the exec path of the root.
        /* unmappedExecPath= */ null,
        () ->
            immediateFuture(
                ImmutableList.sortedCopyOf(
                    Map.Entry.comparingByKey(HIERARCHICAL_COMPARATOR),
                    // Values in this entry set may be null, which represents an empty runfile.
                    runfilesArtifactValue.getRunfilesTree().getMapping().entrySet())),
        isTool,
        metadataProvider,
        artifactPathResolver,
        remoteActionExecutionContext,
        blobPolicy);
  }

  private Pending<MerkleTree.RootOnly> computeForTreeArtifactIfAbsent(
      PathFragment unmappedExecPath,
      TreeArtifactValue treeArtifactValue,
      PathFragment mappedExecPath,
      Predicate<PathFragment> isToolInput,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws InterruptedException {
    // A tree artifact contains either only tool inputs or only non-tool inputs.
    boolean isTool =
        !treeArtifactValue.getChildren().isEmpty()
            && isToolInput.test(
                mappedExecPath.getRelative(
                    treeArtifactValue.getChildren().first().getParentRelativePath()));
    // mappedExecPath and isToolInput must not be used below as they aren't part of the cache key -
    // use isTool instead.
    var contentKey = treeContentKey(treeArtifactValue);
    return computeIfAbsent(
        // This must not be replaced by treeArtifactValue.getMetadata() as the latter returns a new
        // instance on every call and is thus unusable as an identity-compared weak key.
        treeArtifactValue,
        contentKey != null ? contentKey : treeArtifactValue,
        contentKey,
        unmappedExecPath,
        () ->
            immediateFuture(
                Lists.transform(
                    ImmutableList.sortedCopyOf(
                        comparing(
                            Artifact.TreeFileArtifact::getParentRelativePath,
                            HIERARCHICAL_COMPARATOR),
                        treeArtifactValue.getChildren()),
                    child -> entry(child.getParentRelativePath(), child))),
        isTool,
        metadataProvider,
        artifactPathResolver,
        remoteActionExecutionContext,
        blobPolicy);
  }

  /**
   * Returns a value that describes the contents of a tree artifact, or null if its digest doesn't.
   *
   * <p>The digest of a tree artifact covers the parent-relative path and the digest of every child,
   * which is all that the subtree consists of, but falls back to the modification time for children
   * without a digest.
   */
  @Nullable
  private static HashCode treeContentKey(TreeArtifactValue treeArtifactValue) {
    for (var metadata : treeArtifactValue.getChildValues().values()) {
      if (metadata.getDigest() == null) {
        return null;
      }
    }
    return HashCode.fromBytes(treeArtifactValue.getDigest());
  }

  /**
   * The metadata of the source artifacts among a sorted collection of inputs, by the position of
   * the artifact in iteration order.
   *
   * <p>Not thread-safe: it is filled before the first read.
   */
  private static final class SourceArtifactMetadata {
    private final int inputCount;
    // Allocated when the first source artifact is seen. This is one reference per input, which is
    // as much as the sorted collection of inputs itself and released as soon as the tree is built.
    @Nullable private FileArtifactValue[] metadataByIndex;

    SourceArtifactMetadata(int inputCount) {
      this.inputCount = inputCount;
    }

    void put(int index, FileArtifactValue metadata) {
      if (metadataByIndex == null) {
        metadataByIndex = new FileArtifactValue[inputCount];
      }
      metadataByIndex[index] = metadata;
    }

    @Nullable
    FileArtifactValue get(int index) {
      return metadataByIndex == null ? null : metadataByIndex[index];
    }
  }

  /**
   * Returns the inputs of a tree, sorted.
   *
   * <p>It is called again if a subtree waits for a source directory, so that the sorted inputs
   * aren't retained meanwhile; see {@link #build}. An exploded source directory has no subtrees, so
   * it is never listed twice.
   */
  private interface SortedInputsSupplier {
    ListenableFuture<? extends Collection<? extends Map.Entry<PathFragment, ? extends ActionInput>>>
        compute() throws IOException, InterruptedException;
  }

  /**
   * Performs a cached computation of the sub-Merkle tree for the given aggregate input.
   *
   * <p>A computation that this call starts runs on the calling build pool thread, so that a spawn
   * whose tree artifacts and runfiles trees aren't cached yet doesn't have to wait for another
   * thread, and thus sort its inputs again, to build them; see {@link #build}. It only hands off
   * the listing of source directories and uploads.
   *
   * @param cacheKey a value that is retained for as long as the contents of the aggregate input are
   *     current. The persistent caches use it as a weak and thus identity-compared key, which only
   *     works if it is a retained instance.
   * @param inFlightKey a value that fully describes the contents of the aggregate input while it is
   *     being computed. The in-flight cache compares it by value, so among the eligible values
   *     prefer the one with the cheapest {@link #hashCode} and {@link #equals}.
   * @param contentKey a value that describes the contents of the aggregate input whenever it is
   *     equal and compares by value, or null if there is none. It finds the subtree in {@link
   *     #persistentContentSubTreeCache}.
   * @param unmappedExecPath the exec path of the aggregate input before path mapping to be added to
   *     the cache key, null if this aggregate input is not subject to path mapping or the metadata
   *     already includes the path
   */
  private Pending<MerkleTree.RootOnly> computeIfAbsent(
      Object cacheKey,
      Object inFlightKey,
      @Nullable Object contentKey,
      @Nullable PathFragment unmappedExecPath,
      SortedInputsSupplier sortedInputsSupplier,
      boolean isTool,
      InputMetadataProvider metadataProvider,
      ArtifactPathResolver artifactPathResolver,
      @Nullable RemoteActionExecutionContext remoteActionExecutionContext,
      BlobPolicy blobPolicy)
      throws InterruptedException {
    var persistentCache = isTool ? persistentToolSubTreeCache : persistentNonToolSubTreeCache;
    var persistentContentKey = contentKey != null ? new ContentKey(contentKey, isTool) : null;
    if (blobPolicy == BlobPolicy.KEEP_AND_REUPLOAD) {
      persistentCache.invalidate(cacheKey);
      if (persistentContentKey != null) {
        persistentContentSubTreeCache.invalidate(persistentContentKey);
      }
    } else {
      var cachedRoot = getPersistentRoot(persistentCache, cacheKey, persistentContentKey);
      if (cachedRoot != null
          && (blobPolicy == BlobPolicy.DISCARD
              || cachedRoot instanceof MerkleTree.RootOnly.BlobsUploaded)) {
        return Pending.done(cachedRoot);
      }
    }
    // Uploading computations are kept under a separate key so that a DISCARD computation never
    // joins one: its future only completes after the upload, whereas building the tree again only
    // costs local work.
    var uploadBlobs = blobPolicy != BlobPolicy.DISCARD;
    // When the upload of a path mapped tree artifact is shared between two actions that each have
    // that tree artifact as an input under a different unmmapped exec path, CacheNotFoundExceptions
    // triggered by evicted remote cache entries could be reported with the wrong unmapped exec
    // path. We currently avoid this by including the unmapped exec path in the cache key for this
    // case. Surfacing the mapped path in CNFEs and unmapping when calling
    // BulkTransferException.getLostArtifacts has been considered, but is far more complex and only
    // relevant for the uncommon no-DISCARD case.
    var key =
        new InFlightCacheKey(
            inFlightKey, isTool, uploadBlobs, uploadBlobs ? unmappedExecPath : null);
    SubtreeComputation computation =
        () -> {
          // A concurrent computation may have completed and populated the persistent cache after
          // this one had already passed the check above. Recheck it to avoid unnecessary work.
          var cachedRoot = getPersistentRoot(persistentCache, cacheKey, persistentContentKey);
          if (cachedRoot != null
              && (blobPolicy == BlobPolicy.DISCARD
                  || cachedRoot instanceof MerkleTree.RootOnly.BlobsUploaded)) {
            return Pending.done(cachedRoot);
          }
          // Subtrees either consist entirely of tool inputs or don't contain any. The same
          // applies to scrubbed inputs.
          var merkleTree =
              build(
                  sortedInputsSupplier,
                  /* knownSubTrees= */ ImmutableMap.of(),
                  isTool ? alwaysTrue() : alwaysFalse(),
                  /* spawnScrubber= */ null,
                  metadataProvider,
                  artifactPathResolver,
                  remoteActionExecutionContext,
                  blobPolicy);
          return new Pending<>(
              transform(
                  merkleTree.future(),
                  tree -> {
                    if (tree instanceof MerkleTree.Uploadable uploadable) {
                      try {
                        if (merkleTreeUploader != null) {
                          merkleTreeUploader.ensureInputsPresent(
                              remoteActionExecutionContext,
                              uploadable,
                              blobPolicy == BlobPolicy.KEEP_AND_REUPLOAD);
                        }
                      } catch (IOException e) {
                        throw new WrappedException(e);
                      } catch (InterruptedException e) {
                        throw new WrappedException(e);
                      }
                    }
                    // Move the computed root to the persistent cache so that it can be reused by
                    // later builds.
                    putPersistentRoot(persistentCache, cacheKey, persistentContentKey, tree.root());
                    return tree.root();
                  },
                  // Without blobs to upload, only the cache is updated, which is cheap enough to do
                  // on the thread that built the tree, and lets an inline computation complete
                  // before this method returns.
                  uploadBlobs ? MERKLE_TREE_UPLOAD_POOL : directExecutor()),
              merkleTree.readsSourceDirectories());
        };
    // The sequence number is claimed before the computation is registered, so every computation
    // that is already ongoing at this point has a lower one.
    var attributes =
        new InFlightAttributes(blobPolicy, inFlightComputationSequence.getAndIncrement());
    var joined = new InFlightAttributes[1];
    var result = SettableFuture.<MerkleTree.RootOnly>create();
    var started = new boolean[1];
    var future =
        inFlightComputations.execute(
            key,
            attributes,
            /* canJoin= */ ongoing -> {
              if (!canJoin(ongoing, attributes)) {
                return false;
              }
              joined[0] = ongoing;
              return true;
            },
            // The deduplicator doesn't allow running the computation inline, so start it below.
            () -> {
              started[0] = true;
              return result;
            });
    if (!started[0]) {
      return new Pending<>(future, joined[0].readsSourceDirectories());
    }
    Pending<MerkleTree.RootOnly> pending;
    try {
      pending = computation.compute();
    } catch (InterruptedException e) {
      // This thread builds a spawn that has been cancelled, but other spawns may have joined the
      // computation since it started. Finish it on the pool for them, unless there are none.
      result.setFuture(
          Futures.submitAsync(
              () -> {
                try {
                  return computation.compute().future();
                } catch (IOException e2) {
                  throw new WrappedException(e2);
                } catch (InterruptedException e2) {
                  throw new WrappedException(e2);
                }
              },
              MERKLE_TREE_BUILD_POOL));
      future.cancel(/* mayInterruptIfRunning= */ true);
      throw e;
    } catch (IOException e) {
      result.setException(new WrappedException(e));
      return new Pending<>(future, /* readsSourceDirectories= */ false);
    } catch (RuntimeException | Error e) {
      result.setException(e);
      return new Pending<>(future, /* readsSourceDirectories= */ false);
    }
    attributes.readsSourceDirectories = pending.readsSourceDirectories();
    result.setFuture(pending.future());
    return new Pending<>(future, pending.readsSourceDirectories());
  }

  /** The part of a subtree computation that runs on the thread that starts it. */
  private interface SubtreeComputation {
    Pending<MerkleTree.RootOnly> compute() throws IOException, InterruptedException;
  }

  @Nullable
  private static MerkleTree.RootOnly getPersistentRoot(
      Cache<Object, MerkleTree.RootOnly> persistentCache,
      Object cacheKey,
      @Nullable ContentKey contentKey) {
    var root = persistentCache.getIfPresent(cacheKey);
    if (root != null || contentKey == null) {
      return root;
    }
    root = persistentContentSubTreeCache.getIfPresent(contentKey);
    if (root != null) {
      // Later lookups for the same instance take the cheaper identity path.
      putPersistentRoot(persistentCache, cacheKey, /* contentKey= */ null, root);
    }
    return root;
  }

  private static void putPersistentRoot(
      Cache<Object, MerkleTree.RootOnly> persistentCache,
      Object cacheKey,
      @Nullable ContentKey contentKey,
      MerkleTree.RootOnly root) {
    // Don't downgrade a cached root from one indicating that its blobs have been uploaded.
    BiFunction<Object, MerkleTree.RootOnly, MerkleTree.RootOnly> merge =
        (unused, oldRoot) -> oldRoot instanceof MerkleTree.RootOnly.BlobsUploaded ? oldRoot : root;
    persistentCache.asMap().compute(cacheKey, merge);
    if (contentKey != null) {
      persistentContentSubTreeCache.asMap().compute(contentKey, merge);
    }
  }

  /**
   * Like {@link InputMetadataProvider#getInputMetadata}, but propagates interrupts instead of
   * turning them into an {@link IllegalStateException}.
   *
   * <p>A shared subtree computation runs on the thread of the spawn that started it. When that
   * spawn is cancelled, the interrupt has to reach {@link #computeIfAbsent} as such so that the
   * computation is finished on the pool for the spawns that joined it, rather than failing them.
   */
  @Nullable
  private static FileArtifactValue getInputMetadata(
      InputMetadataProvider metadataProvider, ActionInput input)
      throws IOException, InterruptedException {
    try {
      return metadataProvider.getInputMetadataChecked(input);
    } catch (MissingDepExecException e) {
      throw new IllegalStateException(e);
    }
  }

  private static <T> T getFromFuture(Future<T> future) throws IOException, InterruptedException {
    try {
      return future.get();
    } catch (InterruptedException e) {
      future.cancel(/* mayInterruptIfRunning= */ true);
      throw e;
    } catch (CancellationException e) {
      // TODO(b/173153395): Drop the cause when the crashes with dynamic execution have been
      // diagnosed.
      var interruptedException = new InterruptedException();
      interruptedException.initCause(e);
      throw interruptedException;
    } catch (ExecutionException e) {
      if (e.getCause() instanceof WrappedException wrappedException) {
        wrappedException.unwrapAndThrow();
        // Not reached.
      }
      Throwables.throwIfUnchecked(e.getCause());
      throw new IllegalStateException(e);
    }
  }

  private static void addFile(
      Directory.Builder directory,
      String name,
      Digest digest,
      @Nullable NodeProperties nodeProperties) {
    var builder =
        directory
            .addFilesBuilder()
            .setName(name)
            .setDigest(digest)
            // We always treat files as executable since Bazel will `chmod 555` on the output
            // files of an action within ActionOutputMetadataStore#getMetadata after action
            // execution if no metadata was injected. We can't use real executable bit of the
            // file until this behavior is changed. See
            // https://github.com/bazelbuild/bazel/issues/13262 for more details.
            .setIsExecutable(true);
    if (nodeProperties != null) {
      builder.setNodeProperties(nodeProperties);
    }
  }

  private static PathFragment findCommonPrefix(PathFragment path1, PathFragment path2) {
    int commonSegments = 0;
    var segments2 = path2.segments().iterator();
    for (String segment : path1.segments()) {
      if (!segments2.hasNext()) {
        break;
      }
      String segment2 = segments2.next();
      if (!segment.equals(segment2)) {
        break;
      }
      commonSegments++;
    }
    return path1.subFragment(0, commonSegments);
  }

  private Digest computeDigest(ActionInput input, ArtifactPathResolver artifactPathResolver)
      throws IOException {
    var resolvedPath = resolveInputPath(input, artifactPathResolver);
    return digestUtil.compute(resolvedPath, resolvedPath.stat());
  }

  /**
   * Explodes a source directory and digests its files in parallel on the digest pool, which a
   * single thread building the subtree would otherwise do one by one while it waits for the file
   * system.
   */
  private ListenableFuture<Collection<Map.Entry<PathFragment, ActionInput>>>
      explodeAndDigestDirectory(Artifact dir, ArtifactPathResolver pathResolver) {
    return SOURCE_DIRECTORY_LIMITER.submit(() -> doExplodeAndDigestDirectory(dir, pathResolver));
  }

  private ListenableFuture<Collection<Map.Entry<PathFragment, ActionInput>>>
      doExplodeAndDigestDirectory(Artifact dir, ArtifactPathResolver pathResolver) {
    return Futures.transformAsync(
        Futures.submit(
            () -> {
              try {
                return explodeDirectory(dir, pathResolver);
              } catch (IOException e) {
                throw new WrappedException(e);
              } catch (InterruptedException e) {
                throw new WrappedException(e);
              }
            },
            MERKLE_TREE_DIGEST_POOL),
        inputs -> {
          // Set once a batch fails, so that the others stop rather than digest files of a
          // directory that fails anyway.
          var failed = new AtomicBoolean();
          var batches = new ArrayList<ListenableFuture<Void>>();
          for (var batch :
              Iterables.partition(inputs.values(), SOURCE_DIRECTORY_DIGEST_BATCH_SIZE)) {
            batches.add(
                Futures.submit(
                    () -> {
                      try {
                        digestBatch(batch, pathResolver, failed);
                      } catch (IOException e) {
                        failed.set(true);
                        throw new WrappedException(e);
                      } catch (RuntimeException e) {
                        failed.set(true);
                        throw e;
                      } catch (InterruptedException e) {
                        throw new WrappedException(e);
                      }
                      return null;
                    },
                    MERKLE_TREE_DIGEST_POOL));
          }
          // Wait for all batches even if one fails, so that the directory only gives up its turn
          // in SOURCE_DIRECTORY_LIMITER once none of them digests files anymore, then fail with
          // the first failure. If the directory is no longer needed, cancelling the result
          // interrupts the batches, which stop after the file they digest.
          return Futures.whenAllComplete(batches)
              .call(
                  () -> {
                    for (var batch : batches) {
                      var unused = Futures.getDone(batch);
                    }
                    return inputs.entrySet();
                  },
                  directExecutor());
        },
        directExecutor());
  }

  private void digestBatch(
      List<ActionInput> batch, ArtifactPathResolver pathResolver, AtomicBoolean failed)
      throws IOException, InterruptedException {
    for (var input : batch) {
      if (failed.get()) {
        return;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      var child = (ChildActionInput) input;
      child.digest = computeDigest(child, pathResolver);
    }
  }

  private static ImmutableSortedMap<PathFragment, ActionInput> explodeDirectory(
      Artifact dir, ArtifactPathResolver pathResolver) throws IOException, InterruptedException {
    var inputs = ImmutableSortedMap.<PathFragment, ActionInput>orderedBy(HIERARCHICAL_COMPARATOR);
    Path dirPath = pathResolver.toPath(dir);
    explodeDirectory(dir, PathFragment.EMPTY_FRAGMENT, dirPath, inputs);
    return inputs.buildOrThrow();
  }

  private static void explodeDirectory(
      Artifact dir,
      PathFragment relPath,
      Path dirPath,
      ImmutableMap.Builder<PathFragment, ActionInput> inputs)
      throws IOException, InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
    Collection<Dirent> entries = dirPath.getRelative(relPath).readdir(Symlinks.FOLLOW);
    for (Dirent entry : entries) {
      String basename = entry.getName();
      PathFragment path = relPath.getChild(basename);
      switch (entry.getType()) {
        case FILE -> inputs.put(path, new ChildActionInput(dir, path));
        case DIRECTORY -> explodeDirectory(dir, path, dirPath, inputs);
        default ->
            throw new IOException(
                "The file type of '%s' is not supported.".formatted(dirPath.getRelative(path)));
      }
    }
  }

  @Nullable
  private static <T> T getOneElement(NestedSet<T> nestedSet) {
    ImmutableList<T> leaves = nestedSet.getLeaves();
    if (!leaves.isEmpty()) {
      return leaves.getFirst();
    }
    ImmutableList<NestedSet<T>> nonLeaves = nestedSet.getNonLeaves();
    for (NestedSet<T> nonLeaf : nonLeaves) {
      T leaf = getOneElement(nonLeaf);
      if (leaf != null) {
        return leaf;
      }
    }
    return null;
  }

  /**
   * Returns an immutable view of the concatenation of two collections.
   *
   * <p>Use this over the unsized {@link Iterators#concat} to avoid intermediate allocations of
   * ArrayLists in methods such as {@link ImmutableList#sortedCopyOf}.
   */
  @SuppressWarnings("unchecked")
  private static <T> Collection<T> concat(
      Collection<? extends T> first, Collection<? extends T> second) {
    if (first.isEmpty()) {
      return (Collection<T>) second;
    }
    if (second.isEmpty()) {
      return (Collection<T>) first;
    }
    return new AbstractCollection<>() {
      @Override
      public Iterator<T> iterator() {
        return Iterators.concat(first.iterator(), second.iterator());
      }

      @Override
      public int size() {
        return first.size() + second.size();
      }
    };
  }

  private static class EmptyInputDirectory extends BasicActionInput {
    private final Artifact outputDir;

    EmptyInputDirectory(Artifact outputDir) {
      checkArgument(outputDir.isTreeArtifact());
      this.outputDir = outputDir;
    }

    @Override
    public String getExecPathString() {
      return outputDir.getExecPathString();
    }

    @Override
    public PathFragment getExecPath() {
      return outputDir.getExecPath();
    }
  }

  /**
   * Runs at most a given number of asynchronous tasks at once, in the order they are submitted.
   *
   * <p>Unlike a semaphore, waiting for a turn doesn't block a thread, so tasks that run on a pool
   * can't deadlock with the tasks that wait for them.
   */
  private static final class ConcurrencyLimiter {
    /** A task waiting for its turn. */
    private interface Turn {
      /**
       * Starts the task, unless its caller cancelled meanwhile.
       *
       * @return whether the task is still running, and will start the next one when it completes
       */
      boolean start();
    }

    private final int limit;

    @GuardedBy("this")
    private int running;

    @GuardedBy("this")
    private final ArrayDeque<Turn> waiting = new ArrayDeque<>();

    ConcurrencyLimiter(int limit) {
      this.limit = limit;
    }

    <T> ListenableFuture<T> submit(AsyncCallable<T> task) {
      var result = SettableFuture.<T>create();
      Turn turn =
          () -> {
            if (result.isDone()) {
              return false;
            }
            ListenableFuture<T> future;
            try {
              future = checkNotNull(task.call());
            } catch (Throwable t) {
              future = immediateFailedFuture(t);
            }
            // Cancelling the result cancels the future, which then completes.
            result.setFuture(future);
            if (future.isDone()) {
              return false;
            }
            future.addListener(this::finished, directExecutor());
            return true;
          };
      synchronized (this) {
        if (running == limit) {
          waiting.add(turn);
          return result;
        }
        running++;
      }
      if (!turn.start()) {
        finished();
      }
      return result;
    }

    /** Passes the turn of a task that completed on to the next waiting one. */
    private void finished() {
      while (true) {
        Turn next;
        synchronized (this) {
          next = waiting.poll();
          if (next == null) {
            running--;
            return;
          }
        }
        if (next.start()) {
          return;
        }
      }
    }
  }

  private static final class WrappedException extends RuntimeException {
    private WrappedException(IOException cause) {
      super(cause);
    }

    private WrappedException(InterruptedException cause) {
      super(cause);
    }

    void unwrapAndThrow() throws IOException, InterruptedException {
      Throwables.throwIfInstanceOf(getCause(), IOException.class);
      Throwables.throwIfInstanceOf(getCause(), InterruptedException.class);
      throw new IllegalStateException(getCause());
    }

    @Override
    public Throwable fillInStackTrace() {
      // Don't fill in the stack trace to avoid unnecessary overhead.
      return this;
    }
  }
}
