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
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.sandbox.SynchronousTreeDeleter;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.nio.charset.Charset;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests for {@link WorkerExecRoot}. */
@RunWith(TestParameterInjector.class)
public class WorkerExecRootTest {

  private final HardLinkCountingFileSystem fileSystem = new HardLinkCountingFileSystem();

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
  public void hardLinksOnlyExistingWorkerFiles() throws Exception {
    execRoot.getRelative("jdk/dir").createDirectoryAndParents();
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("jdk/java.exe", "jdk/java.exe", "java")
            .addWorkerFile("jdk/java.exe")
            .addInputFile("jdk/dir", "jdk/dir")
            .addWorkerFile("jdk/dir")
            .addInputFile("jdk/missing", "jdk/missing")
            .addWorkerFile("jdk/missing")
            .addAndCreateInputFile("Lib.java", "Lib.java", "class Lib {}");

    createFileSystem(newHardLinkingExecRoot(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("jdk/java.exe", execRoot.getRelative("jdk/java.exe"));
    for (String symlink : ImmutableList.of("jdk/dir", "jdk/missing", "Lib.java")) {
      assertThat(workDir.getRelative(symlink).readSymbolicLink())
          .isEqualTo(execRoot.getRelative(symlink).asFragment());
    }
  }

  @Test
  public void hardLinksTheFileThatAWorkerFileSymlinkPointsTo() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .createWorkspaceDirFile("cache/modules", "modules")
            .addInputFile("modules", "modules")
            .addWorkerFile("modules");
    execRoot.getRelative("modules").createSymbolicLink(execRoot.getRelative("cache/modules"));

    createFileSystem(newHardLinkingExecRoot(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("modules", execRoot.getRelative("cache/modules"));
  }

  @Test
  public void keepsHardLinksForTheNextRequest(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("jdk/modules", "jdk/modules", "modules")
            .addWorkerFile("jdk/modules");
    WorkerExecRoot workerExecRoot = newHardLinkingExecRoot(useInMemoryTracking);
    createFileSystem(workerExecRoot, sandboxHelper);
    // In-memory tracking only looks at the files of a directory that has changed.
    sandboxHelper.createExecRootFile("jdk/hsperfdata", "leftover");

    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(workDir.getRelative("jdk/hsperfdata").exists()).isFalse();
    assertIsHardLink("jdk/modules", execRoot.getRelative("jdk/modules"));
    assertThat(fileSystem.hardLinksCreated).isEqualTo(1);
  }

  @Test
  public void replacesAWorkerFileThatARequestHasChanged(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("jdk/modules", "jdk/modules", "modules")
            .addWorkerFile("jdk/modules");
    WorkerExecRoot workerExecRoot = newHardLinkingExecRoot(useInMemoryTracking);
    createFileSystem(workerExecRoot, sandboxHelper);
    Path staged = workDir.getRelative("jdk/modules");
    staged.delete();
    sandboxHelper.createExecRootFile("jdk/modules", "changed");
    staged.setLastModifiedTimeNanos(1);

    createFileSystem(workerExecRoot, sandboxHelper);

    assertIsHardLink("jdk/modules", execRoot.getRelative("jdk/modules"));
  }

  @Test
  public void keepsHardLinksForTheSameToolOfAnotherExecConfig(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    // Path mapping stages the tools of both configurations at the same path.
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("cfg/tool.jar", "k8-opt-exec/tool.jar", "tool")
            .addWorkerFile("cfg/tool.jar");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("cfg/tool.jar", "k8-opt-exec-ST-1/tool.jar", "tool")
            .addWorkerFile("cfg/tool.jar");
    execRoot.getRelative("k8-opt-exec/tool.jar").setLastModifiedTimeNanos(1000);
    execRoot.getRelative("k8-opt-exec-ST-1/tool.jar").setLastModifiedTimeNanos(2000);
    WorkerExecRoot workerExecRoot = newHardLinkingExecRoot(useInMemoryTracking);

    for (SandboxHelper request : ImmutableList.of(first, second, second, first)) {
      createFileSystem(workerExecRoot, request);

      // The worker process has this file open, so it can't be replaced on Windows.
      assertIsHardLink("cfg/tool.jar", execRoot.getRelative("k8-opt-exec/tool.jar"));
    }
  }

  @Test
  public void doesNotReuseTheDirectoryOfAnEarlierWorker() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("tool.jar", "tool.jar", "new")
            .addWorkerFile("tool.jar")
            // Left behind by a worker of a killed server.
            .createExecRootFile("tool.jar", "old");
    execRoot.getRelative("tool.jar").setLastModifiedTimeNanos(1000);
    workDir.getRelative("tool.jar").setLastModifiedTimeNanos(1000);

    createFileSystem(newHardLinkingExecRoot(/* useInMemoryTracking= */ false), sandboxHelper);

    assertIsHardLink("tool.jar", execRoot.getRelative("tool.jar"));
  }

  @Test
  public void copiesAWorkerFileWithoutFreeHardLinks() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("jdk/modules", "jdk/modules", "modules")
            .addWorkerFile("jdk/modules");
    fileSystem.hardLinksFail = true;
    WorkerExecRoot workerExecRoot = newHardLinkingExecRoot(/* useInMemoryTracking= */ false);

    createFileSystem(workerExecRoot, sandboxHelper);

    // Not a symlink, since a JVM can fail to start from one.
    Path staged = workDir.getRelative("jdk/modules");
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
    execRoot.getRelative("modules").createSymbolicLink(modules);
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("modules", "modules")
            .addWorkerFile("modules");
    WorkerExecRoot workerExecRoot = newHardLinkingExecRoot(/* useInMemoryTracking= */ false);

    createFileSystem(workerExecRoot, sandboxHelper);

    Path staged = workDir.getRelative("modules");
    assertThat(staged.isFile(Symlinks.NOFOLLOW)).isTrue();
    assertThat(FileSystemUtils.readContent(staged, Charset.defaultCharset())).isEqualTo("modules");
    long nodeId = staged.stat().getNodeId();
    assertThat(nodeId).isNotEqualTo(modules.stat().getNodeId());

    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(staged.stat().getNodeId()).isEqualTo(nodeId);
  }

  private WorkerExecRoot newHardLinkingExecRoot(boolean useInMemoryTracking) {
    return new WorkerExecRoot(
        workDir,
        execRoot,
        ImmutableList.of(),
        useInMemoryTracking,
        /* hardLinkWorkerFiles= */ true);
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

  private static final class HardLinkCountingFileSystem extends InMemoryFileSystem {
    private int hardLinksCreated = 0;
    private boolean hardLinksFail = false;

    HardLinkCountingFileSystem() {
      super(DigestHashFunction.SHA256);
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
  }
}
