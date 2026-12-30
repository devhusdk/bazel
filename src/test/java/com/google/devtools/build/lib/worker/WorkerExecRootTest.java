// Copyright 2018 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.worker;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.clock.Clock;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SynchronousTreeDeleter;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.DigestUtils;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests for {@link WorkerExecRoot}. */
@RunWith(TestParameterInjector.class)
public class WorkerExecRootTest {

  private final ManualClock clock = new ManualClock();
  private final WindowsLikeFileSystem fileSystem = new WindowsLikeFileSystem(clock);

  /** The global execroot directory, where real files live. */
  private Path execRoot;
  /** The {@code workDir} directory of the worker. This is the CWD of the worker process. */
  private Path workDir;

  @Before
  public final void setupTestDirs() throws IOException {
    Path testRoot = fileSystem.getPath(TestUtils.tmpDir());
    testRoot.createDirectoryAndParents();

    execRoot = testRoot.getRelative("workspace");
    execRoot.createDirectory();
    workDir = execRoot.getRelative("sandbox/execroot/__main__");
    workDir.createDirectoryAndParents();
  }

  @Test
  public void cleanFileSystem() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.sh", "worker.sh", "#!/bin/bash")
            .addOutput("very/output.txt")
            .addWorkerFile("worker.sh");
    Path workerSh = execRoot.getRelative("worker.sh");

    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    // Pretend to do some work inside the execRoot.
    workDir.getRelative("tempdir").createDirectory();
    FileSystemUtils.createEmptyFile(workDir.getRelative("very/output.txt"));
    FileSystemUtils.createEmptyFile(workDir.getRelative("temp.txt"));
    // Modify the worker.sh so that we're able to detect whether it gets rewritten or not.
    FileSystemUtils.writeContentAsLatin1(workerSh, "#!/bin/sh");

    // Reuse the same execRoot.
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    assertThat(workDir.getRelative("worker.sh").exists()).isTrue();
    assertThat(
            FileSystemUtils.readContent(workDir.getRelative("worker.sh"), Charset.defaultCharset()))
        .isEqualTo("#!/bin/sh");
    assertThat(workDir.getRelative("tempdir").exists()).isFalse();
    assertThat(workDir.getRelative("very/output.txt").exists()).isFalse();
    assertThat(workDir.getRelative("temp.txt").exists()).isFalse();
  }

  @Test
  public void createsAndCleansInputSymlinks() throws Exception {
    // Simulate existing symlinks in the exec root to check that `WorkerExecRoot` correctly deletes
    // the unnecessary ones and updates the ones that don't point to the right target.
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .createSymlink("dir/input_symlink_1", "old_content")
            .createSymlink("dir/input_symlink_2", "unchanged")
            .createSymlink("dir/input_symlink_3", "whatever")
            .addSymlink("dir/input_symlink_1", "new_content")
            .addSymlink("dir/input_symlink_2", "unchanged");

    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false);

    // This should update the `input_symlink_{1,2,3}` according to `SandboxInputs`, i.e., update the
    // first/second (alternatively leave the second unchanged) and delete the third.
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    assertThat(workDir.getRelative("dir/input_symlink_1").readSymbolicLink())
        .isEqualTo(PathFragment.create("new_content"));
    assertThat(workDir.getRelative("dir/input_symlink_2").readSymbolicLink())
        .isEqualTo(PathFragment.create("unchanged"));
    assertThat(workDir.getRelative("dir/input_symlink_3").exists()).isFalse();
  }

  @Test
  public void createsOutputDirs() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addOutput("dir/foo/bar_kt.jar")
            .addOutput("dir/foo/bar_kt.jdeps")
            .addOutput("dir/foo/bar_kt-sources.jar")
            .addOutputDir("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_sourcegenfiles")
            .addOutputDir("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_classes")
            .addOutputDir("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_temp")
            .addOutputDir("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_generated_classes");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    assertThat(workDir.getRelative("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_sourcegenfiles").exists())
        .isTrue();
    assertThat(workDir.getRelative("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_classes").exists()).isTrue();
    assertThat(workDir.getRelative("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_temp").exists()).isTrue();
    assertThat(workDir.getRelative("dir/foo/_kotlinc/bar_kt_jvm/bar_kt_generated_classes").exists())
        .isTrue();
  }

  @Test
  public void workspaceFilesAreNotDeleted() throws Exception {
    // We want to check that `WorkerExecRoot` deletes pre-existing symlinks if they're not in the
    // `SandboxInputs`, but it does not delete the files that the symlinks point to (i.e., the files
    // in the workspace directory).
    Path neededWorkspaceFile = execRoot.getRelative("needed_file");
    Path otherWorkspaceFile = execRoot.getRelative("other_file");

    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("needed_file", "needed_file")
            .createWorkspaceDirFile("needed_file", "needed workspace content")
            .createWorkspaceDirFile("other_file", "other workspace content")
            .createSymlink("needed_file", neededWorkspaceFile.getPathString())
            .createSymlink("other_file", otherWorkspaceFile.getPathString());

    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    assertThat(workDir.getRelative("needed_file").readSymbolicLink())
        .isEqualTo(neededWorkspaceFile.asFragment());
    assertThat(workDir.getRelative("other_file").exists()).isFalse();

    assertThat(FileSystemUtils.readContent(neededWorkspaceFile, Charset.defaultCharset()))
        .isEqualTo("needed workspace content");
    assertThat(FileSystemUtils.readContent(otherWorkspaceFile, Charset.defaultCharset()))
        .isEqualTo("other workspace content");
  }

  @Test
  public void recreatesEmptyFiles() throws Exception {
    // Simulate existing non-empty file in the exec root to check that `WorkerExecRoot` will clear
    // the contents as requested by `SandboxInputs`.
    // This is interesting, because the filepath is a key in `SandboxInputs`, but its value is
    // `null`, which means "create an empty file". So after `createFileSystem` the file should be
    // empty.
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .createExecRootFile("some_file", "some content")
            .addInputFile("some_file", null);

    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(
            sandboxHelper.workDir, sandboxHelper.execRoot, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    assertThat(
            FileSystemUtils.readContent(workDir.getRelative("some_file"), Charset.defaultCharset()))
        .isEmpty();
  }

  @Test
  public void hardLinksOnlyTheJvmModulesOfTheWorker() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("jdk/lib/modules", "jdk/lib/modules", "modules")
            .addWorkerFile("jdk/lib/modules")
            .addAndCreateInputFile("jdk/bin/java.exe", "jdk/bin/java.exe", "java")
            .addWorkerFile("jdk/bin/java.exe")
            // The JDK that is compiled against, an input of the request.
            .addAndCreateInputFile("target_jdk/lib/modules", "target_jdk/lib/modules", "modules");

    createFileSystem(newExecRootForWindows(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("jdk/lib/modules", execRoot.getRelative("jdk/lib/modules"));
    for (String symlink : ImmutableList.of("jdk/bin/java.exe", "target_jdk/lib/modules")) {
      assertThat(workDir.getRelative(symlink).readSymbolicLink())
          .isEqualTo(execRoot.getRelative(symlink).asFragment());
    }
  }

  @Test
  public void symlinksJvmModulesThatAreNotAFile() throws Exception {
    execRoot.getRelative("dir/lib/modules").createDirectoryAndParents();
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("dir/lib/modules", "dir/lib/modules")
            .addWorkerFile("dir/lib/modules")
            .addInputFile("missing/lib/modules", "missing/lib/modules")
            .addWorkerFile("missing/lib/modules");

    createFileSystem(newExecRootForWindows(/* useInMemoryTracking= */ false), sandboxHelper);

    for (String symlink : ImmutableList.of("dir/lib/modules", "missing/lib/modules")) {
      assertThat(workDir.getRelative(symlink).readSymbolicLink())
          .isEqualTo(execRoot.getRelative(symlink).asFragment());
    }
  }

  @Test
  public void hardLinksTheFileThatAWorkerFileSymlinkPointsTo() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .createWorkspaceDirFile("cache/modules", "modules")
            .addInputFile("lib/modules", "lib/modules")
            .addWorkerFile("lib/modules");
    execRoot.getRelative("lib").createDirectory();
    execRoot.getRelative("lib/modules").createSymbolicLink(execRoot.getRelative("cache/modules"));

    createFileSystem(newExecRootForWindows(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("lib/modules", execRoot.getRelative("cache/modules"));
  }

  @Test
  public void keepsHardLinksForTheNextRequest(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/modules", "lib/modules", "modules")
            .addWorkerFile("lib/modules");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    createFileSystem(workerExecRoot, sandboxHelper);
    // In-memory tracking only looks at the files of a directory that has changed.
    sandboxHelper.createExecRootFile("lib/hsperfdata", "leftover");

    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(workDir.getRelative("lib/hsperfdata").exists()).isFalse();
    assertIsHardLink("lib/modules", execRoot.getRelative("lib/modules"));
    assertThat(fileSystem.hardLinksCreated).isEqualTo(1);
  }

  @Test
  public void replacesAWorkerFileThatARequestHasChanged(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/modules", "lib/modules", "modules")
            .addWorkerFile("lib/modules");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    createFileSystem(workerExecRoot, sandboxHelper);
    Path staged = workDir.getRelative("lib/modules");
    staged.delete();
    sandboxHelper.createExecRootFile("lib/modules", "changed");
    staged.setLastModifiedTimeNanos(1);

    createFileSystem(workerExecRoot, sandboxHelper);

    assertIsHardLink("lib/modules", execRoot.getRelative("lib/modules"));
  }

  @Test
  public void keepsHardLinksForTheSameToolOfAnotherExecConfig(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    // Path mapping stages the tools of both configurations, here a JDK that was built, at the same
    // path.
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("cfg/lib/modules", "k8-opt-exec/lib/modules", "modules")
            .addWorkerFile("cfg/lib/modules");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("cfg/lib/modules", "k8-opt-exec-ST-1/lib/modules", "modules")
            .addWorkerFile("cfg/lib/modules");
    execRoot.getRelative("k8-opt-exec/lib/modules").setLastModifiedTimeNanos(1000);
    execRoot.getRelative("k8-opt-exec-ST-1/lib/modules").setLastModifiedTimeNanos(2000);
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);

    for (SandboxHelper request : ImmutableList.of(first, second, second, first)) {
      createFileSystemWithMetadata(workerExecRoot, request);

      // The worker process has this file open, so it can't be replaced on Windows.
      assertIsHardLink("cfg/lib/modules", execRoot.getRelative("k8-opt-exec/lib/modules"));
    }
  }

  @Test
  public void keepsCopiedWorkerFilesForTheNextRequest(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("bin/builder.jar", "bin/builder.jar", "builder")
            .addWorkerFile("bin/builder.jar")
            .addAndCreateInputFile("bin/A.java", "bin/A.java", "old");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
    Path staged = workDir.getRelative("bin/builder.jar");
    assertThat(staged.isFile(Symlinks.NOFOLLOW)).isTrue();
    long nodeId = staged.stat(Symlinks.NOFOLLOW).getNodeId();
    // In-memory tracking only looks at the files of a directory that has changed.
    sandboxHelper.createExecRootFile("bin/leftover", "leftover");
    sandboxHelper.createWorkspaceDirFile("bin/A.java", "new");

    createFileSystemWithMetadata(workerExecRoot, sandboxHelper);

    // The worker process has this file open, so it can't be replaced on Windows.
    assertThat(staged.stat(Symlinks.NOFOLLOW).getNodeId()).isEqualTo(nodeId);
    // An input of the request can have changed, so it is always staged again.
    assertThat(
            FileSystemUtils.readContent(
                workDir.getRelative("bin/A.java"), Charset.defaultCharset()))
        .isEqualTo("new");
  }

  @Test
  public void keepsUnchangedCopiesOfInputsWithKnownDigest(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib.jar", "lib.jar", "lib")
            .addAndCreateInputFile("app.jar", "app.jar", "old")
            .addAndCreateInputFile("damaged.jar", "damaged.jar", "damaged");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    createFileSystem(workerExecRoot, sandboxHelper);
    // The worker has this file open, so it can't be deleted on Windows.
    fileSystem.openFiles.add(workDir.getRelative("lib.jar").asFragment());
    // As if extracted from an archive with fixed timestamps.
    Path appJar = execRoot.getRelative("app.jar");
    long modificationTime = appJar.getLastModifiedTimeNanos();
    FileSystemUtils.writeContentAsLatin1(appJar, "new");
    appJar.setLastModifiedTimeNanos(modificationTime);
    FileSystemUtils.writeContentAsLatin1(workDir.getRelative("damaged.jar"), "changed");

    // Like the input metadata of an action, this has the current digests.
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper
            .getSandboxInputs()
            .withInputMetadata(
                input -> FileArtifactValue.createForTesting(execRoot.getRelative(input))),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());

    for (String file : ImmutableList.of("lib.jar", "app.jar", "damaged.jar")) {
      assertThat(
              FileSystemUtils.readContent(workDir.getRelative(file), Charset.defaultCharset()))
          .isEqualTo(
              FileSystemUtils.readContent(execRoot.getRelative(file), Charset.defaultCharset()));
    }
  }

  @Test
  public void readsUnchangedCopiesOfInputsOnce(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib.jar", "lib.jar", "lib")
            .addAndCreateInputFile("app.jar", "app.jar", "old");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    Path libCopy = workDir.getRelative("lib.jar");
    Path appCopy = workDir.getRelative("app.jar");
    DigestUtils.configureCache(/* maximumSize= */ 100);
    try {
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      FileSystemUtils.writeContentAsLatin1(execRoot.getRelative("app.jar"), "longer");
      clock.advanceMillis(1);

      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);

      // The size of the other copy already shows that it is old.
      assertThat(fileSystem.digestedFiles).contains(libCopy.asFragment());
      assertThat(fileSystem.digestedFiles).doesNotContain(appCopy.asFragment());

      clock.advanceMillis(1);
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);

      assertThat(fileSystem.digestedFiles).containsNoDuplicates();
      assertThat(fileSystem.digestedFiles).contains(appCopy.asFragment());
    } finally {
      DigestUtils.configureCache(/* maximumSize= */ 0);
    }
  }

  @Test
  public void replacesSymlinkToAnotherFileWithTheSameContents(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    // With path mapping, inputs of different configurations have the same path in the sandbox.
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("cfg/x", "a/x", "same");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("cfg/x", "b/x", "same");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), useInMemoryTracking);

    createFileSystemWithMetadata(workerExecRoot, first);
    createFileSystemWithMetadata(workerExecRoot, second);
    FileSystemUtils.writeContentAsLatin1(execRoot.getRelative("b/x"), "new");
    createFileSystemWithMetadata(workerExecRoot, second);

    Path staged = workDir.getRelative("cfg/x");
    assertThat(staged.readSymbolicLink()).isEqualTo(execRoot.getRelative("b/x").asFragment());
    assertThat(FileSystemUtils.readContent(staged, Charset.defaultCharset())).isEqualTo("new");

    // The target of the symlink is gone, which must not matter.
    execRoot.getRelative("b/x").delete();
    createFileSystemWithMetadata(workerExecRoot, first);

    assertThat(staged.readSymbolicLink()).isEqualTo(execRoot.getRelative("a/x").asFragment());
  }

  @Test
  public void replacesCopyWrittenWhileItsDigestIsComputed(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("lib.jar", "lib.jar", "lib");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    Path copy = workDir.getRelative("lib.jar");
    DigestUtils.configureCache(/* maximumSize= */ 100);
    try {
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      clock.advanceMillis(1);
      fileSystem.writesAfterDigest.put(copy.asFragment(), "bad");
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      assertThat(fileSystem.writesAfterDigest).isEmpty();

      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);

      assertThat(FileSystemUtils.readContent(copy, ISO_8859_1)).isEqualTo("lib");
    } finally {
      DigestUtils.configureCache(/* maximumSize= */ 0);
    }
  }

  /** Like for the inputs of an action, the metadata of the inputs is known. */
  @Test
  public void editWithTheSameSizeAndModificationTimeReachesNoLaterRequest(
      @TestParameter boolean useInMemoryTracking,
      @TestParameter boolean isWorkerFile,
      @TestParameter boolean inTheSameClockTick)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("lib.jar", "lib.jar", "old");
    if (isWorkerFile) {
      sandboxHelper.addWorkerFile("lib.jar");
    }
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    Path copy = workDir.getRelative("lib.jar");
    DigestUtils.configureCache(/* maximumSize= */ 100);
    try {
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      // This already checks the copy.
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      if (!inTheSameClockTick) {
        clock.advanceMillis(1);
        createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
        clock.advanceMillis(1);
      }
      long modificationTime = copy.getLastModifiedTimeNanos();
      FileSystemUtils.writeContentAsLatin1(copy, "bad");
      copy.setLastModifiedTimeNanos(modificationTime);

      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);

      assertThat(FileSystemUtils.readContent(copy, ISO_8859_1)).isEqualTo("old");
    } finally {
      DigestUtils.configureCache(/* maximumSize= */ 0);
    }
  }

  @Test
  public void keepsExclusivelyOpenCopiesOfWorkerFilesOnly(
      @TestParameter boolean useInMemoryTracking, @TestParameter boolean isWorkerFile)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    fileSystem.hardLinksFail = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("tool.db", "tool.db", "tool");
    if (isWorkerFile) {
      sandboxHelper.addWorkerFile("tool.db");
    }
    Path staged = workDir.getRelative("tool.db");
    WorkerExecRoot worker = newExecRootForWindows(useInMemoryTracking);
    createFileSystemWithMetadata(worker, sandboxHelper);
    long nodeId = staged.stat().getNodeId();
    fileSystem.exclusivelyOpen.add(nodeId);

    if (!isWorkerFile) {
      // The worker is replaced by one without this file open.
      assertThrows(
          IOException.class, () -> createFileSystemWithMetadata(worker, sandboxHelper));
      return;
    }
    createFileSystemWithMetadata(worker, sandboxHelper);

    assertThat(staged.stat().getNodeId()).isEqualTo(nodeId);
  }

  private static void createFileSystemWithMetadata(
      WorkerExecRoot workerExecRoot, SandboxHelper sandboxHelper) throws Exception {
    SandboxInputs inputs = sandboxHelper.getSandboxInputs();
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        inputs.withInputMetadata(
            input -> FileArtifactValue.createForTesting(inputs.getFiles().get(input))),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());
  }

  @Test
  public void doesNotKeepTheFilesOfAnEarlierWorker() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/modules", "lib/modules", "new")
            .addWorkerFile("lib/modules")
            // Left behind by a worker of a killed server.
            .createExecRootFile("lib/modules", "old");
    execRoot.getRelative("lib/modules").setLastModifiedTimeNanos(1000);
    workDir.getRelative("lib/modules").setLastModifiedTimeNanos(1000);

    createFileSystem(newExecRootForWindows(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("lib/modules", execRoot.getRelative("lib/modules"));
  }

  @Test
  public void copiesAWorkerFileWithoutFreeHardLinks() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/modules", "lib/modules", "modules")
            .addWorkerFile("lib/modules");
    fileSystem.hardLinksFail = true;
    WorkerExecRoot workerExecRoot = newExecRootForWindows(/* useInMemoryTracking= */ false);

    createFileSystem(workerExecRoot, sandboxHelper);

    // Not a symlink, since a JVM can fail to start from one.
    Path staged = workDir.getRelative("lib/modules");
    assertThat(staged.isFile(Symlinks.NOFOLLOW)).isTrue();
    assertThat(FileSystemUtils.readContent(staged, Charset.defaultCharset())).isEqualTo("modules");
    long nodeId = staged.stat().getNodeId();

    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(staged.stat(Symlinks.NOFOLLOW).getNodeId()).isEqualTo(nodeId);
  }

  @Test
  public void copiesAWorkerFileFromAnotherDrive() throws Exception {
    assumeTrue(OS.getCurrent() == OS.WINDOWS);
    Path modules = fileSystem.getPath("Z:/cache/modules");
    modules.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(modules, "modules");
    execRoot.getRelative("lib").createDirectory();
    execRoot.getRelative("lib/modules").createSymbolicLink(modules);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("lib/modules", "lib/modules")
            .addWorkerFile("lib/modules");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(/* useInMemoryTracking= */ false);

    createFileSystem(workerExecRoot, sandboxHelper);

    Path staged = workDir.getRelative("lib/modules");
    assertThat(staged.isFile(Symlinks.NOFOLLOW)).isTrue();
    assertThat(FileSystemUtils.readContent(staged, Charset.defaultCharset())).isEqualTo("modules");
    long nodeId = staged.stat().getNodeId();
    assertThat(nodeId).isNotEqualTo(modules.stat().getNodeId());

    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(staged.stat().getNodeId()).isEqualTo(nodeId);
  }

  private WorkerExecRoot newExecRootForWindows(boolean useInMemoryTracking) {
    return new WorkerExecRoot(
        workDir,
        execRoot,
        ImmutableList.of(),
        useInMemoryTracking,
        /* stageForWindows= */ true);
  }

  private static void createFileSystem(WorkerExecRoot workerExecRoot, SandboxHelper sandboxHelper)
      throws Exception {
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter());
  }

  private void assertIsHardLink(String stagedFile, Path source) throws IOException {
    assertThat(workDir.getRelative(stagedFile).stat(Symlinks.NOFOLLOW).getNodeId())
        .isEqualTo(source.stat(Symlinks.NOFOLLOW).getNodeId());
  }

  /** Like on Windows, the change time is looked up when it is first needed, and then kept. */
  private static final class WindowsLikeFileStatus implements FileStatus {
    private final FileStatus status;
    @Nullable private Long lastChangeTimeNanos;

    WindowsLikeFileStatus(FileStatus status) {
      this.status = status;
    }

    @Override
    public boolean isFile() {
      return status.isFile();
    }

    @Override
    public boolean isDirectory() {
      return status.isDirectory();
    }

    @Override
    public boolean isSymbolicLink() {
      return status.isSymbolicLink();
    }

    @Override
    public boolean isSpecialFile() {
      return status.isSpecialFile();
    }

    @Override
    public long getSize() throws IOException {
      return status.getSize();
    }

    @Override
    public long getLastModifiedTimeNanos() throws IOException {
      return status.getLastModifiedTimeNanos();
    }

    @Override
    public long getLastChangeTimeNanos() throws IOException {
      if (lastChangeTimeNanos == null) {
        lastChangeTimeNanos = status.getLastChangeTimeNanos();
      }
      return lastChangeTimeNanos;
    }

    @Override
    public long getNodeId() throws IOException {
      return status.getNodeId();
    }

    @Override
    public int getPermissions() {
      return status.getPermissions();
    }
  }

  private static final class WindowsLikeFileSystem extends InMemoryFileSystem {
    private int hardLinksCreated = 0;
    private boolean hardLinksFail = false;
    // As without --windows_enable_symlinks.
    private boolean copiesInsteadOfSymlinks = false;
    private final Set<PathFragment> openFiles = new HashSet<>();
    // The node IDs of files that Windows doesn't let anyone else open or delete, through any link.
    private final Set<Long> exclusivelyOpen = new HashSet<>();
    private final List<PathFragment> digestedFiles = new ArrayList<>();
    // New contents that a file gets right after it was read for its digest.
    private final Map<PathFragment, String> writesAfterDigest = new HashMap<>();

    WindowsLikeFileSystem(Clock clock) {
      super(clock, DigestHashFunction.SHA256);
    }

    private void checkNotExclusivelyOpen(PathFragment path) throws IOException {
      FileStatus status = super.statIfFound(path, /* followSymlinks= */ false);
      if (status != null && exclusivelyOpen.contains(status.getNodeId())) {
        throw new IOException(path + " (being used by another process)");
      }
    }

    @Override
    public boolean supportsSymbolicLinksNatively(PathFragment path) {
      return !copiesInsteadOfSymlinks;
    }

    @Override
    public byte[] getDigest(PathFragment path) throws IOException {
      checkNotExclusivelyOpen(path);
      digestedFiles.add(path);
      byte[] digest = super.getDigest(path);
      String newContents = writesAfterDigest.remove(path);
      if (newContents != null) {
        FileSystemUtils.writeContentAsLatin1(getPath(path), newContents);
      }
      return digest;
    }

    @Override
    public FileStatus statIfFound(PathFragment path, boolean followSymlinks) throws IOException {
      FileStatus status = super.statIfFound(path, followSymlinks);
      return status == null ? null : new WindowsLikeFileStatus(status);
    }

    @Override
    public boolean delete(PathFragment path) throws IOException {
      if (openFiles.contains(path)) {
        throw new IOException(path + " (Permission denied)");
      }
      checkNotExclusivelyOpen(path);
      FileStatus status = super.statIfFound(path, /* followSymlinks= */ false);
      if (status != null && status.isFile()) {
        // This changes the change time of the other links, too.
        setLastModifiedTimeNanos(path, status.getLastModifiedTimeNanos());
      }
      return super.delete(path);
    }

    @Override
    public void createFSDependentHardLink(PathFragment linkPath, PathFragment originalPath)
        throws IOException {
      if (hardLinksFail) {
        throw new IOException(linkPath + " (Too many links)");
      }
      super.createFSDependentHardLink(linkPath, originalPath);
      hardLinksCreated++;
    }

    @Override
    public void createSymbolicLink(
        PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
        throws IOException {
      if (!copiesInsteadOfSymlinks) {
        super.createSymbolicLink(linkPath, targetFragment, type);
        return;
      }
      Path target = getPath(targetFragment);
      Path link = getPath(linkPath);
      FileSystemUtils.copyFile(target, link);
    }
  }
}
