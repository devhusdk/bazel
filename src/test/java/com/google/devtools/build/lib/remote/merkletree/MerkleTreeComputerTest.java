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
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.RequestMetadata;
import com.google.common.collect.ConcurrentHashMultiset;
import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.DelegatingPairInputMetadataProvider;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputTree;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.actions.RunfilesTree;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.util.AnalysisTestUtil;
import com.google.devtools.build.lib.clock.JavaClock;
import com.google.devtools.build.lib.exec.util.FakeActionInputFileCache;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.remote.ChunkLocationMap;
import com.google.devtools.build.lib.remote.RemoteExecutionCache;
import com.google.devtools.build.lib.remote.common.RemoteActionExecutionContext;
import com.google.devtools.build.lib.remote.common.RemotePathResolver;
import com.google.devtools.build.lib.remote.util.BlockingDigestUtil;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.FakeSpawnExecutionContext;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.util.DeterministicWriter;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class MerkleTreeComputerTest {
  private static final String WORKSPACE_NAME = "_main";

  private ListingFileSystem fs;
  private Path execRoot;
  private ArtifactRoot artifactRoot;

  /** An {@link InMemoryFileSystem} that counts directory listings and can hold one. */
  private static final class ListingFileSystem extends InMemoryFileSystem {
    final ConcurrentHashMultiset<PathFragment> listings = ConcurrentHashMultiset.create();
    @Nullable volatile PathFragment heldDirectory;
    final CountDownLatch listingHeld = new CountDownLatch(1);
    final CountDownLatch listingReleased = new CountDownLatch(1);
    final CountDownLatch listingInterrupted = new CountDownLatch(1);

    ListingFileSystem() {
      super(new JavaClock(), DigestHashFunction.SHA256);
    }

    // Not synchronized like the overridden method, so that a held listing doesn't block the others.
    @Override
    public Collection<String> getDirectoryEntries(PathFragment path) throws IOException {
      listings.add(path);
      if (path.equals(heldDirectory)) {
        listingHeld.countDown();
        try {
          listingReleased.await();
        } catch (InterruptedException e) {
          listingInterrupted.countDown();
          throw new InterruptedIOException();
        }
      }
      return super.getDirectoryEntries(path);
    }
  }

  @Before
  public void setUp() throws IOException {
    fs = new ListingFileSystem();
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
    FileSystemUtils.writeContentAsLatin1(
        treeFileArtifact.getPath(), "subsequent call file content");
    treeArtifactBuilder.putChild(
        treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact));
    fakeFileCache.putTreeArtifact(treeArtifactInput, treeArtifactBuilder.build());
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var merkleTreeComputer = createMerkleTreeComputer(/* uploader= */ null);

    var treeFileMetadataAccessed = new CountDownLatch(1);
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
                Thread.sleep(Long.MAX_VALUE);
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
                        RemotePathResolver.createDefault(execRoot),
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

    // Expected to succeed despite the subtree computation having been canceled.
    var unused =
        merkleTreeComputer.buildForSpawn(
            spawn,
            ImmutableSet.of(),
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, fakeFileCache),
            RemotePathResolver.createDefault(execRoot),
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
    FileSystemUtils.writeContentAsLatin1(
        treeFileArtifact.getPath(), "concurrent call file content");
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
                        RemotePathResolver.createDefault(execRoot),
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

    var unrelatedThreads = new ArrayList<Thread>();
    var unrelatedThreadThrowables = new ArrayList<AtomicReference<Throwable>>();
    for (int i = 0; i < 10; i++) {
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
                          createSpawnExecutionContext(spawn, fakeFileCache),
                          RemotePathResolver.createDefault(execRoot),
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
      // Wait for the new subtree build to block on the first one.
      while (thread.getState() == Thread.State.RUNNABLE || thread.getState() == Thread.State.NEW) {
        Thread.sleep(Duration.ofMillis(10));
      }
    }

    // Interrupting the first build does not result in its subtree build future being canceled since
    // other threads are also waiting for it.
    interruptedThread.interrupt();
    treeFileMetadataContinue.countDown();
    interruptedThread.join();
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
                  RemotePathResolver.createDefault(execRoot),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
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
                  RemotePathResolver.createDefault(execRoot),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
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
                  RemotePathResolver.createDefault(execRoot),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void treeArtifactSubtree_reusedForEqualValueByLaterBuild() throws Exception {
    var treeArtifactInput =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(
            artifactRoot, "dir/subdir/rebuilt_tree_artifact");
    treeArtifactInput.getPath().createDirectoryAndParents();
    var treeFileArtifact = Artifact.TreeFileArtifact.createTreeOutput(treeArtifactInput, "file");
    FileSystemUtils.writeContentAsLatin1(treeFileArtifact.getPath(), "unchanged file content");
    var spawn = new SpawnBuilder().withInputs(treeArtifactInput).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      // Each build sees a new but equal value, as when the generating action reran.
      var fakeFileCache = new FakeActionInputFileCache();
      fakeFileCache.putTreeArtifact(
          treeArtifactInput,
          TreeArtifactValue.newBuilder(treeArtifactInput)
              .putChild(treeFileArtifact, FileArtifactValue.createForTesting(treeFileArtifact))
              .build());
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  RemotePathResolver.createDefault(execRoot),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void trackedSourceDirectorySubtree_reusedForEqualMetadataByLaterBuild() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var sourceDirectory =
        ActionsTestUtil.createArtifactWithExecPath(
            sourceRoot, PathFragment.create("recreated_src_dir"));
    sourceDirectory.getPath().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(
        sourceDirectory.getPath().getChild("file"), "source directory file content");
    var spawn = new SpawnBuilder().withInputs(sourceDirectory).build();
    var uploader = new CountingMerkleTreeUploader();

    for (int i = 0; i < 2; i++) {
      // Each build sees a new but equal value, as when the metadata was recreated.
      var fakeFileCache = new FakeActionInputFileCache();
      fakeFileCache.put(
          sourceDirectory, FileArtifactValue.createForDirectoryWithHash(new byte[] {1, 2, 3}));
      var unused =
          createMerkleTreeComputer(uploader)
              .buildForSpawn(
                  spawn,
                  ImmutableSet.of(),
                  /* scrubber= */ null,
                  createSpawnExecutionContext(spawn, fakeFileCache),
                  RemotePathResolver.createDefault(execRoot),
                  MerkleTreeComputer.BlobPolicy.KEEP);
    }

    assertThat(uploader.ensureInputsPresentCount.get()).isEqualTo(1);
  }

  @Test
  public void untrackedSourceDirectory_editedWithEqualMtime_getsNewSubtree() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("edited_dir"));
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    for (var content : ImmutableList.of("old content", "new content")) {
      // Each build sees new metadata with the same mtime, as when a file was edited in place.
      var metadata = new FakeActionInputFileCache();
      var file = createSourceFile(metadata, "edited_dir/file", content);
      metadata.put(directory, FileArtifactValue.createForDirectoryWithMtime(1234));
      var directorySpawn = new SpawnBuilder().withInputs(directory).build();
      var fileSpawn = new SpawnBuilder().withInputs(file).build();

      assertThat(buildDiscarded(computer, directorySpawn, metadata))
          .isEqualTo(buildDiscarded(computer, fileSpawn, metadata));
    }
  }

  @Test
  public void sourceDirectories_withEqualMetadata_haveTheirOwnSubtrees() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var directories = new ArrayList<ActionInput>();
    var files = new ArrayList<ActionInput>();
    var metadata = new FakeActionInputFileCache();
    for (var name : ImmutableList.of("first_dir", "second_dir")) {
      var directory =
          ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create(name));
      directories.add(directory);
      metadata.put(directory, FileArtifactValue.createForDirectoryWithMtime(1234));
      files.add(createSourceFile(metadata, name + "/file", name + " content"));
    }
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    var directoriesSpawn = new SpawnBuilder().withInputs(directories).build();
    var filesSpawn = new SpawnBuilder().withInputs(files).build();

    assertThat(buildDiscarded(computer, directoriesSpawn, metadata))
        .isEqualTo(buildDiscarded(computer, filesSpawn, metadata));
  }

  @Test
  public void largeSourceDirectory_matchesIndividualFiles() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("large_dir"));
    var metadata = new FakeActionInputFileCache();
    var files = new ArrayList<ActionInput>();
    for (int i = 0; i < 300; i++) {
      files.add(createSourceFile(metadata, "large_dir/sub" + i % 7 + "/file" + i, "content" + i));
    }
    metadata.put(directory, FileArtifactValue.createForTesting(directory));
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    var directorySpawn = new SpawnBuilder().withInputs(directory).build();
    var filesSpawn = new SpawnBuilder().withInputs(files).build();

    var directoryTree = buildDiscarded(computer, directorySpawn, metadata);
    assertThat(directoryTree).isEqualTo(buildDiscarded(computer, filesSpawn, metadata));
    assertThat(directoryTree.inputFiles()).isEqualTo(300);
  }

  @Test
  public void sourceFile_isNotQueuedBehindSourceDirectoriesBeingDigested() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var metadata = new FakeActionInputFileCache();
    var directorySpawns = new ArrayList<Spawn>();
    for (int i = 0; i < 8; i++) {
      var directory =
          ActionsTestUtil.createArtifactWithExecPath(
              sourceRoot, PathFragment.create("held_dir" + i));
      var unused = createSourceFile(metadata, "held_dir" + i + "/file", "content " + i);
      metadata.put(directory, FileArtifactValue.createForTesting(directory));
      directorySpawns.add(new SpawnBuilder().withInputs(directory).build());
    }
    var fileSpawn =
        new SpawnBuilder().withInputs(createSourceFile(metadata, "free_file", "content")).build();
    var digestUtil = new BlockingDigestUtil();
    var computer =
        new MerkleTreeComputer(
            digestUtil,
            /* remoteExecutionCache= */ null,
            "buildRequestId",
            "commandId",
            WORKSPACE_NAME);
    var executor = Executors.newFixedThreadPool(directorySpawns.size());
    var directoryTrees = new ArrayList<Future<MerkleTree>>();
    try {
      for (var spawn : directorySpawns) {
        directoryTrees.add(executor.submit(() -> buildDiscarded(computer, spawn, metadata)));
      }
      digestUtil.awaitHeld(Math.min(4, Runtime.getRuntime().availableProcessors()));

      assertThat(buildDiscarded(computer, fileSpawn, metadata).inputFiles()).isEqualTo(1);
    } finally {
      digestUtil.release();
      executor.shutdown();
    }
    for (var directoryTree : directoryTrees) {
      assertThat(directoryTree.get().inputFiles()).isEqualTo(1);
    }
  }

  @Test
  public void spawnsWaitingForASourceDirectory_doNotHoldTheirSortedInputs() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var metadata = new FakeActionInputFileCache();
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("held_dir"));
    var unused = createSourceFile(metadata, "held_dir/file", "held content");
    metadata.put(directory, FileArtifactValue.createForTesting(directory));
    var sharedFiles = new ArrayList<ActionInput>();
    for (int i = 0; i < 100; i++) {
      sharedFiles.add(createSourceFile(metadata, "shared/file" + i, "content " + i));
    }
    int spawnCount = 16;
    var spawns = new ArrayList<Spawn>();
    for (int i = 0; i < spawnCount; i++) {
      var inputs = new ArrayList<ActionInput>(sharedFiles);
      inputs.add(directory);
      inputs.add(createSourceFile(metadata, "own/file" + i, "own content " + i));
      spawns.add(new SpawnBuilder().withInputs(inputs).build());
    }
    // Every spawn looks up the metadata of the directory once it has sorted its inputs.
    var directoryLookups = new CountDownLatch(spawnCount);
    var countingMetadata =
        new DelegatingPairInputMetadataProvider(
            new NullInputMetadataProvider() {
              @Nullable
              @Override
              public FileArtifactValue getInputMetadataChecked(ActionInput input) {
                if (input == directory) {
                  directoryLookups.countDown();
                }
                return null;
              }
            },
            metadata);
    var digestUtil = new BlockingDigestUtil();
    var computer =
        new MerkleTreeComputer(
            digestUtil,
            /* remoteExecutionCache= */ null,
            "buildRequestId",
            "commandId",
            WORKSPACE_NAME);
    // Only weakly reference the sorted inputs of the spawns, which have the size of their inputs.
    var sortedInputs = new ConcurrentLinkedQueue<WeakReference<Collection<?>>>();
    computer.setSortedInputsObserverForTesting(
        inputs -> {
          if (inputs.size() == 102) {
            sortedInputs.add(new WeakReference<>(inputs));
          }
        });
    var executor = Executors.newFixedThreadPool(spawnCount);
    var trees = new ArrayList<Future<MerkleTree>>();
    try {
      for (var spawn : spawns) {
        trees.add(executor.submit(() -> buildDiscarded(computer, spawn, countingMetadata)));
      }
      digestUtil.awaitHeld(1);
      directoryLookups.await();

      // All spawns have sorted their inputs and wait for the directory, which is held. A build pool
      // thread may still be returning from a spawn, so collect garbage until it has, but give up
      // after a fixed number of attempts.
      assertThat(sortedInputs).hasSize(spawnCount);
      for (int attempt = 0;
          attempt < 1000 && sortedInputs.stream().anyMatch(ref -> ref.get() != null);
          attempt++) {
        System.gc();
        Thread.sleep(10);
      }
      assertThat(sortedInputs.stream().filter(ref -> ref.get() != null).count()).isEqualTo(0);
    } finally {
      digestUtil.release();
      executor.shutdown();
    }
    for (var tree : trees) {
      assertThat(tree.get().inputFiles()).isEqualTo(102);
    }
    // The spawns sorted their inputs again rather than the directory being listed again.
    assertThat(fs.listings.count(directory.getPath().asFragment())).isEqualTo(1);
  }

  @Test
  public void uncachedTreeArtifact_isBuiltWithoutSortingTheSpawnInputsAgain() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var treeArtifact =
        ActionsTestUtil.createTreeArtifactWithGeneratingAction(artifactRoot, "dir/tree_artifact");
    treeArtifact.getPath().createDirectoryAndParents();
    var treeArtifactBuilder = TreeArtifactValue.newBuilder(treeArtifact);
    var treeFile = Artifact.TreeFileArtifact.createTreeOutput(treeArtifact, "file");
    FileSystemUtils.writeContentAsLatin1(treeFile.getPath(), "tree file content");
    treeArtifactBuilder.putChild(treeFile, FileArtifactValue.createForTesting(treeFile));
    metadata.putTreeArtifact(treeArtifact, treeArtifactBuilder.build());
    var sourceFile = createSourceFile(metadata, "source_file", "content");
    var spawn = new SpawnBuilder().withInputs(treeArtifact, sourceFile).build();
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    var sorts = new AtomicInteger();
    computer.setSortedInputsObserverForTesting(inputs -> sorts.incrementAndGet());

    assertThat(buildDiscarded(computer, spawn, metadata).inputFiles()).isEqualTo(2);

    // Once for the spawn and once for the tree artifact.
    assertThat(sorts.get()).isEqualTo(2);
  }

  @Test
  public void sourceDirectoryWithUnreadableFile_stopsDigestingItsOtherFiles() throws Exception {
    // The batches have to be digested at once.
    assumeTrue(Runtime.getRuntime().availableProcessors() >= 2);
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var metadata = new FakeActionInputFileCache();
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(sourceRoot, PathFragment.create("failing_dir"));
    // Two batches of 64 files, which are digested in sorted order.
    for (int i = 0; i < 128; i++) {
      var unused = createSourceFile(metadata, String.format("failing_dir/f%03d", i), "content");
    }
    metadata.put(directory, FileArtifactValue.createForTesting(directory));
    var spawn = new SpawnBuilder().withInputs(directory).build();
    var secondBatchStarted = new CountDownLatch(1);
    var firstBatchThread = new AtomicReference<Thread>();
    var secondBatchDigests = new AtomicInteger();
    var secondBatchSawFailure = new AtomicReference<Boolean>();
    var computer =
        new MerkleTreeComputer(
            new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256) {
              @Override
              public Digest compute(Path path, FileStatus status) throws IOException {
                var name = path.getBaseName();
                if (name.equals("f000")) {
                  try {
                    secondBatchStarted.await();
                  } catch (InterruptedException e) {
                    throw new InterruptedIOException();
                  }
                  firstBatchThread.set(Thread.currentThread());
                  throw new IOException("cannot read " + path);
                }
                if (name.compareTo("f064") >= 0) {
                  secondBatchDigests.incrementAndGet();
                }
                if (name.equals("f064")) {
                  secondBatchStarted.countDown();
                  // Wait until the first batch has failed and its thread has gone back to the
                  // pool, which is idle otherwise.
                  boolean failed = false;
                  for (int attempt = 0; attempt < 10000 && !failed; attempt++) {
                    var thread = firstBatchThread.get();
                    failed =
                        thread != null
                            && (thread.getState() == Thread.State.WAITING
                                || thread.getState() == Thread.State.TIMED_WAITING);
                    try {
                      Thread.sleep(1);
                    } catch (InterruptedException e) {
                      throw new InterruptedIOException();
                    }
                  }
                  secondBatchSawFailure.set(failed);
                }
                return super.compute(path, status);
              }
            },
            /* remoteExecutionCache= */ null,
            "buildRequestId",
            "commandId",
            WORKSPACE_NAME);

    var e = assertThrows(IOException.class, () -> buildDiscarded(computer, spawn, metadata));

    assertThat(e).hasMessageThat().isEqualTo("cannot read /execroot/_main/failing_dir/f000");
    assertThat(secondBatchSawFailure.get()).isTrue();
    // The error is only reported once the second batch is done, which it is after its first file.
    assertThat(secondBatchDigests.get()).isEqualTo(1);
  }

  @Test
  public void sourceDirectoryWithUnreadableFile_failsWithItsError() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var metadata = new FakeActionInputFileCache();
    var computer =
        new MerkleTreeComputer(
            new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256) {
              @Override
              public Digest compute(Path path, FileStatus status) throws IOException {
                if (path.getBaseName().equals("unreadable")) {
                  throw new IOException("cannot read " + path);
                }
                return super.compute(path, status);
              }
            },
            /* remoteExecutionCache= */ null,
            "buildRequestId",
            "commandId",
            WORKSPACE_NAME);

    // More directories fail than are listed at once, so a failure that kept its turn would hang.
    for (int i = 0; i < 8; i++) {
      var directory =
          ActionsTestUtil.createArtifactWithExecPath(
              sourceRoot, PathFragment.create("failing_dir" + i));
      var unused = createSourceFile(metadata, "failing_dir" + i + "/file", "content");
      unused = createSourceFile(metadata, "failing_dir" + i + "/unreadable", "content");
      metadata.put(directory, FileArtifactValue.createForTesting(directory));
      var spawn = new SpawnBuilder().withInputs(directory).build();

      var e = assertThrows(IOException.class, () -> buildDiscarded(computer, spawn, metadata));
      assertThat(e)
          .hasMessageThat()
          .isEqualTo("cannot read /execroot/_main/failing_dir" + i + "/unreadable");
    }

    var spawn = createSourceDirectorySpawn(metadata);
    assertThat(buildDiscarded(computer, spawn, metadata).inputFiles()).isEqualTo(1);
  }

  @Test
  public void sourceDirectoryWithDanglingSymlink_failsAsUnsupported() throws Exception {
    var sourceRoot = ArtifactRoot.asSourceRoot(Root.fromPath(execRoot));
    var metadata = new FakeActionInputFileCache();
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    for (int i = 0; i < 8; i++) {
      var directory =
          ActionsTestUtil.createArtifactWithExecPath(
              sourceRoot, PathFragment.create("dangling_dir" + i));
      directory.getPath().createDirectoryAndParents();
      directory.getPath().getChild("link").createSymbolicLink(PathFragment.create("missing"));
      metadata.put(directory, FileArtifactValue.createForTesting(directory));
      var spawn = new SpawnBuilder().withInputs(directory).build();

      var e = assertThrows(IOException.class, () -> buildDiscarded(computer, spawn, metadata));
      assertThat(e)
          .hasMessageThat()
          .isEqualTo(
              "The file type of '/execroot/_main/dangling_dir" + i + "/link' is not supported.");
    }

    var spawn = createSourceDirectorySpawn(metadata);
    assertThat(buildDiscarded(computer, spawn, metadata).inputFiles()).isEqualTo(1);
  }

  @Test
  public void interruptWhileListingSourceDirectory_interruptsTheListing() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var spawn = createSourceDirectorySpawn(metadata);
    var computer = createMerkleTreeComputer(/* uploader= */ null);
    fs.heldDirectory = execRoot.getRelative("good_dir").asFragment();

    var thrown = new AtomicReference<Throwable>();
    var buildThread =
        new Thread(
            () -> {
              try {
                var unused = buildDiscarded(computer, spawn, metadata);
              } catch (Throwable t) {
                thrown.set(t);
              }
            });
    buildThread.start();
    fs.listingHeld.await();
    buildThread.interrupt();
    buildThread.join();

    assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
    fs.listingInterrupted.await();
    fs.heldDirectory = null;
    assertThat(buildDiscarded(computer, spawn, metadata).inputFiles()).isEqualTo(1);
  }

  private Spawn createSourceDirectorySpawn(FakeActionInputFileCache metadata) throws IOException {
    var directory =
        ActionsTestUtil.createArtifactWithExecPath(
            ArtifactRoot.asSourceRoot(Root.fromPath(execRoot)), PathFragment.create("good_dir"));
    var unused = createSourceFile(metadata, "good_dir/file", "good content");
    metadata.put(directory, FileArtifactValue.createForTesting(directory));
    return new SpawnBuilder().withInputs(directory).build();
  }

  /** An {@link InputMetadataProvider} that knows nothing, to be extended. */
  private static class NullInputMetadataProvider implements InputMetadataProvider {
    @Nullable
    @Override
    public FileArtifactValue getInputMetadataChecked(ActionInput input) {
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
  }

  /** A {@link MerkleTreeUploader} that only counts calls to {@link #ensureInputsPresent}. */
  private static final class CountingMerkleTreeUploader implements MerkleTreeUploader {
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
        RemoteActionExecutionContext context, MerkleTree.Uploadable merkleTree, boolean force) {
      ensureInputsPresentCount.incrementAndGet();
    }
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
                  RemotePathResolver.createDefault(execRoot),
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
            RemotePathResolver.createDefault(execRoot),
            MerkleTreeComputer.BlobPolicy.KEEP);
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
            RemotePathResolver.createDefault(execRoot),
            MerkleTreeComputer.BlobPolicy.DISCARD);
    var retained =
        computer.buildForSpawn(
            spawn,
            tools,
            /* scrubber= */ null,
            createSpawnExecutionContext(spawn, metadata),
            RemotePathResolver.createDefault(execRoot),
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

  @Test
  public void externalSubtree_reusedForPathMappedSpawnsThatKeepExternalPaths() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var first = createSourceFile(metadata, "external/repo/include/a.h", "first");
    var second = createSourceFile(metadata, "external/repo/include/b.h", "second");
    PathMapper stripConfig =
        path ->
            path.startsWith(PathFragment.create("bazel-out/k8-opt"))
                ? PathFragment.create("bazel-out/cfg")
                    .getRelative(path.relativeTo(PathFragment.create("bazel-out/k8-opt")))
                : path;
    var digestUtil = new CountingDigestUtil();
    var computer =
        new MerkleTreeComputer(
            digestUtil, /* remoteExecutionCache= */ null, "request", "command", WORKSPACE_NAME);
    var original =
        buildDiscarded(computer, new SpawnBuilder().withInputs(first, second).build(), metadata);
    digestUtil.directoryHashes.set(0);

    var spawn = new SpawnBuilder().withInputs(first, second).setPathMapper(stripConfig).build();
    var mapped = buildDiscarded(computer, spawn, metadata);

    assertThat(mapped).isEqualTo(original);
    // Only the execroot and external directory need hashing after the repository cache hit.
    assertThat(digestUtil.directoryHashes.get()).isEqualTo(2);
    assertMatchesRetained(computer, spawn, metadata, mapped);
  }

  @Test
  public void externalSubtree_notCollapsedIfAnotherInputIsMappedIntoIt() throws Exception {
    var metadata = new FakeActionInputFileCache();
    var input = createSourceFile(metadata, "external/repo/include/a.h", "a");
    var moved = createSourceFile(metadata, "local/b.h", "b");
    PathMapper mapper =
        path ->
            path.equals(moved.getExecPath())
                ? PathFragment.create("external/repo/include/b.h")
                : path;
    var spawn = new SpawnBuilder().withInputs(input, moved).setPathMapper(mapper).build();
    var computer = createMerkleTreeComputer(/* uploader= */ null);

    var tree = buildDiscarded(computer, spawn, metadata);

    assertThat(tree.inputFiles()).isEqualTo(2);
    assertMatchesRetained(computer, spawn, metadata, tree);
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

  private MerkleTree buildDiscarded(
      MerkleTreeComputer computer, Spawn spawn, InputMetadataProvider metadata) throws Exception {
    return computer.buildForSpawn(
        spawn,
        ImmutableSet.of(),
        /* scrubber= */ null,
        createSpawnExecutionContext(spawn, metadata),
        RemotePathResolver.createDefault(execRoot),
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
            RemotePathResolver.createDefault(execRoot),
            MerkleTreeComputer.BlobPolicy.KEEP_AND_REUPLOAD);
    assertThat(tree.digest()).isEqualTo(retained.digest());
    assertThat(tree.inputFiles()).isEqualTo(retained.inputFiles());
    assertThat(tree.inputBytes()).isEqualTo(retained.inputBytes());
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
    return new MerkleTreeComputer(
        new DigestUtil(SyscallCache.NO_CACHE, DigestHashFunction.SHA256),
        uploader,
        "buildRequestId",
        "commandId",
        WORKSPACE_NAME);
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
