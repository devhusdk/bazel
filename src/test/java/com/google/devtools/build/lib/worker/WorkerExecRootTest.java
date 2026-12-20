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
import static org.junit.Assert.assertThrows;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.sandbox.AsynchronousTreeDeleter;
import com.google.devtools.build.lib.sandbox.HardlinkSources;
import com.google.devtools.build.lib.sandbox.SynchronousTreeDeleter;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileAccessException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.FileSystemException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link WorkerExecRoot}. */
@RunWith(JUnit4.class)
public class WorkerExecRootTest {

  /** The global execroot directory, where real files live. */
  private Path execRoot;
  /** The {@code workDir} directory of the worker. This is the CWD of the worker process. */
  private Path workDir;

  @Before
  public final void setupTestDirs() throws IOException {
    FileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);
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

    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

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
        new SynchronousTreeDeleter(),
        linkSources());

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

    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);

    // This should update the `input_symlink_{1,2,3}` according to `SandboxInputs`, i.e., update the
    // first/second (alternatively leave the second unchanged) and delete the third.
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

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
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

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

    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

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
        new WorkerExecRoot(sandboxHelper.workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(
            FileSystemUtils.readContent(workDir.getRelative("some_file"), Charset.defaultCharset()))
        .isEmpty();
  }

  @Test
  public void createsAndDeletesSiblingExternalRepoFiles() throws Exception {
    // With the sibling repository layout, external repository source files are no longer symlinked
    // under <execroot>/external/<repo name>/<path>. Instead, they become *siblings* of the main
    // workspace files in that they're placed at <execroot>/../<repo name>/<path>. Simulate this
    // layout and check if inputs are correctly created and irrelevant symlinks are deleted.

    Path fooRepoDir = execRoot.getRelative("external_dir/foo");
    Path input1 = fooRepoDir.getRelative("bar/input1");
    Path input2 = fooRepoDir.getRelative("input2");
    Path random = fooRepoDir.getRelative("bar/random");

    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .createWorkspaceDirFile("external_dir/foo/bar/input1", "This is input1.")
            .createWorkspaceDirFile("external_dir/foo/input2", "This is input2.")
            .createWorkspaceDirFile("external_dir/foo/bar/random", "This is random.")
            .createSymlink("../foo/bar/input1", input1.getPathString())
            .createSymlink("../foo/bar/random", random.getPathString())
            .addInputFile("../foo/bar/input1", input1.getPathString())
            .addInputFile("../foo/input2", input2.getPathString());

    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(workDir.getRelative("../foo/bar/input1").readSymbolicLink())
        .isEqualTo(input1.asFragment());
    assertThat(workDir.getRelative("../foo/input2").readSymbolicLink())
        .isEqualTo(input2.asFragment());
    assertThat(workDir.getRelative("bar/random").exists()).isFalse();
  }

  /**
   * A file system that, like Windows without symlink support, stages copies instead of symlinks and
   * cannot delete or rename files that a running process holds open, nor rename directories that
   * contain them. Like {@code WindowsFileSystem}, it throws a {@link FileAccessException}. It can't
   * hard link files unless a test allows it, so inputs are staged as copies.
   */
  private static final class CopyingFileSystem extends InMemoryFileSystem {
    private final Set<PathFragment> openFiles = new HashSet<>();
    private Predicate<PathFragment> linkable = path -> false;

    CopyingFileSystem() {
      super(DigestHashFunction.SHA256);
    }

    @Override
    public void createSymbolicLink(
        PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
        throws IOException {
      PathFragment target = linkPath.getParentDirectory().getRelative(targetFragment);
      Path link = getPath(linkPath);
      FileSystemUtils.copyFile(getPath(target), link);
      link.setLastModifiedTime(getPath(target).getLastModifiedTime());
    }

    @Override
    public boolean supportsSymbolicLinksNatively(PathFragment path) {
      return false;
    }

    @Override
    public void createFSDependentHardLink(PathFragment linkPath, PathFragment originalPath)
        throws IOException {
      if (!linkable.test(originalPath)) {
        throw new FileSystemException(
            linkPath.getPathString(), originalPath.getPathString(), "Too many links");
      }
      super.createFSDependentHardLink(linkPath, originalPath);
    }

    @Override
    public boolean delete(PathFragment path) throws IOException {
      if (openFiles.contains(path)) {
        throw new FileAccessException(path + " (Permission denied)");
      }
      return super.delete(path);
    }

    @Override
    public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
      if (openFiles.stream().anyMatch(open -> open.startsWith(sourcePath))) {
        throw new FileAccessException(sourcePath + " -> " + targetPath + " (Permission denied)");
      }
      super.renameTo(sourcePath, targetPath);
    }
  }

  /** Returns where the worker links to copies of inputs it can't link to, below {@code execRoot}. */
  private HardlinkSources linkSources() {
    return new HardlinkSources(execRoot.getRelative("link_sources"));
  }

  /** Sets up {@code execRoot} and {@code workDir} on {@code fileSystem}. */
  private void setupTestDirs(FileSystem fileSystem) throws IOException {
    Path testRoot = fileSystem.getPath(TestUtils.tmpDir());
    execRoot = testRoot.getRelative("workspace");
    execRoot.createDirectoryAndParents();
    workDir = execRoot.getRelative("sandbox/execroot/__main__");
    workDir.createDirectoryAndParents();
  }

  @Test
  public void keepsUnchangedCopiesOfWorkerFiles() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe");
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());
    assertThat(workDir.getRelative("worker.exe").isSymbolicLink()).isFalse();

    // The running worker holds its own executable open.
    fileSystem.openFiles.add(workDir.getRelative("worker.exe").asFragment());

    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("worker.exe"), ISO_8859_1))
        .isEqualTo("worker");
  }

  @Test
  public void recopiesChangedInputWithSameSizeAndModificationTime() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe")
            .addAndCreateInputFile("input.txt", "input.txt", "old");
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    // Change an input without changing its size or modification time, as extracting an archive
    // with fixed timestamps does.
    Path input = execRoot.getRelative("input.txt");
    long modificationTime = input.getLastModifiedTime();
    FileSystemUtils.writeContentAsLatin1(input, "new");
    input.setLastModifiedTime(modificationTime);

    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("input.txt"), ISO_8859_1))
        .isEqualTo("new");
  }

  @Test
  public void keepsUnchangedCopiesOfInputsWithKnownDigest() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe")
            .addAndCreateInputFile("lib.jar", "lib.jar", "lib")
            .addAndCreateInputFile("app.jar", "app.jar", "old");
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    // The worker holds a classpath jar of the previous request open, as Scalac does.
    fileSystem.openFiles.add(workDir.getRelative("lib.jar").asFragment());
    // Another input changes without changing its size or modification time.
    Path appJar = execRoot.getRelative("app.jar");
    long modificationTime = appJar.getLastModifiedTime();
    FileSystemUtils.writeContentAsLatin1(appJar, "new");
    appJar.setLastModifiedTime(modificationTime);

    // Like the action's input metadata, report the current digests of the inputs.
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper
            .getSandboxInputs()
            .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("lib.jar"), ISO_8859_1))
        .isEqualTo("lib");
    assertThat(FileSystemUtils.readContent(workDir.getRelative("app.jar"), ISO_8859_1))
        .isEqualTo("new");
  }

  @Test
  public void keepsCopiesOfWorkerFilesWithSameContentAndNewModificationTime() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe");
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    fileSystem.openFiles.add(workDir.getRelative("worker.exe").asFragment());
    // The tool is extracted again with the same content but a new modification time.
    Path workerExe = execRoot.getRelative("worker.exe");
    workerExe.setLastModifiedTime(workerExe.getLastModifiedTime() + 60_000);

    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper
            .getSandboxInputs()
            .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("worker.exe"), ISO_8859_1))
        .isEqualTo("worker");
  }

  @Test
  public void doesNotReuseDirectoryOfEarlierWorker() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe");
    // An earlier worker with the same ID, e.g. of a killed server, left a copy of a different
    // worker.exe with the same size and modification time.
    Path staleCopy = workDir.getRelative("worker.exe");
    FileSystemUtils.writeContentAsLatin1(staleCopy, "stale!");
    staleCopy.setLastModifiedTime(execRoot.getRelative("worker.exe").getLastModifiedTime());

    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("worker.exe"), ISO_8859_1))
        .isEqualTo("worker");
  }

  @Test
  public void keepsUnchangedCopiesWithInMemoryTracking() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib.jar", "lib.jar", "lib")
            .addAndCreateInputFile("app.jar", "app.jar", "old");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, ImmutableList.of(), /* useInMemoryTracking= */ true);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    fileSystem.openFiles.add(workDir.getRelative("lib.jar").asFragment());
    Path appJar = execRoot.getRelative("app.jar");
    long modificationTime = appJar.getLastModifiedTime();
    FileSystemUtils.writeContentAsLatin1(appJar, "new");
    appJar.setLastModifiedTime(modificationTime);

    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper
            .getSandboxInputs()
            .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());

    assertThat(FileSystemUtils.readContent(workDir.getRelative("lib.jar"), ISO_8859_1))
        .isEqualTo("lib");
    assertThat(FileSystemUtils.readContent(workDir.getRelative("app.jar"), ISO_8859_1))
        .isEqualTo("new");
  }

  /**
   * Stages the inputs of two requests of a Scalac-like worker that holds a classpath jar of the
   * first request open, then of a third request after it closed the jar. Only the first request
   * has inputs under {@code maven/}.
   */
  private void keepsUnneededOpenFilesUntilClosed(
      CopyingFileSystem fileSystem, boolean useInMemoryTracking, TreeDeleter treeDeleter)
      throws Exception {
    SandboxHelper laterRequests =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe")
            .addAndCreateInputFile("src/b.scala", "src/b.scala", "b");
    SandboxHelper firstRequest =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("worker.exe", "worker.exe", "worker")
            .addWorkerFile("worker.exe")
            .addAndCreateInputFile("src/a.scala", "src/a.scala", "a")
            .addAndCreateInputFile("maven/com/a/a.jar", "maven/com/a/a.jar", "a")
            .addAndCreateInputFile("maven/com/b/b.jar", "maven/com/b/b.jar", "b");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, ImmutableList.of(), useInMemoryTracking);
    workerExecRoot.createFileSystem(
        firstRequest.getWorkerFiles(),
        firstRequest.getSandboxInputs(),
        firstRequest.getSandboxOutputs(),
        treeDeleter,
        linkSources());
    fileSystem.openFiles.add(workDir.getRelative("worker.exe").asFragment());
    fileSystem.openFiles.add(workDir.getRelative("maven/com/a/a.jar").asFragment());

    workerExecRoot.createFileSystem(
        laterRequests.getWorkerFiles(),
        laterRequests.getSandboxInputs(),
        laterRequests.getSandboxOutputs(),
        treeDeleter,
        linkSources());

    assertThat(workDir.getRelative("maven/com/a/a.jar").exists()).isTrue();
    assertThat(workDir.getRelative("maven/com/b").exists()).isFalse();
    assertThat(workDir.getRelative("src/a.scala").exists()).isFalse();
    assertThat(FileSystemUtils.readContent(workDir.getRelative("src/b.scala"), ISO_8859_1))
        .isEqualTo("b");

    // The worker closes the jar, so the next cleanup deletes it, also with in-memory tracking.
    fileSystem.openFiles.remove(workDir.getRelative("maven/com/a/a.jar").asFragment());
    workerExecRoot.createFileSystem(
        laterRequests.getWorkerFiles(),
        laterRequests.getSandboxInputs(),
        laterRequests.getSandboxOutputs(),
        treeDeleter,
        linkSources());

    assertThat(workDir.getRelative("maven").exists()).isFalse();
    assertThat(FileSystemUtils.readContent(workDir.getRelative("worker.exe"), ISO_8859_1))
        .isEqualTo("worker");
  }

  @Test
  public void keepsUnneededOpenFilesUntilClosed() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    keepsUnneededOpenFilesUntilClosed(
        fileSystem, /* useInMemoryTracking= */ false, new SynchronousTreeDeleter());
  }

  @Test
  public void keepsUnneededOpenFilesUntilClosed_withInMemoryTracking() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    keepsUnneededOpenFilesUntilClosed(
        fileSystem, /* useInMemoryTracking= */ true, new SynchronousTreeDeleter());
  }

  @Test
  public void keepsUnneededOpenFilesUntilClosed_withAsynchronousTreeDeleter() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    AsynchronousTreeDeleter treeDeleter =
        new AsynchronousTreeDeleter(execRoot.getRelative("sandbox/_trash"));
    try {
      keepsUnneededOpenFilesUntilClosed(fileSystem, /* useInMemoryTracking= */ false, treeDeleter);
    } finally {
      treeDeleter.shutdown();
    }
  }

  @Test
  public void linksWorkersToOneCopyOfAnInputWithTooManyLinks() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("tool.dll", "tool.dll", "tool");
    // Like NTFS, the file system can't link to an input that has 1024 links already.
    PathFragment tool = execRoot.getRelative("tool.dll").asFragment();
    fileSystem.linkable = path -> !path.equals(tool);
    HardlinkSources linkSources = linkSources();
    ImmutableList<Path> workDirs =
        ImmutableList.of(workDir, execRoot.getRelative("sandbox2/execroot/__main__"));

    for (Path dir : workDirs) {
      new WorkerExecRoot(dir, ImmutableList.of(), false)
          .createFileSystem(
              sandboxHelper.getWorkerFiles(),
              sandboxHelper
                  .getSandboxInputs()
                  .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
              sandboxHelper.getSandboxOutputs(),
              new SynchronousTreeDeleter(),
              linkSources);
    }

    assertThat(linkSources.directory().getDirectoryEntries()).hasSize(1);
    for (Path dir : workDirs) {
      assertThat(FileSystemUtils.readContent(dir.getRelative("tool.dll"), ISO_8859_1))
          .isEqualTo("tool");
    }
  }

  @Test
  public void workerOfEarlierCommand_keepsItsInputsWhenTheirCopiesAreDeleted() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("tool.dll", "tool.dll", "tool");
    PathFragment tool = execRoot.getRelative("tool.dll").asFragment();
    fileSystem.linkable = path -> !path.equals(tool);
    Path linkSourcesBase = execRoot.getRelative("_link_sources");
    UUID firstCommand = UUID.randomUUID();
    UUID secondCommand = UUID.randomUUID();
    Path secondWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");

    stageWorker(
        workDir, sandboxHelper, WorkerModule.linkSourcesForCommand(linkSourcesBase, firstCommand));
    assertThat(linkSourcesBase.getChild(firstCommand.toString()).getDirectoryEntries()).hasSize(1);
    StoredEventHandler events = new StoredEventHandler();
    WorkerModule.removeEarlierLinkSources(linkSourcesBase, events);
    stageWorker(
        secondWorkDir,
        sandboxHelper,
        WorkerModule.linkSourcesForCommand(linkSourcesBase, secondCommand));

    assertThat(events.getEvents()).isEmpty();
    // The first worker's link keeps the contents of the copy that the second command deleted.
    assertThat(FileSystemUtils.readContent(workDir.getRelative("tool.dll"), ISO_8859_1))
        .isEqualTo("tool");
    assertThat(FileSystemUtils.readContent(secondWorkDir.getRelative("tool.dll"), ISO_8859_1))
        .isEqualTo("tool");
    assertThat(linkSourcesBase.getDirectoryEntries())
        .containsExactly(linkSourcesBase.getChild(secondCommand.toString()));
    assertThat(linkSourcesBase.getChild(secondCommand.toString()).getDirectoryEntries())
        .hasSize(1);
  }

  private void stageWorker(Path dir, SandboxHelper sandboxHelper, HardlinkSources linkSources)
      throws Exception {
    new WorkerExecRoot(dir, ImmutableList.of(), false)
        .createFileSystem(
            sandboxHelper.getWorkerFiles(),
            sandboxHelper
                .getSandboxInputs()
                .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
            sandboxHelper.getSandboxOutputs(),
            new SynchronousTreeDeleter(),
            linkSources);
  }

  @Test
  public void failsToReplaceChangedOpenInput() throws Exception {
    CopyingFileSystem fileSystem = new CopyingFileSystem();
    setupTestDirs(fileSystem);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("lib.jar", "lib.jar", "old");
    WorkerExecRoot workerExecRoot = new WorkerExecRoot(workDir, ImmutableList.of(), false);
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        sandboxHelper.getSandboxInputs(),
        sandboxHelper.getSandboxOutputs(),
        new SynchronousTreeDeleter(),
        linkSources());
    fileSystem.openFiles.add(workDir.getRelative("lib.jar").asFragment());
    FileSystemUtils.writeContentAsLatin1(execRoot.getRelative("lib.jar"), "new");

    // The open copy can't be kept, since the input changed, and can't be replaced.
    assertThrows(
        FileAccessException.class,
        () ->
            workerExecRoot.createFileSystem(
                sandboxHelper.getWorkerFiles(),
                sandboxHelper
                    .getSandboxInputs()
                    .withInputDigests(input -> execRoot.getRelative(input).getDigest()),
                sandboxHelper.getSandboxOutputs(),
                new SynchronousTreeDeleter(),
                linkSources()));
  }
}
