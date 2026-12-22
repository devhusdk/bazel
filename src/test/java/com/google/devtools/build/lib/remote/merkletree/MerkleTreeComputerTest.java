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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.devtools.build.lib.util.StringEncoding.unicodeToInternal;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.RequestMetadata;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.DelegatingPairInputMetadataProvider;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.LostInputsExecException;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.actions.ResourceSet;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.SimpleSpawn;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.SpawnInputs;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.util.AnalysisTestUtil;
import com.google.devtools.build.lib.clock.JavaClock;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.exec.util.FakeActionInputFileCache;
import com.google.devtools.build.lib.exec.util.FakeOwner;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.remote.ChunkLocationMap;
import com.google.devtools.build.lib.remote.RemoteExecutionCache;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.CacheNotFoundException;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.util.BlockingDigestUtil;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameterValuesProvider;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class MerkleTreeComputerTest {
  private static final String WORKSPACE_NAME = "_main";

  private Path execRoot;
  private ArtifactRoot artifactRoot;

  @Before
  public void setUp() throws IOException {
    var fs = new InMemoryFileSystem(new JavaClock(), DigestHashFunction.SHA256);
    execRoot = fs.getPath("/execroot/_main");
    execRoot.createDirectoryAndParents();
    artifactRoot = ArtifactRoot.asDerivedRoot(execRoot, ArtifactRoot.RootType.OUTPUT, "outputs");
    checkNotNull(artifactRoot.getRoot().asPath()).createDirectoryAndParents();
  }

  @Test
  public void testSubtreeComputationCancelled_subsequentReusingCallNotAffected() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var merkleTreeComputer = createMerkleTreeComputer(/* uploader= */ null);

    var treeFileMetadataAccessed = new CountDownLatch(1);
    var subtreeComputationInterrupted = new CountDownLatch(1);
    var delayedMetadataProvider =
        new DelegatingPairInputMetadataProvider(
            new InputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                if (input != treeFileArtifact || treeFileMetadataAccessed.getCount() == 0) {
                  return null;
                }
                treeFileMetadataAccessed.countDown();
                try {
                  Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException e) {
                  subtreeComputationInterrupted.countDown();
                  throw e;
                }
                throw new IllegalStateException("not reached");
              }

              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getEnclosingTreeMetadata(PathFragment execPath) {
                return null;
              }

              @Nullable
              @Override
              public FilesetOutputTree getFileset(ActionInput input) {
                return null;
              }

              @Override
              public ImmutableMap<Artifact, FilesetOutputTree> getFilesets() {
                return ImmutableMap.of();
              }

              @Nullable
              @Override
              public RunfilesArtifactValue getRunfilesMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public ImmutableList<RunfilesTree> getRunfilesTrees() {
                return null;
              }

              @Nullable
              @Override
              public ActionInput getInput(PathFragment execPath) {
                return null;
              }
            },
            fakeFileCache);
    var capturedThrowable = new AtomicReference<Throwable>();
    var buildThread =
        new Thread(
            () -> {
              try {
                var unused =
                    merkleTreeComputer.buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, delayedMetadataProvider),
                        MerkleTreeComputer.BlobPolicy.KEEP);
              } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                capturedThrowable.set(t);
              }
            });
    buildThread.start();
    // Wait until the Merkle subtree for the tree artifact started to build, then interrupt it.
    treeFileMetadataAccessed.await();
    buildThread.interrupt();
    buildThread.join();
    assertThat(capturedThrowable.get()).isInstanceOf(InterruptedException.class);
    // The cancellation only reaches the subtree computation once the spawn's own task on the build
    // pool returns, which can be after buildForSpawn has thrown. A call made before then would join
    // the subtree computation and wait forever, so wait until it can no longer be joined.
    assertThat(subtreeComputationInterrupted.await(1, MINUTES)).isTrue();

    // Expected to succeed despite the subtree computation having been canceled.
    var unused =
        merkleTreeComputer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, fakeFileCache),
            MerkleTreeComputer.BlobPolicy.KEEP);
  }

  @Test
  public void testSubtreeComputationCancelled_concurrentReusingCallNotAffected() throws Throwable {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var uploader = new CountingMerkleTreeUploader();
    var merkleTreeComputer = createMerkleTreeComputer(uploader);

    var treeFileMetadataAccessed = new CountDownLatch(1);
    var treeFileMetadataContinue = new CountDownLatch(1);
    var delayedMetadataProvider =
        new DelegatingPairInputMetadataProvider(
            new InputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                if (input == treeFileArtifact && treeFileMetadataAccessed.getCount() >= 0) {
                  treeFileMetadataAccessed.countDown();
                  treeFileMetadataContinue.await();
                }
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public TreeArtifactValue getEnclosingTreeMetadata(PathFragment execPath) {
                return null;
              }

              @Nullable
              @Override
              public FilesetOutputTree getFileset(ActionInput input) {
                return null;
              }

              @Override
              public ImmutableMap<Artifact, FilesetOutputTree> getFilesets() {
                return ImmutableMap.of();
              }

              @Nullable
              @Override
              public RunfilesArtifactValue getRunfilesMetadata(ActionInput input) {
                return null;
              }

              @Nullable
              @Override
              public ImmutableList<RunfilesTree> getRunfilesTrees() {
                return null;
              }

              @Nullable
              @Override
              public ActionInput getInput(PathFragment execPath) {
                return null;
              }
            },
            fakeFileCache);
    var interruptedThreadThrowable = new AtomicReference<Throwable>();
    var interruptedThread =
        new Thread(
            () -> {
              try {
                var unused =
                    merkleTreeComputer.buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, delayedMetadataProvider),
                        MerkleTreeComputer.BlobPolicy.KEEP);
              } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                interruptedThreadThrowable.set(t);
              }
            });
    interruptedThread.start();
    // Wait until the Merkle subtree for the tree artifact started to build.
    treeFileMetadataAccessed.await();

    int unrelatedThreadCount = 10;
    var treeLookups = new CountDownLatch(unrelatedThreadCount);
    var countingMetadataProvider =
        new DelegatingPairInputMetadataProvider(
            new NullInputMetadataProvider() {
              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                treeLookups.countDown();
                return null;
              }
            },
            fakeFileCache);
    var unrelatedThreads = new ArrayList<Thread>();
    var unrelatedThreadThrowables = new ArrayList<AtomicReference<Throwable>>();
    for (int i = 0; i < unrelatedThreadCount; i++) {
      var capturedThrowable = new AtomicReference<Throwable>();
      unrelatedThreadThrowables.add(capturedThrowable);
      var thread =
          new Thread(
              () -> {
                try {
                  var unused =
                      merkleTreeComputer.buildForSpawn(
                          spawn,
                          ImmutableSet.of(),
                          /* scrubber= */ null,
                          createSpawnExecutionContext(spawn, countingMetadataProvider),
                          MerkleTreeComputer.BlobPolicy.KEEP);
                } catch (Throwable t) {
                  if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                  }
                  capturedThrowable.set(t);
                }
              });
      thread.start();
      unrelatedThreads.add(thread);
    }

    var executor = Executors.newVirtualThreadPerTaskExecutor();
    try {
      // A build joins the subtree build right after it has looked up the tree artifact. The first
      // subtree build holds one thread of the build pool, so once all others have returned from
      // these lookups, every build has joined it.
      assertThat(treeLookups.await(1, MINUTES)).isTrue();
      awaitRunningBuilds(
          merkleTreeComputer,
          executor,
          /* availableThreads= */ MerkleTreeComputer.MERKLE_TREE_POOL_SIZE - 1);

      // Interrupting the first build does not result in its subtree build future being canceled
      // since other threads are also waiting for it. The subtree is still being built when the
      // interrupted build returns.
      interruptedThread.interrupt();
      interruptedThread.join();
    } finally {
      treeFileMetadataContinue.countDown();
      executor.shutdown();
    }
    for (var thread : unrelatedThreads) {
      thread.join();
    }

    assertThat(interruptedThreadThrowable.get()).isInstanceOf(InterruptedException.class);
    for (var capturedThrowable : unrelatedThreadThrowables) {
      if (capturedThrowable.get() != null) {
        throw capturedThrowable.get();
      }
    }

    // All threads share a single upload of the subtree.
    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void treeArtifactSubtree_reusedByLaterBuild() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/reused_tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifactInput);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "reused file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void failedSubtree_remainingSubtreesAwaitedAndAllLostInputsReported() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var firstFile = addTreeArtifactWithFile(fakeFileCache, "first_tree", "first content");
    var secondFile = addTreeArtifactWithFile(fakeFileCache, "second_tree", "second content");
    var spawn =
        new SpawnBuilder().withInputs(firstFile.getParent(), secondFile.getParent()).build();
    var firstUploadFailure = new UploadFailure();
    var secondSubtreeFinished = new CountDownLatch(1);
    var uploader =
        new CountingMerkleTreeUploader() {
          @Override
          public void ensureInputsPresent(
              RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force)
              throws IOException, InterruptedException {
            var blobs = merkleTree.blobs();
            if (blobs.containsValue(firstFile)) {
              firstUploadFailure.failing();
              throw lostInput(blobs, firstFile);
            }
            if (blobs.containsValue(secondFile)) {
              // Only fail after the failure of the first subtree has been reported, so that a
              // caller that doesn't wait for all subtrees wouldn't learn about the second lost
              // input.
              firstUploadFailure.awaitReported();
              try {
                throw lostInput(blobs, secondFile);
              } finally {
                secondSubtreeFinished.countDown();
              }
            }
          }
        };

    var e =
        assertThrows(
            LostInputsExecException.class,
            () ->
                createMerkleTreeComputer(uploader)
                    .buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, fakeFileCache),
                        MerkleTreeComputer.BlobPolicy.KEEP));

    // The uploads of all subtrees must have completed by the time the failure is reported as they
    // access the inputs of the spawn, which are no longer protected from being modified after its
    // execution has failed.
    assertThat(secondSubtreeFinished.getCount()).isEqualTo(0);
    assertThat(e.getLostInputs().values()).containsExactly(firstFile, secondFile);
  }

  @Test
  public void failedSubtrees_lostInputAndOtherFailure_rethrowsOtherFailure() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var lostFile = addTreeArtifactWithFile(fakeFileCache, "lost_tree", "lost content");
    var failingFile = addTreeArtifactWithFile(fakeFileCache, "failing_tree", "failing content");
    var spawn =
        new SpawnBuilder().withInputs(lostFile.getParent(), failingFile.getParent()).build();
    var otherFailure = new IOException("upload failed");
    var lostInputUploadFailure = new UploadFailure();
    var uploader =
        new CountingMerkleTreeUploader() {
          @Override
          public void ensureInputsPresent(
              RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force)
              throws IOException, InterruptedException {
            var blobs = merkleTree.blobs();
            if (blobs.containsValue(lostFile)) {
              lostInputUploadFailure.failing();
              throw lostInput(blobs, lostFile);
            }
            if (blobs.containsValue(failingFile)) {
              // Only fail after the lost input has been reported, so that a caller that reports the
              // first failure would report the lost input.
              lostInputUploadFailure.awaitReported();
              throw otherFailure;
            }
          }
        };

    var e =
        assertThrows(
            IOException.class,
            () ->
                createMerkleTreeComputer(uploader)
                    .buildForSpawn(
                        spawn,
                        ImmutableSet.of(),
                        /* scrubber= */ null,
                        createSpawnExecutionContext(spawn, fakeFileCache),
                        MerkleTreeComputer.BlobPolicy.KEEP));

    assertThat(e).isSameInstanceAs(otherFailure);
  }

  @Test
  public void failedSubtreeScheduling_scheduledSubtreesAwaited() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeFile = addTreeArtifactWithFile(fakeFileCache, "tree", "content");
    // Sorts after the tree artifact, so looking up its metadata fails after the subtree of the tree
    // artifact has been scheduled.
    var missingSourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(
            ArtifactRoot.asSourceRoot(Root.fromPath(execRoot)), PathFragment.create("src_dir"));
    fakeFileCache.put(missingSourceDirectory, FileArtifactValue.MISSING_FILE_MARKER);
    var spawn = new SpawnBuilder().withInputs(treeFile.getParent(), missingSourceDirectory).build();
    var treeUploadStarted = new CountDownLatch(1);
    var finishTreeUpload = new CountDownLatch(1);
    var uploader =
        new CountingMerkleTreeUploader() {
          @Override
          public void ensureInputsPresent(
              RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force)
              throws InterruptedException {
            treeUploadStarted.countDown();
            finishTreeUpload.await();
          }
        };
    var merkleTreeComputer = createMerkleTreeComputer(uploader);
    var spawnExecutionContext = createSpawnExecutionContext(spawn, fakeFileCache);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var merkleTree =
          executor.submit(() ->
              merkleTreeComputer.buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  spawnExecutionContext,
                  MerkleTreeComputer.BlobPolicy.KEEP));
      treeUploadStarted.await();

      // The upload of the tree artifact still reads its files, so the failure must not be reported
      // yet.
      assertThrows(TimeoutException.class, () -> merkleTree.get(100, MILLISECONDS));

      finishTreeUpload.countDown();
      var e = assertThrows(ExecutionException.class, merkleTree::get);
      assertThat(e).hasCauseThat().isInstanceOf(FileNotFoundException.class);
    }
  }

  @Test
  public void runfilesTreeSubtree_reusedByLaterBuild() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var runfile = ActionsTestUtil.createArtifact(artifactRoot, "pkg/tool");
    runfile.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(runfile.getPath(), "tool content");
    fakeFileCache.put(runfile, FileArtifactValue.createForTesting(runfile));
    var runfilesTreeArtifact =
        ActionsTestUtil.createRunfilesArtifact(
            artifactRoot,
            artifactRoot.getExecPath().getRelative("pkg/tool.runfiles").getPathString());
    fakeFileCache.putRunfilesTree(
        runfilesTreeArtifact,
        AnalysisTestUtil.createRunfilesTree(
            runfilesTreeArtifact.getExecPath(),
            new Runfiles.Builder(TestConstants.WORKSPACE_NAME).addArtifact(runfile).build()));
    var spawn = new SpawnBuilder().withInputs(runfilesTreeArtifact).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void sourceFile_isNotQueuedBehindSourceDirectoriesBeingRead() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var directorySpawns = new ArrayList<Spawn>();
    for (int i = 0; i < 8; i++) {
      var directory = createSourceDirectoryWithFile(metadata, "held_dir" + i);
      directorySpawns.add(new SpawnBuilder().withInputs(directory).build());
    }
    var fileSpawn =
        new SpawnBuilder().withInputs(createSourceFile(metadata, "free_file", "content")).build();
    var digestUtil = new BlockingDigestUtil();
    var computer = createMerkleTreeComputer(digestUtil, /* uploader= */ null);
    var executor = Executors.newFixedThreadPool(directorySpawns.size() + 1);
    var directoryTrees = new ArrayList<Future<MerkleTree>>();
    try {
      for (var spawn : directorySpawns) {
        directoryTrees.add(executor.submit(() -> buildDiscarded(computer, spawn, metadata)));
      }
      // The number of source directories read at the same time is limited in tests.
      digestUtil.awaitHeld(MerkleTreeComputer.MERKLE_TREE_POOL_SIZE);

      var fileTree = executor.submit(() -> buildDiscarded(computer, fileSpawn, metadata));
      assertThat(fileTree.get(60, SECONDS).inputFiles()).isEqualTo(1);
    } finally {
      digestUtil.release();
      executor.shutdown();
    }
    for (var directoryTree : directoryTrees) {
      assertThat(directoryTree.get().inputFiles()).isEqualTo(1);
    }
  }

  @Test
  public void spawnsWaitingForASourceDirectory_doNotHoldTheirInputMetadata() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var directory = createSourceDirectoryWithFile(metadata, "held_dir");
    var file = createSourceFile(metadata, "file", "content");
    int spawnCount = 16;
    var spawns = new ArrayList<Spawn>();
    for (int i = 0; i < spawnCount; i++) {
      spawns.add(
          new SpawnBuilder("spawn" + i)
              .withInputs(file, directory)
              .withInput(createSourceFile(metadata, "own_file" + i, "content " + i))
              .build());
    }
    // Only the computer strongly references the metadata of the shared file. Every spawn looks up
    // the file before the directory.
    var fileMetadata = new ConcurrentLinkedQueue<WeakReference<FileArtifactValue>>();
    var directoryLookups = new CountDownLatch(spawnCount);
    var freshMetadata =
        new DelegatingPairInputMetadataProvider(
            new NullInputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws IOException {
                if (input.equals(file)) {
                  var value = FileArtifactValue.createForTesting(file);
                  fileMetadata.add(new WeakReference<>(value));
                  return value;
                }
                if (input.equals(directory)) {
                  directoryLookups.countDown();
                }
                return null;
              }
            },
            metadata);
    var digestUtil = new BlockingDigestUtil();
    var computer = createMerkleTreeComputer(digestUtil, /* uploader= */ null);
    var executor = Executors.newVirtualThreadPerTaskExecutor();
    var trees = new ArrayList<Future<MerkleTree>>();
    try {
      for (var spawn : spawns) {
        trees.add(executor.submit(() -> buildDiscarded(computer, spawn, freshMetadata)));
      }
      digestUtil.awaitHeld(1);
      assertThat(directoryLookups.await(1, MINUTES)).isTrue();
      assertThat(fileMetadata).hasSize(spawnCount);

      // The build pool may still be working on the spawns, whose metadata is reachable until then.
      awaitRunningBuilds(computer, executor, MerkleTreeComputer.MERKLE_TREE_POOL_SIZE);
      System.gc();
      assertThat(fileMetadata.stream().filter(ref -> ref.get() != null).count()).isEqualTo(0);
    } finally {
      digestUtil.release();
      executor.shutdown();
    }
    for (int i = 0; i < spawnCount; i++) {
      assertMatchesRetained(
          createMerkleTreeComputer(new CountingMerkleTreeUploader()),
          spawns.get(i),
          metadata,
          trees.get(i).get());
    }
  }

  @Test
  public void spawnWaitingForASourceDirectory_usesTheRootOfEachSubtree() throws Exception {
    var metadata = new FakeActionInputFileCache();
    // Every other tree is available when the spawn is started. Each tree is followed by one that is
    // mapped to the same path and thus not staged. Its content differs so that using its root would
    // be noticed.
    PathMapper mapper = path -> PathFragment.create(path.getPathString().replace("_st", ""));
    var trees = new ArrayList<ActionInput>();
    var availableTrees = new ArrayList<ActionInput>();
    var expectedNodes = new ArrayList<DirectoryNode>();
    var digestUtil = new BlockingDigestUtil();
    for (int i = 0; i < 6; i++) {
      var tree = addTreeArtifactWithFile(metadata, "tree" + i, "content " + i).getParent();
      trees.add(tree);
      trees.add(addTreeArtifactWithFile(metadata, "tree" + i + "_st", "other " + i).getParent());
      if (i % 2 == 0) {
        availableTrees.add(tree);
      }
      var file =
          FileNode.newBuilder()
              .setName("file")
              .setDigest(digestUtil.compute(("content " + i).getBytes(UTF_8)))
              .setIsExecutable(true);
      expectedNodes.add(
          DirectoryNode.newBuilder()
              .setName("tree" + i)
              .setDigest(digestUtil.compute(Directory.newBuilder().addFiles(file).build()))
              .build());
    }
    var computer = createMerkleTreeComputer(digestUtil, /* uploader= */ null);
    var unused =
        buildDiscarded(
            computer,
            new SpawnBuilder().withInputs(availableTrees).setPathMapper(mapper).build(),
            metadata);
    var spawn =
        new SpawnBuilder()
            .withInputs(trees)
            .withInput(createSourceDirectoryWithFile(metadata, "held_dir"))
            .setPathMapper(mapper)
            .build();
    var executor = Executors.newSingleThreadExecutor();
    Future<MerkleTree> tree;
    try {
      tree = executor.submit(() -> buildDiscarded(computer, spawn, metadata));
      digestUtil.awaitHeld(1);
    } finally {
      digestUtil.release();
      executor.shutdown();
    }

    assertThat(tree.get().inputFiles()).isEqualTo(7);
    assertThat(buildDiscarded(computer, spawn, metadata)).isEqualTo(tree.get());
    var retained =
        (MerkleTree.Uploadable)
            computer.buildForSpawn(
                spawn,
                ImmutableSet.of(),
                /* scrubber= */ null,
                createSpawnExecutionContext(spawn, metadata),
                MerkleTreeComputer.BlobPolicy.KEEP_AND_REUPLOAD);
    assertThat(retained.digest()).isEqualTo(tree.get().digest());
    assertThat(findDirectory(retained, "outputs", "dir").getDirectoriesList())
        .containsExactlyElementsIn(expectedNodes)
        .inOrder();
  }

  @Test
  public void queuedSpawns_areNotStartedBeforeTheSubtreesOfStartedSpawns() throws Exception {
    int poolSize = MerkleTreeComputer.MERKLE_TREE_POOL_SIZE;
    var metadata = new FakeActionInputFileCache();
    // Enough subtrees to keep every thread of the build pool busy.
    var trees = new ArrayList<ActionInput>();
    for (int i = 0; i < poolSize; i++) {
      trees.add(addTreeArtifactWithFile(metadata, "tree" + i, "content " + i).getParent());
    }
    var allSpawnsQueued = new CountDownLatch(1);
    var startedSpawns = new AtomicInteger();
    var heldSubtrees = new CountDownLatch(poolSize);
    var releaseSubtrees = new CountDownLatch(1);
    var blockingMetadata =
        new DelegatingPairInputMetadataProvider(
            new NullInputMetadataProvider() {
              @Nullable
              @Override
              public TreeArtifactValue getTreeMetadata(ActionInput input) {
                if (input.equals(trees.getFirst())) {
                  startedSpawns.incrementAndGet();
                  Uninterruptibles.awaitUninterruptibly(allSpawnsQueued);
                }
                return null;
              }

              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                heldSubtrees.countDown();
                releaseSubtrees.await();
                return null;
              }
            },
            metadata);
    var spawn = new SpawnBuilder().withInputs(trees).build();
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    var builds = new ArrayList<FutureTask<MerkleTree>>();
    var threads = new ArrayList<Thread>();
    try {
      for (int i = 0; i < 2 * poolSize + 1; i++) {
        var build = new FutureTask<>(() -> buildDiscarded(computer, spawn, blockingMetadata));
        builds.add(build);
        threads.add(Thread.ofPlatform().start(build));
      }
      // The only thing that these threads wait for is the result of their queued spawn.
      for (var thread : threads) {
        while (thread.getState() != Thread.State.WAITING) {
          assertThat(thread.isAlive()).isTrue();
          Thread.yield();
        }
      }
      allSpawnsQueued.countDown();

      // Each thread of the pool turns to the subtrees after it has started at most one spawn.
      assertThat(heldSubtrees.await(1, MINUTES)).isTrue();
      assertThat(startedSpawns.get()).isAtMost(poolSize);
    } finally {
      allSpawnsQueued.countDown();
      releaseSubtrees.countDown();
    }
    for (var build : builds) {
      assertThat(build.get().inputFiles()).isEqualTo(poolSize);
    }
  }

  @Test
  public void sourceDirectorySubtree_reusedByLaterBuild() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var sourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("src_dir"));
    var sourceDirectoryPath = sourceDirectory.getPath();
    sourceDirectoryPath.createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(
        sourceDirectoryPath.getChild("file"), "source directory file content");
    var fakeFileCache = new FakeActionInputFileCache();
    fakeFileCache.put(sourceDirectory, FileArtifactValue.createForTesting(sourceDirectoryPath));
    var spawn = new SpawnBuilder().withInputs(sourceDirectory).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void sourceDirectoryOutsideExecRoot_uploadsMissingChild() throws Exception {
    var sourceRoot =
        ArtifactRoot.asSourceRoot(Root.fromPath(execRoot.getFileSystem().getPath("/repo-cache")));
    var sourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("sysroot"));
    var child = sourceDirectory.getPath().getRelative("include/header.h");
    child.getParentDirectory().createDirectoryAndParents();
    byte[] contents = {1, 2, 3};
    FileSystemUtils.writeContent(child, contents);
    assertThat(execRoot.getRelative(sourceDirectory.getExecPath()).exists()).isFalse();

    var metadata = new FakeActionInputFileCache();
    metadata.put(sourceDirectory, FileArtifactValue.createForTesting(sourceDirectory));
    var spawn = new SpawnBuilder().withInputs(sourceDirectory).build();
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var digest = digestUtil.compute(contents);
    var cacheClient = new InMemoryCacheClient();
    var cache =
        new RemoteExecutionCache(
            cacheClient,
            /* diskCacheClient= */ null,
            /* symlinkTemplate= */ null,
            digestUtil,
            /* chunkingFunction= */ null,
            new ChunkLocationMap());
    try {
      var tree =
          createMerkleTreeComputer(cache)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, metadata),
                  MerkleTreeComputer.BlobPolicy.KEEP);

      assertThat(tree.inputFiles()).isEqualTo(1);
      assertThat(cacheClient.getNumFindMissingDigests()).containsEntry(digest, 1);
      var context = RemoteActionExecutionContext.create(RequestMetadata.getDefaultInstance());
      assertThat(cache.downloadBlob(context, digest).get()).isEqualTo(contents);
    } finally {
      cache.release();
    }
  }

  @Test
  public void duplicateMappedPath_sameDigest_succeeds() throws Exception {
    // Two artifacts from different configurations that map to the same path with identical content.
    var fastbuildRoot =
        ArtifactRoot.asDerivedRoot(
            execRoot, ArtifactRoot.RootType.OUTPUT, "outputs", "k8-fastbuild", "bin");
    checkNotNull(fastbuildRoot.getRoot().asPath()).createDirectoryAndParents();
    var stRoot =
        ArtifactRoot.asDerivedRoot(
            execRoot, ArtifactRoot.RootType.OUTPUT, "outputs", "k8-fastbuild-ST-1234", "bin");
    checkNotNull(stRoot.getRoot().asPath()).createDirectoryAndParents();

    Artifact artifact1 = ActionsTestUtil.createArtifact(fastbuildRoot, "pkg/foo.h");
    Artifact artifact2 = ActionsTestUtil.createArtifact(stRoot, "pkg/foo.h");
    artifact1.getPath().getParentDirectory().createDirectoryAndParents();
    artifact2.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(artifact1.getPath(), "same content");
    FileSystemUtils.writeContentAsLatin1(artifact2.getPath(), "same content");

    FakeActionInputFileCache cache = new FakeActionInputFileCache();
    FileArtifactValue metadata1 = FileArtifactValue.createForTesting(artifact1);
    FileArtifactValue metadata2 = FileArtifactValue.createForTesting(artifact2);
    cache.put(artifact1, metadata1);
    cache.put(artifact2, metadata2);

    // PathMapper that strips the config segment
    PathMapper strippingMapper =
        new PathMapper() {
          @Override
          public PathFragment map(PathFragment execPath) {
            if (execPath.startsWith(PathFragment.create("outputs"))
                && execPath.segmentCount() >= 3) {
              return execPath
                  .subFragment(0, 1)
                  .getRelative("cfg")
                  .getRelative(execPath.subFragment(2));
            }
            return execPath;
          }
        };

    Spawn spawn =
        new SpawnBuilder().withInputs(artifact1, artifact2).setPathMapper(strippingMapper).build();
    var merkleTreeComputer = createMerkleTreeComputer(/* uploader= */ null);

    // Should succeed without error — same digest allows the collision
    var unused =
        merkleTreeComputer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, cache),
            MerkleTreeComputer.BlobPolicy.KEEP);
  }

  /** Relative paths covering the empty path, nesting, siblings and segments sharing a prefix. */
  private static final class PathProvider extends TestParameterValuesProvider {
    @Override
    public ImmutableList<?> provideValues(Context context) {
      return Stream.of("", "a", "ab", "a/b", "a/bc", "ab/c", "a/b/c", "a/b/d", "b/a")
          .map(PathFragment::create)
          .collect(toImmutableList());
    }
  }

  @Test
  public void isParentDirectory_matchesGetParentDirectory(
      @TestParameter(valuesProvider = PathProvider.class) PathFragment parent,
      @TestParameter(valuesProvider = PathProvider.class) PathFragment path) {
    assertThat(MerkleTreeComputer.isParentDirectory(parent, path))
        .isEqualTo(parent.equals(path.getParentDirectory()));
  }

  private static final class DirectoryProvider extends TestParameterValuesProvider {
    @Override
    public ImmutableList<?> provideValues(Context context) {
      return ImmutableList.of(
          "", "a", "ab", "a/b", "a/bc", "ab/c", "a/b/c", "a/b/d", "z", "a/é", "a/ê");
    }
  }

  @Test
  public void buildForSpawn_directoryTransitions(
      @TestParameter(valuesProvider = DirectoryProvider.class) String firstDirectory,
      @TestParameter(valuesProvider = DirectoryProvider.class) String secondDirectory)
      throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var digestUtil = new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    var fakeFileCache = new FakeActionInputFileCache();
    var spawnBuilder = new SpawnBuilder();
    var directories = ImmutableList.of(firstDirectory, secondDirectory);
    for (int i = 0; i < directories.size(); i++) {
      var execPath =
          PathFragment.create(unicodeToInternal(directories.get(i))).getRelative("file" + i);
      var artifact = ActionsTestUtil.createArtifactWithExecPath(sourceRoot, execPath);
      artifact.getPath().getParentDirectory().createDirectoryAndParents();
      FileSystemUtils.writeContentAsLatin1(artifact.getPath(), "content" + i);
      fakeFileCache.put(artifact, FileArtifactValue.createForTesting(artifact));
      spawnBuilder.withInputs(artifact);
    }
    var spawn = spawnBuilder.build();

    var merkleTree =
        (MerkleTree.Uploadable)
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    /* scrubber= */ null,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.KEEP);

    assertThat(merkleTree.inputFiles()).isEqualTo(2);
    for (int i = 0; i < directories.size(); i++) {
      String directory = directories.get(i);
      Directory dir =
          findDirectory(merkleTree, directory.isEmpty() ? new String[0] : directory.split("/"));
      assertThat(dir.getFilesList())
          .contains(
              FileNode.newBuilder()
                  .setName("file" + i)
                  .setDigest(digestUtil.computeAsUtf8("content" + i))
                  .setIsExecutable(true)
                  .build());
      assertThat(dir.getFilesCount()).isEqualTo(firstDirectory.equals(secondDirectory) ? 2 : 1);
    }
  }

  @Test
  public void duplicateTreeArtifactInput_stagedOnce() throws Exception {
    var fakeFileCache = new FakeActionInputFileCache();
    var treeArtifact =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "pkg/gen_src");
    treeArtifact.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifact);
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "gen.cc");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "int main() {}");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifact, treeArtifactBuilder.build());

    // The same input can appear in both the mandatory and the discovered input set of an
    // input-discovering action, which are not deduplicated against each other.
    var spawn =
        new SimpleSpawn(
            new FakeOwner("Mnemonic", "progress message", "//dummy:label"),
            ImmutableList.of("cmd"),
            ImmutableMap.of(),
            ImmutableMap.of(),
            SpawnInputs.of(
                NestedSetBuilder.<ActionInput>create(Order.STABLE_ORDER, treeArtifact),
                NestedSetBuilder.<ActionInput>create(Order.STABLE_ORDER, treeArtifact),
                ImmutableList.of()),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER),
            ImmutableSet.of(),
            /* mandatoryOutputs= */ null,
            ResourceSet.ZERO);
    var merkleTree =
        (MerkleTree.Uploadable)
            createMerkleTreeComputer(/* uploader= */ null)
                .buildForSpawn(
                    spawn,
                    ImmutableSet.of(),
                    /* scrubber= */ null,
                    createSpawnExecutionContext(spawn, fakeFileCache),
                    MerkleTreeComputer.BlobPolicy.KEEP);

    Directory pkgDir = findDirectory(merkleTree, "outputs", "pkg");
    assertThat(pkgDir.getDirectoriesList().stream().map(DirectoryNode::getName))
        .containsExactly("gen_src");
    assertThat(pkgDir.getFilesList()).isEmpty();
  }

  private static Directory findDirectory(MerkleTree.Uploadable merkleTree, String... pathSegments)
      throws Exception {
    var blobs = merkleTree.blobs();
    Directory current = Directory.parseFrom((byte[]) blobs.get(merkleTree.digest()));
    for (String segment : pathSegments) {
      Digest childDigest =
          current.getDirectoriesList().stream()
              .filter(d -> d.getName().equals(segment))
              .collect(onlyElement())
              .getDigest();
      current = Directory.parseFrom((byte[]) blobs.get(childDigest));
    }
    return current;
  }

  private Artifact.TreeFileArtifact addTreeArtifactWithFile(
      FakeActionInputFileCache fakeFileCache, String treeName, String content) throws IOException {
    var treeArtifact =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "dir/" + treeName);
    treeArtifact.getPath().createDirectoryAndParents();
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), content);
    fakeFileCache.putTreeArtifact(
        treeArtifact,
        TreeArtifactValue.newBuilder(treeArtifact)
            .putChild(treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact))
            .build());
    return treeFileArtifact;
  }

  private static BulkTransferException lostInput(Map<Digest, Object> blobs, ActionInput input) {
    var digest =
        blobs.entrySet().stream()
            .filter(entry -> entry.getValue().equals(input))
            .map(Map.Entry::getKey)
            .collect(onlyElement());
    return new BulkTransferException(new CacheNotFoundException(digest, input.getExecPath()));
  }

  /** Lets a subtree upload fail only once the failure of another one has been reported. */
  private static final class UploadFailure {
    private final CountDownLatch failing = new CountDownLatch(1);
    private volatile Thread thread;

    /** Called by the upload right before it fails. */
    void failing() {
      thread = Thread.currentThread();
      failing.countDown();
    }

    /** Waits until the failure has been reported to all futures that depend on the upload. */
    void awaitReported() throws InterruptedException {
      failing.await();
      // Every upload runs on a thread of its own, which completes the futures that depend on the
      // upload before it terminates.
      thread.join();
    }
  }

  /** A {@link MerkleTreeUploader} that only counts calls to {@link #ensureInputsPresent}. */
  private static class CountingMerkleTreeUploader implements MerkleTreeUploader {
    final AtomicInteger ensureInputsPresentCount = new AtomicInteger();

    @Override
    public ListenableFuture<Void> uploadBlob(
        RemoteActionExecutionContext context, Digest digest, byte[] data, boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadFile(
        RemoteActionExecutionContext context,
        Digest digest,
        Path path,
        PathFragment execPath,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public ListenableFuture<Void> uploadDeterministicWriter(
        RemoteActionExecutionContext context,
        Digest digest,
        DeterministicWriter deterministicWriter,
        boolean force) {
      return immediateVoidFuture();
    }

    @Override
    public void ensureInputsPresent(
        RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force)
        throws IOException, InterruptedException {
      ensureInputsPresentCount.incrementAndGet();
    }
  }

  @Test
  public void externalSubtree_reusesDirectoryDigestsAndInvalidatesChangedMetadata()
      throws Exception {
    var metadata = new FakeActionInputFileCache();
    var first = createSourceFile(metadata, "external/repo/include/a.h", "first");
    var second = createSourceFile(metadata, "external/repo/include/b.h", "second");
    var spawn = new SpawnBuilder().withInputs(first, second).build();
    var digestUtil = new CountingDigestUtil();
    var computer =
        new MerkleTreeComputer(
            digestUtil, /* remoteExecutionCache= */ null, "request", "command", WORKSPACE_NAME);
    // Discard the digest of the empty blob computed by the constructor.
    digestUtil.directoryHashes.set(0);

    var original = buildDiscarded(computer, spawn, metadata);
    assertThat(digestUtil.directoryHashes.getAndSet(0)).isEqualTo(4);
    var cached =
        buildDiscarded(computer, new SpawnBuilder().withInputs(first, second).build(), metadata);
    assertThat(cached).isEqualTo(original);
    // Only the execroot and external directory need hashing after the repository cache hit.
    assertThat(digestUtil.directoryHashes.getAndSet(0)).isEqualTo(2);

    FileSystemUtils.writeContentAsLatin1(first.getPath(), "other");
    metadata.put(first, FileArtifactValue.createForTesting(first));
    var changed = buildDiscarded(computer, spawn, metadata);
    assertThat(digestUtil.directoryHashes.get()).isEqualTo(4);
    assertThat(changed.digest()).isNotEqualTo(original.digest());
    assertMatchesRetained(computer, spawn, metadata, changed);
  }

  @Test
  public void externalSubtree_differentInputSetsAndRepositories() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var first = createSourceFile(metadata, "external/repo/a", "a");
    var second = createSourceFile(metadata, "external/repo/b", "b");
    var other = createSourceFile(metadata, "external/repository/a", "a");
    var local = createSourceFile(metadata, "local/file", "local");
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    for (var inputs :
        ImmutableList.of(
            ImmutableList.of(first, second, other, local),
            ImmutableList.of(first, other, local),
            ImmutableList.of(second, local),
            ImmutableList.of(first, second, other, local))) {
      var spawn = new SpawnBuilder().withInputs(inputs).build();
      assertMatchesRetained(computer, spawn, metadata, buildDiscarded(computer, spawn, metadata));
    }
  }

  @Test
  public void externalSubtree_mixedSourceAndGeneratedFilesAreNotCollapsed() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var source = createSourceFile(metadata, "external/repo/include/source.h", "source");
    var root =
        ArtifactRoot.asDerivedRoot(execRoot, ArtifactRoot.RootType.OUTPUT, "external", "repo");
    var generated = ActionsTestUtil.createArtifact(root, "include/generated.h");
    generated.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(generated.getPath(), "generated");
    metadata.put(generated, FileArtifactValue.createForTesting(generated));
    var spawn = new SpawnBuilder().withInputs(source, generated).build();
    var digestUtil = new CountingDigestUtil();
    var computer =
        new MerkleTreeComputer(
            digestUtil, /* remoteExecutionCache= */ null, "request", "command", WORKSPACE_NAME);
    // Discard the digest of the empty blob computed by the constructor.
    digestUtil.directoryHashes.set(0);

    var first = buildDiscarded(computer, spawn, metadata);
    int hashes = digestUtil.directoryHashes.getAndSet(0);
    assertThat(buildDiscarded(computer, spawn, metadata)).isEqualTo(first);
    assertThat(digestUtil.directoryHashes.get()).isEqualTo(hashes);
    assertMatchesRetained(computer, spawn, metadata, first);
  }

  @Test
  public void externalSubtree_sourceDirectoriesSubsumeExplicitChildren() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var child = createSourceFile(metadata, "external/repo/include/file", "child");
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(
            ArtifactRoot.asSourceRoot(Root.fromPath(execRoot)),
            PathFragment.create("external/repo/include"));
    metadata.put(directory, FileArtifactValue.createForTesting(directory));
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    var spawn = new SpawnBuilder().withInputs(directory, child).build();
    var tree = buildDiscarded(computer, spawn, metadata);

    assertThat(tree.inputFiles()).isEqualTo(1);
    assertMatchesRetained(computer, spawn, metadata, tree);
  }

  @Test
  public void externalSubtree_respectsToolInputs() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var input = createSourceFile(metadata, "external/repo/include/tool", "tool");
    var spawn = new SpawnBuilder().withInputs(input).build();
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    var nonTool = buildDiscarded(computer, spawn, metadata);
    var tools = ImmutableSet.of(input.getExecPath());
    var tree =
        computer.buildForSpawn(
            spawn,
            tools,
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, metadata),
            MerkleTreeComputer.BlobPolicy.DISCARD);
    var retained =
        computer.buildForSpawn(
            spawn,
            tools,
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, metadata),
            MerkleTreeComputer.BlobPolicy.KEEP);

    assertThat(tree.digest()).isNotEqualTo(nonTool.digest());
    assertThat(tree.digest()).isEqualTo(retained.digest());
    assertThat(tree.inputFiles()).isEqualTo(retained.inputFiles());
    assertThat(tree.inputBytes()).isEqualTo(retained.inputBytes());
  }

  @Test
  public void externalSubtree_respectsPathMapping() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var input = createSourceFile(metadata, "external/repo/include/file", "content");
    PathMapper mapper = path -> PathFragment.create("mapped").getRelative(path);
    var spawn = new SpawnBuilder().withInputs(input).setPathMapper(mapper).build();
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    assertMatchesRetained(computer, spawn, metadata, buildDiscarded(computer, spawn, metadata));
  }

  private Artifact createSourceFile(FakeActionInputFileCache metadata, String path, String content)
      throws IOException {
    var artifact =
        ActionsTestUtil.createArtifactWithExecPath(
            ArtifactRoot.asSourceRoot(Root.fromPath(execRoot)), PathFragment.create(path));
    artifact.getPath().getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(artifact.getPath(), content);
    metadata.put(artifact, FileArtifactValue.createForTesting(artifact));
    return artifact;
  }

  private Artifact createSourceDirectoryWithFile(FakeActionInputFileCache metadata, String path)
      throws IOException {
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(
            ArtifactRoot.asSourceRoot(Root.fromPath(execRoot)), PathFragment.create(path));
    directory.getPath().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(directory.getPath().getChild("file"), "in " + path);
    // Subtrees are cached by metadata, so each directory needs its own hash.
    metadata.put(
        directory,
        FileArtifactValue.createForDirectoryWithHash(
            DigestHashFunction.SHA256.getHashFunction().hashString(path, UTF_8).asBytes()));
    return directory;
  }

  /**
   * Waits until the threads of the build pool have returned from everything they are working on, by
   * making all of them wait for each other in new builds.
   *
   * @param availableThreads the number of threads of the build pool that the test doesn't hold
   */
  private void awaitRunningBuilds(
      MerkleTreeComputer computer, ExecutorService executor, int availableThreads)
      throws Exception {
    // Running builds may be reading the metadata of the test, which isn't thread-safe.
    var metadata = new FakeActionInputFileCache();
    var allThreadsReached = new CyclicBarrier(availableThreads);
    var waitingMetadata =
        new DelegatingPairInputMetadataProvider(
            new NullInputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input)
                  throws InterruptedException {
                try {
                  allThreadsReached.await(1, MINUTES);
                } catch (BrokenBarrierException | TimeoutException e) {
                  throw new IllegalStateException(e);
                }
                return null;
              }
            },
            metadata);
    var spawn =
        new SpawnBuilder().withInputs(createSourceFile(metadata, "barrier_file", "")).build();
    var builds = new ArrayList<Future<MerkleTree>>();
    for (int i = 0; i < availableThreads; i++) {
      builds.add(executor.submit(() -> buildDiscarded(computer, spawn, waitingMetadata)));
    }
    for (var build : builds) {
      var unused = build.get();
    }
  }

  private MerkleTree buildDiscarded(
      MerkleTreeComputer computer, Spawn spawn, InputMetadataProvider metadata) throws Exception {
    return computer.buildForSpawn(
        spawn,
        ImmutableSet.of(),
        /* scrubber= */ null,
        createSpawnExecutionContext(spawn, metadata),
        MerkleTreeComputer.BlobPolicy.DISCARD);
  }

  private void assertMatchesRetained(
      MerkleTreeComputer computer, Spawn spawn, InputMetadataProvider metadata, MerkleTree tree)
      throws Exception {
    var retained =
        computer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, metadata),
            MerkleTreeComputer.BlobPolicy.KEEP_AND_REUPLOAD);
    assertThat(tree.digest()).isEqualTo(retained.digest());
    assertThat(tree.inputFiles()).isEqualTo(retained.inputFiles());
    assertThat(tree.inputBytes()).isEqualTo(retained.inputBytes());
  }

  /** An {@link InputMetadataProvider} that doesn't know any input. */
  private static class NullInputMetadataProvider implements InputMetadataProvider {
    @Nullable
    @Override
    public FileArtifactValue getInputMetadataChecked(ActionInput input)
        throws IOException, InterruptedException {
      return null;
    }

    @Nullable
    @Override
    public TreeArtifactValue getTreeMetadata(ActionInput input) {
      return null;
    }

    @Nullable
    @Override
    public TreeArtifactValue getEnclosingTreeMetadata(PathFragment execPath) {
      return null;
    }

    @Nullable
    @Override
    public FilesetOutputTree getFileset(ActionInput input) {
      return null;
    }

    @Override
    public ImmutableMap<Artifact, FilesetOutputTree> getFilesets() {
      return ImmutableMap.of();
    }

    @Nullable
    @Override
    public RunfilesArtifactValue getRunfilesMetadata(ActionInput input) {
      return null;
    }

    @Override
    public ImmutableList<RunfilesTree> getRunfilesTrees() {
      return ImmutableList.of();
    }

    @Nullable
    @Override
    public ActionInput getInput(PathFragment execPath) {
      return null;
    }
  }

  /** A {@link DigestUtil} that counts the directory blobs it hashes. */
  private static final class CountingDigestUtil extends DigestUtil {
    final AtomicInteger directoryHashes = new AtomicInteger();

    CountingDigestUtil() {
      super(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
    }

    @Override
    public Digest compute(byte[] blob) {
      directoryHashes.incrementAndGet();
      return super.compute(blob);
    }
  }

  private MerkleTreeComputer createMerkleTreeComputer(MerkleTreeUploader uploader) {
    return createMerkleTreeComputer(
        new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256), uploader);
  }

  private MerkleTreeComputer createMerkleTreeComputer(
      DigestUtil digestUtil, MerkleTreeUploader uploader) {
    return new MerkleTreeComputer(
        digestUtil, uploader, "buildRequestId", "commandId", WORKSPACE_NAME);
  }

  private FakeSpawnExecutionContext createSpawnExecutionContext(
      Spawn spawn, InputMetadataProvider inputMetadataProvider) {
    return new FakeSpawnExecutionContext(
        spawn,
        inputMetadataProvider,
        execRoot,
        new FileOutErr(),
        ImmutableClassToInstanceMap.of(),
        /* actionFileSystem= */ null);
  }
}
