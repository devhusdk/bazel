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
import static com.google.devtools.build.lib.vfs.Dirent.Type.SYMLINK;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.clock.Clock;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SynchronousTreeDeleter;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.DigestUtils;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.lib.vfs.util.CaseInsensitiveFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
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
  private final TickingClock fileSystemClock = new TickingClock(clock);
  private final WindowsLikeFileSystem fileSystem = new WindowsLikeFileSystem(fileSystemClock);

  /** The global execroot directory, where real files live. */
  private Path execRoot;
  /** The {@code workDir} directory of the worker. This is the CWD of the worker process. */
  private Path workDir;

  private WorkerInputStore inputStore;

  @Before
  public final void setupTestDirs() throws IOException {
    Path testRoot = fileSystem.getPath(TestUtils.tmpDir());
    testRoot.createDirectoryAndParents();

    execRoot = testRoot.getRelative("workspace");
    execRoot.createDirectory();
    workDir = execRoot.getRelative("sandbox/execroot/__main__");
    workDir.createDirectoryAndParents();
    inputStore = new WorkerInputStore(testRoot.getRelative("inputs"));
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
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false, inputStore);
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
  public void removesWhatARequestLeftBehind() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("replaced/in", "replaced/in", "input")
            .addAndCreateInputFile("deleted/in", "deleted/in", "input")
            .addAndCreateInputFile("moved/dir/in", "moved/dir/in", "input")
            .addAndCreateInputFile("a/b/c/in", "a/b/c/in", "input")
            .addInputFile("empty/in", null);
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    createFileSystem(workerExecRoot, sandboxHelper);

    // Repeated, since the repairs also change the directories.
    for (int request = 0; request < 3; request++) {
      clock.advanceMillis(1);
      workDir.getRelative("replaced/in").delete();
      sandboxHelper.createExecRootFile("replaced/in", "bad");
      workDir.getRelative("deleted/in").delete();
      workDir.getRelative("moved/dir").renameTo(workDir.getRelative("moved/away"));
      sandboxHelper.createExecRootFile("a/b/c/undeclared", "bad");
      sandboxHelper.createExecRootFile("a/undeclared/file", "bad");
      FileSystemUtils.writeContentAsLatin1(workDir.getRelative("empty/in"), "bad");
      clock.advanceMillis(1);

      createFileSystem(workerExecRoot, sandboxHelper);

      for (String input :
          ImmutableList.of("replaced/in", "deleted/in", "moved/dir/in", "a/b/c/in")) {
        assertThat(workDir.getRelative(input).readSymbolicLink())
            .isEqualTo(execRoot.getRelative(input).asFragment());
      }
      assertThat(FileSystemUtils.readContent(workDir.getRelative("empty/in"), ISO_8859_1))
          .isEmpty();
      assertThat(workDir.getRelative("moved").getDirectoryEntries())
          .containsExactly(workDir.getRelative("moved/dir"));
      assertThat(workDir.getRelative("a").getDirectoryEntries())
          .containsExactly(workDir.getRelative("a/b"));
      assertThat(workDir.getRelative("a/b/c").getDirectoryEntries())
          .containsExactly(workDir.getRelative("a/b/c/in"));
    }
  }

  @Test
  public void removesFileThatTheWorkerWritesWhileTheNextRequestIsPrepared() throws Exception {
    testRemovesLateFile(/* clockStepMillis= */ 0);
  }

  @Test
  public void removesFileWrittenAfterTheClockWasSetBackDuringPreparation() throws Exception {
    testRemovesLateFile(/* clockStepMillis= */ -500_000);
  }

  private void testRemovesLateFile(long clockStepMillis) throws Exception {
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("dir/in", "dir/in", "input")
            .addAndCreateInputFile("first", "first", "input");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("dir/in", "dir/in")
            .addAndCreateInputFile("second", "second", "input");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, first);
    Path lateFile = workDir.getRelative("dir/late");
    fileSystem.writesAfterSymlink.put(workDir.getRelative("second").asFragment(), lateFile);
    fileSystem.clockStepBeforeWrite = clockStepMillis;

    createFileSystem(workerExecRoot, second);
    assertThat(lateFile.exists()).isTrue();
    createFileSystem(workerExecRoot, second);

    assertThat(lateFile.exists()).isFalse();
    assertThat(workDir.getRelative("dir/in").isSymbolicLink()).isTrue();
  }

  @Test
  public void removesFileWrittenInTheSameClockTickAsTheLastRead() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("dir/in", "dir/in", "input");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);
    Path input = workDir.getRelative("dir/in");
    Path lateFile = workDir.getRelative("dir/late");
    fileSystemClock.ticks = false;
    input.delete();
    fileSystem.writesAfterSymlink.put(input.asFragment(), lateFile);

    createFileSystem(workerExecRoot, sandboxHelper);
    assertThat(lateFile.exists()).isTrue();
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);

    assertThat(lateFile.exists()).isFalse();
  }

  @Test
  public void removesFileWrittenAfterTheClockWasSetBack() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("dir/in", "dir/in", "input")
            .addInputFile("dir/empty", null);
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);

    for (int request = 0; request < 3; request++) {
      clock.advanceMillis(-100_000);
      sandboxHelper.createExecRootFile("dir/undeclared", "bad");
      FileSystemUtils.writeContentAsLatin1(workDir.getRelative("dir/empty"), "bad");

      createFileSystem(workerExecRoot, sandboxHelper);

      assertThat(workDir.getRelative("dir").getDirectoryEntries())
          .containsExactly(workDir.getRelative("dir/in"), workDir.getRelative("dir/empty"));
      assertThat(workDir.getRelative("dir/empty").getFileSize()).isEqualTo(0);
    }
  }

  @Test
  public void doesNotCheckDirectoriesThatTheNextRequestDoesNotNeed() throws Exception {
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/shared", "lib/shared", "input")
            .addAndCreateInputFile("lib/first", "lib/first", "input")
            .addAndCreateInputFile("first/in", "first/in", "input");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("lib/shared", "lib/shared")
            .addAndCreateInputFile("second/in", "second/in", "input");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, first);
    for (String dir : ImmutableList.of("lib", "first")) {
      FileSystemUtils.writeContentAsLatin1(workDir.getRelative(dir + "/undeclared"), "bad");
    }

    createFileSystem(workerExecRoot, second);

    assertThat(fileSystem.symlinksRead)
        .containsExactly(
            workDir.getRelative("lib/shared").asFragment(),
            workDir.getRelative("lib/first").asFragment());
    assertThat(workDir.getDirectoryEntries())
        .containsExactly(workDir.getRelative("lib"), workDir.getRelative("second"));
    assertThat(workDir.getRelative("lib").getDirectoryEntries())
        .containsExactly(workDir.getRelative("lib/shared"));
  }

  @Test
  public void readsOnlyDirectoriesThatChangedSinceTheLastRequest() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib/a/in", "lib/a/in", "input")
            .addAndCreateInputFile("lib/b/in", "lib/b/in", "input")
            .addOutput("out/result");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);

    for (int request = 0; request < 3; request++) {
      sandboxHelper.createExecRootFile("out/result", "output");
      fileSystem.directoriesRead.clear();

      createFileSystem(workerExecRoot, sandboxHelper);

      assertThat(workDir.getRelative("out/result").exists()).isFalse();
      assertThat(fileSystem.directoriesRead)
          .containsExactly(workDir.getRelative("out").asFragment());
    }
  }

  @Test
  public void removesInputsOfAnotherDirectoryMovedOverOne() throws Exception {
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("dir/a/sub/in", "a", "a")
            .addAndCreateInputFile("dir/b/sub/in", "b", "b")
            .addInputFile("dir/b/sub/extra", "b");
    SandboxHelper second = new SandboxHelper(execRoot, workDir).addInputFile("dir/a/sub/in", "a");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, first);
    Path a = workDir.getRelative("dir/a");
    replaceWithSameChangeTimeOfSub(a, workDir.getRelative("dir/b"));

    createFileSystem(workerExecRoot, second);

    Path input = a.getRelative("sub/in");
    assertThat(a.getRelative("sub").getDirectoryEntries()).containsExactly(input);
    assertThat(input.readSymbolicLink()).isEqualTo(execRoot.getRelative("a").asFragment());
  }

  /** Moves {@code source} over {@code dir}, as if both had a "sub" with the same change time. */
  private void replaceWithSameChangeTimeOfSub(Path dir, Path source) throws IOException {
    Path sub = dir.getRelative("sub");
    long changeTime = sub.stat().getLastChangeTimeNanos();
    dir.deleteTree();
    source.renameTo(dir);
    // Directories that Bazel creates together can have the same change time.
    long now = clock.currentTimeMillis();
    clock.advanceMillis(NANOSECONDS.toMillis(changeTime) - 1 - now);
    sub.chmod(0755);
    clock.advanceMillis(now - NANOSECONDS.toMillis(changeTime));
    assertThat(sub.stat().getLastChangeTimeNanos()).isEqualTo(changeTime);
  }

  @Test
  public void checksMovedDirectoryAfterAnInterruptedRequest() throws Exception {
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("dir/a/sub/in", "a", "a")
            .addAndCreateInputFile("dir/b/sub/in", "b", "b");
    SandboxHelper interrupted = new SandboxHelper(execRoot, workDir).addInputFile("dir/in", "a");
    SandboxHelper last = new SandboxHelper(execRoot, workDir).addInputFile("dir/a/sub/in", "a");
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, first);
    Path a = workDir.getRelative("dir/a");
    Path sub = a.getRelative("sub");
    replaceWithSameChangeTimeOfSub(a, workDir.getRelative("dir/b"));

    assertThrows(
        InterruptedException.class,
        () ->
            workerExecRoot.createFileSystem(
                interrupted.getWorkerFiles(),
                interrupted.getSandboxInputs(),
                interrupted.getSandboxOutputs(),
                new SynchronousTreeDeleter() {
                  @Override
                  public void deleteTree(Path path) {
                    Thread.currentThread().interrupt();
                  }
                }));
    createFileSystem(workerExecRoot, last);

    assertThat(sub.getRelative("in").readSymbolicLink())
        .isEqualTo(execRoot.getRelative("a").asFragment());
  }

  @Test
  public void keepsEmptyInputsThatAreNewInALaterRequest() throws Exception {
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("pkg/in", "pkg/in", "input");
    SandboxHelper later =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("pkg/in", "pkg/in")
            .addInputFile("pkg/__init__.py", null);
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, first);
    createFileSystem(workerExecRoot, later);
    createFileSystem(workerExecRoot, later);
    assertThat(fileSystem.deleted).isEmpty();
    fileSystem.directoriesRead.clear();

    for (int request = 0; request < 4; request++) {
      createFileSystem(workerExecRoot, later);
    }

    assertThat(fileSystem.deleted).isEmpty();
    assertThat(fileSystem.directoriesRead).isEmpty();
  }

  @Test
  public void createsEmptyInputsAgainThatTheWorkerChanged() throws Exception {
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("dir/truncated", "dir/truncated", "input")
            .addInputFile("dir/written", null)
            .addInputFile("dir/readonly", null)
            .addInputFile("dir/executable", null)
            .addInputFile("dir/link", null);
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);
    Path truncated = workDir.getRelative("dir/truncated");
    Path written = workDir.getRelative("dir/written");
    Path readonly = workDir.getRelative("dir/readonly");
    Path executable = workDir.getRelative("dir/executable");
    Path link = workDir.getRelative("dir/link");

    for (int request = 0; request < 3; request++) {
      FileSystemUtils.writeContentAsLatin1(written, "bad");
      readonly.chmod(0444);
      executable.chmod(0755);
      if (request == 1) {
        truncated.delete();
        FileSystemUtils.createEmptyFile(truncated);
        link.delete();
        link.createSymbolicLink(execRoot.getRelative("dir/truncated"));
      }

      createFileSystem(workerExecRoot, sandboxHelper);

      assertThat(truncated.isSymbolicLink()).isTrue();
      if (OS.getCurrent() != OS.WINDOWS) {
        assertThat(executable.isExecutable()).isFalse();
      }
      for (Path empty : ImmutableList.of(written, readonly, link)) {
        assertThat(empty.isSymbolicLink()).isFalse();
        assertThat(empty.getFileSize()).isEqualTo(0);
        assertThat(empty.isWritable()).isTrue();
      }
    }
  }

  @Test
  public void copiesInputAgainAfterItsSourceChanged() throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("lib.h", "lib.h", "old")
            .addAndCreateInputFile("empty.h", "empty.h", "")
            .addAndCreateInputFile("target.h", "target.h", "old")
            .addSymlink("symlink.h", execRoot.getRelative("target.h").getPathString());
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
    fileSystemClock.ticks = true;
    createFileSystem(workerExecRoot, sandboxHelper);

    for (String source : ImmutableList.of("lib.h", "empty.h", "target.h")) {
      FileSystemUtils.writeContentAsLatin1(execRoot.getRelative(source), "new");
    }
    createFileSystem(workerExecRoot, sandboxHelper);

    for (String input : ImmutableList.of("lib.h", "empty.h", "symlink.h")) {
      assertThat(workDir.getRelative(input).isSymbolicLink()).isFalse();
      assertThat(FileSystemUtils.readContent(workDir.getRelative(input), ISO_8859_1))
          .isEqualTo("new");
    }
  }

  @Test
  public void cleansDirectoryWithTwoSpellingsOnCaseInsensitiveFileSystem() throws Exception {
    testCleansDirectoryWithTwoSpellings(/* parentChanges= */ false);
  }

  @Test
  public void cleansDirectoryWithTwoSpellingsWhoseParentChanged() throws Exception {
    testCleansDirectoryWithTwoSpellings(/* parentChanges= */ true);
  }

  private void testCleansDirectoryWithTwoSpellings(boolean parentChanges) throws Exception {
    FileSystem caseInsensitiveFs = new CaseInsensitiveFileSystem(fileSystem);
    Path execRoot = caseInsensitiveFs.getPath(this.execRoot.asFragment());
    Path workDir = caseInsensitiveFs.getPath(this.workDir.asFragment());
    SandboxHelper upperCase =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("Dir/sub/a", "a", "input");
    SandboxHelper lowerCase =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("dir/sub/b", "b", "input");
    SandboxHelper both =
        new SandboxHelper(execRoot, workDir)
            .addInputFile("Dir/sub/a", "a")
            .addInputFile("dir/sub/b", "b");
    fileSystemClock.ticks = true;
    Path sub = workDir.getRelative("Dir/sub");
    Dirent a = new Dirent("a", SYMLINK);
    Dirent b = new Dirent("b", SYMLINK);

    for (var next :
        ImmutableMap.of(both, List.of(a, b), upperCase, List.of(a), lowerCase, List.of(b))
            .entrySet()) {
      workDir.deleteTree();
      WorkerExecRoot workerExecRoot =
          new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), true, inputStore);
      createFileSystem(workerExecRoot, both);
      if (parentChanges) {
        FileSystemUtils.writeContentAsLatin1(workDir.getRelative("undeclared"), "bad");
      }
      createFileSystem(workerExecRoot, next.getKey());
      assertThat(sub.readdir(Symlinks.NOFOLLOW)).containsExactlyElementsIn(next.getValue());

      createFileSystem(workerExecRoot, both);
      FileSystemUtils.writeContentAsLatin1(sub.getRelative("undeclared"), "bad");
      createFileSystem(workerExecRoot, both);
      assertThat(sub.readdir(Symlinks.NOFOLLOW)).containsExactly(a, b);
    }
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
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false, inputStore);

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
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false, inputStore);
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
        new WorkerExecRoot(workDir, execRoot, ImmutableList.of(), false, inputStore);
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
            sandboxHelper.workDir,
            sandboxHelper.execRoot,
            ImmutableList.of(),
            false,
            inputStore);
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
    fileSystem.hardLinksFail = true;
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
  public void copiesInputsOnceForAllWorkers(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    Path otherWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("bin/tool.exe", "bin/tool.exe", "tool")
            .addWorkerFile("bin/tool.exe")
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "library")
            .addAndCreateInputFile("bin/A.jar", "bin/A.jar", "old");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    WorkerExecRoot otherExecRoot = newExecRootForWindows(otherWorkDir, useInMemoryTracking);

    for (String contents : ImmutableList.of("old", "new")) {
      sandboxHelper.createWorkspaceDirFile("bin/A.jar", contents);
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      createFileSystemWithMetadata(otherExecRoot, sandboxHelper);

      for (String file : ImmutableList.of("bin/tool.exe", "sdk/lib.dll", "bin/A.jar")) {
        assertIsHardLink(file, otherWorkDir.getRelative(file));
        Path source = execRoot.getRelative(file);
        assertThat(FileSystemUtils.readContent(workDir.getRelative(file), ISO_8859_1))
            .isEqualTo(FileSystemUtils.readContent(source, ISO_8859_1));
        assertThat(source.stat().getNodeId())
            .isNotEqualTo(workDir.getRelative(file).stat().getNodeId());
      }
    }
    // Two workers with three files, one of which changed. Nothing was copied to a sandbox.
    assertThat(fileSystem.hardLinksCreated).isEqualTo(8);
    assertThat(fileSystem.filesCopied).isEqualTo(0);
  }

  @Test
  public void copiesAnInputThatChangedAfterItsMetadata(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("A.java", "A.java", "old");
    FileArtifactValue metadata =
        FileArtifactValue.createForTesting(execRoot.getRelative("A.java"));
    sandboxHelper.createWorkspaceDirFile("A.java", "new");

    newExecRootForWindows(useInMemoryTracking)
        .createFileSystem(
            sandboxHelper.getWorkerFiles(),
            sandboxHelper.getSandboxInputs().withInputMetadata(unused -> metadata),
            sandboxHelper.getSandboxOutputs(),
            new SynchronousTreeDeleter());

    // The contents must not reach other workers under the old digest.
    assertThat(fileSystem.hardLinksCreated).isEqualTo(0);
    assertThat(FileSystemUtils.readContent(workDir.getRelative("A.java"), ISO_8859_1))
        .isEqualTo("new");
  }

  @Test
  public void deletesCopiesThatNoWorkerUses(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    Path storeDir = execRoot.getParentDirectory().getRelative("inputs");
    SandboxHelper both =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("a", "a", "a")
            .addAndCreateInputFile("b", "b", "b")
            .addOutput("out");
    SandboxHelper onlyA =
        new SandboxHelper(execRoot, workDir).addInputFile("a", "a").addOutput("out");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    WorkerExecRoot otherExecRoot =
        newExecRootForWindows(
            execRoot.getRelative("sandbox2/execroot/__main__"), useInMemoryTracking);
    createFileSystemWithMetadata(workerExecRoot, both);
    createFileSystemWithMetadata(otherExecRoot, both);

    createFileSystemWithMetadata(workerExecRoot, onlyA);
    inputStore.deleteUnusedFiles();
    assertThat(storeDir.getDirectoryEntries()).hasSize(2);

    otherExecRoot.releaseStoredInputs();
    inputStore.deleteUnusedFiles();
    assertThat(storeDir.getDirectoryEntries()).hasSize(1);

    // The remaining file is still good for the worker that uses it.
    createFileSystemWithMetadata(workerExecRoot, onlyA);
    both.createExecRootFile("out", "output");
    workerExecRoot.copyOutputs(execRoot, onlyA.getSandboxOutputs());

    workerExecRoot.releaseStoredInputs();
    inputStore.deleteUnusedFiles();
    assertThat(storeDir.getDirectoryEntries()).isEmpty();
  }

  @Test
  public void keepsCopiesOfAnEarlierServer() throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    // On Windows, it can't be deleted while a process has it open.
    Path leftover = execRoot.getParentDirectory().getRelative("inputs/0");
    leftover.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(leftover, "earlier");
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("a", "a", "a").addOutput("out");

    createFileSystemWithMetadata(
        newExecRootForWindows(/* useInMemoryTracking= */ true), sandboxHelper);

    assertThat(FileSystemUtils.readContentAsLatin1(leftover)).isEqualTo("earlier".toCharArray());
    assertThat(FileSystemUtils.readContentAsLatin1(workDir.getRelative("a")))
        .isEqualTo("a".toCharArray());
  }

  @Test
  public void failsIfARequestModifiesAHardLinkedInput(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "old")
            .addOutput("out");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    // The second request keeps the hard link of the first one.
    for (int request = 0; request < 2; request++) {
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      sandboxHelper.createExecRootFile("out", "output");
      workerExecRoot.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs());
      execRoot.getRelative("out").delete();
    }
    assertThat(fileSystem.hardLinksCreated).isEqualTo(1);
    createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
    sandboxHelper.createExecRootFile("out", "output");
    clock.advanceMillis(1);
    editReadOnlyFile(workDir.getRelative("sdk/lib.dll"), "new");

    IOException e =
        assertThrows(
            IOException.class,
            () -> workerExecRoot.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs()));

    assertThat(e)
        .hasMessageThat()
        .isEqualTo("input dependency sdk/lib.dll was modified during execution.");
    assertThat(execRoot.getRelative("out").exists()).isFalse();
  }

  @Test
  public void acceptsARebuildOfAFileWithTheContentsOfAnInput(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    // With path mapping, inputs of different configurations have the same path in the sandbox.
    SandboxHelper first =
        new SandboxHelper(execRoot, workDir).addAndCreateInputFile("cfg/x", "a/x", "same");
    SandboxHelper second =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("cfg/x", "b/x", "same")
            .addOutput("out");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);
    createFileSystemWithMetadata(workerExecRoot, first);
    createFileSystemWithMetadata(workerExecRoot, second);

    clock.advanceMillis(1);
    execRoot.getRelative("a/x").delete();
    first.createWorkspaceDirFile("a/x", "rebuilt");
    second.createExecRootFile("out", "output");
    workerExecRoot.copyOutputs(execRoot, second.getSandboxOutputs());

    assertThat(FileSystemUtils.readContent(execRoot.getRelative("out"), ISO_8859_1))
        .isEqualTo("output");
  }

  @Test
  public void editOfAnInputReachesNoLaterRequest(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    Path otherWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "old");
    Path source = execRoot.getRelative("sdk/lib.dll");
    FileArtifactValue metadata = FileArtifactValue.createForTesting(source);
    SandboxInputs inputs = sandboxHelper.getSandboxInputs().withInputMetadata(unused -> metadata);
    ImmutableMap<Path, WorkerExecRoot> workers =
        ImmutableMap.of(
            workDir, newExecRootForWindows(useInMemoryTracking),
            otherWorkDir, newExecRootForWindows(otherWorkDir, useInMemoryTracking));

    for (int request = 0; request < 2; request++) {
      for (Map.Entry<Path, WorkerExecRoot> worker : workers.entrySet()) {
        worker
            .getValue()
            .createFileSystem(
                sandboxHelper.getWorkerFiles(),
                inputs,
                sandboxHelper.getSandboxOutputs(),
                new SynchronousTreeDeleter());
        assertThat(
                FileSystemUtils.readContent(
                    worker.getKey().getRelative("sdk/lib.dll"), ISO_8859_1))
            .isEqualTo("old");
      }
      clock.advanceMillis(1);
      editReadOnlyFile(workDir.getRelative("sdk/lib.dll"), "new");

      // The other request can have read the new contents.
      for (WorkerExecRoot worker : workers.values()) {
        assertThrows(
            IOException.class,
            () -> worker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs()));
      }
      assertThat(FileSystemUtils.readContent(source, ISO_8859_1)).isEqualTo("old");
    }
  }

  @Test
  public void editWithTheSameSizeAndModificationTimeReachesNoLaterRequest(
      @TestParameter boolean useInMemoryTracking,
      @TestParameter boolean hardLinksFail,
      @TestParameter boolean isWorkerFile,
      @TestParameter boolean inTheSameClockTick)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    fileSystem.hardLinksFail = hardLinksFail;
    Path otherWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "old");
    if (isWorkerFile) {
      sandboxHelper.addWorkerFile("sdk/lib.dll");
    }
    ImmutableMap<Path, WorkerExecRoot> workers =
        ImmutableMap.of(
            workDir, newExecRootForWindows(useInMemoryTracking),
            otherWorkDir, newExecRootForWindows(otherWorkDir, useInMemoryTracking));
    Path staged = workDir.getRelative("sdk/lib.dll");
    DigestUtils.configureCache(/* maximumSize= */ 100);
    try {
      // The second request already checks the files of the first one.
      for (int request = 0; request < 2; request++) {
        for (WorkerExecRoot worker : workers.values()) {
          createFileSystemWithMetadata(worker, sandboxHelper);
        }
      }
      long modificationTime = staged.getLastModifiedTimeNanos();
      if (!inTheSameClockTick) {
        clock.advanceMillis(1);
        for (WorkerExecRoot worker : workers.values()) {
          createFileSystemWithMetadata(worker, sandboxHelper);
        }
        clock.advanceMillis(1);
      }
      editReadOnlyFile(staged, "bad");
      staged.setLastModifiedTimeNanos(modificationTime);

      if (!hardLinksFail) {
        for (WorkerExecRoot worker : workers.values()) {
          assertThrows(
              IOException.class,
              () -> worker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs()));
        }
      }
      for (Map.Entry<Path, WorkerExecRoot> worker : workers.entrySet()) {
        createFileSystemWithMetadata(worker.getValue(), sandboxHelper);
        assertThat(
                FileSystemUtils.readContent(
                    worker.getKey().getRelative("sdk/lib.dll"), ISO_8859_1))
            .isEqualTo("old");
      }
    } finally {
      DigestUtils.configureCache(/* maximumSize= */ 0);
    }
  }

  @Test
  public void copiesOutputsThatAreHardLinksToInputs(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("moved", "moved", "moved")
            .addAndCreateInputFile("linked", "linked", "linked")
            .addAndCreateInputFile("linked_in_tree", "linked_in_tree", "linked in tree")
            .addOutput("out/moved")
            .addOutput("out/linked")
            .addOutput("out/other")
            .addOutputDir("out/tree");
    WorkerExecRoot workerExecRoot = newExecRootForWindows(useInMemoryTracking);

    for (int request = 0; request < 2; request++) {
      createFileSystemWithMetadata(workerExecRoot, sandboxHelper);
      workDir.getRelative("moved").renameTo(workDir.getRelative("out/moved"));
      workDir.getRelative("linked").createHardLink(workDir.getRelative("out/linked"));
      workDir.getRelative("out/tree/dir").createDirectoryAndParents();
      workDir
          .getRelative("linked_in_tree")
          .createHardLink(workDir.getRelative("out/tree/dir/linked"));
      clock.advanceMillis(1);
      sandboxHelper.createExecRootFile("out/other", "other");
      long otherNodeId = workDir.getRelative("out/other").stat().getNodeId();
      long movedNodeId = workDir.getRelative("out/moved").stat().getNodeId();

      workerExecRoot.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs());

      ImmutableMap<String, String> outputsByInput =
          ImmutableMap.of(
              "moved", "out/moved",
              "linked", "out/linked",
              "linked_in_tree", "out/tree/dir/linked");
      outputsByInput.forEach(
          (inputName, outputName) -> {
            Path input = execRoot.getRelative(inputName);
            Path output = execRoot.getRelative(outputName);
            try {
              assertThat(FileSystemUtils.readContent(output, ISO_8859_1))
                  .isEqualTo(FileSystemUtils.readContent(input, ISO_8859_1));
              // Like Bazel does for all outputs.
              output.chmod(0555);
              assertThat(input.isWritable()).isTrue();
              Path staged = workDir.getRelative(inputName);
              if (staged.exists()) {
                assertThat(output.stat().getNodeId()).isNotEqualTo(staged.stat().getNodeId());
              }
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
      assertThat(execRoot.getRelative("out/moved").stat().getNodeId()).isNotEqualTo(movedNodeId);
      // Other outputs are still moved.
      assertThat(execRoot.getRelative("out/other").stat().getNodeId()).isEqualTo(otherNodeId);
    }
  }

  @Test
  public void readsHardLinkedInputsOnceForAllWorkers(@TestParameter boolean useInMemoryTracking)
      throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "library");
    SandboxHelper withoutInput = new SandboxHelper(execRoot, workDir).addOutput("out/x");
    Path staged = workDir.getRelative("sdk/lib.dll");
    Path otherWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");
    Path otherStaged = otherWorkDir.getRelative("sdk/lib.dll");
    WorkerExecRoot worker = newExecRootForWindows(useInMemoryTracking);
    WorkerExecRoot otherWorker = newExecRootForWindows(otherWorkDir, useInMemoryTracking);

    clock.advanceMillis(1);
    runRequests(worker, sandboxHelper);
    assertThat(readsOfCopies("sdk/lib.dll")).isEqualTo(1);
    // The worker has this file open, so it can't be deleted on Windows.
    fileSystem.openFiles.add(staged.asFragment());

    for (int link = 0; link < 3; link++) {
      clock.advanceMillis(1);
      createFileSystemWithMetadata(otherWorker, sandboxHelper);
      assertIsHardLink("sdk/lib.dll", otherStaged);
      clock.advanceMillis(1);
      runRequests(worker, sandboxHelper);
      runRequests(otherWorker, sandboxHelper);
      createFileSystemWithMetadata(otherWorker, withoutInput);
      assertThat(otherStaged.exists()).isFalse();
      clock.advanceMillis(1);
      runRequests(worker, sandboxHelper);
      assertThat(readsOfCopies("sdk/lib.dll")).isEqualTo(1);
    }

    // The files of a worker that has ended aren't deleted by the store.
    createFileSystemWithMetadata(otherWorker, sandboxHelper);
    clock.advanceMillis(1);
    otherWorkDir.deleteTree();
    otherWorker.releaseStoredInputs();
    clock.advanceMillis(1);
    runRequests(worker, sandboxHelper);
    assertThat(readsOfCopies("sdk/lib.dll")).isEqualTo(2);
  }

  private void runRequests(WorkerExecRoot worker, SandboxHelper sandboxHelper) throws Exception {
    for (int request = 0; request < 2; request++) {
      createFileSystemWithMetadata(worker, sandboxHelper);
      worker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs());
    }
  }

  private long readsOfCopies(String input) {
    PathFragment source = execRoot.getRelative(input).asFragment();
    return fileSystem.digestedFiles.stream().filter(file -> !file.equals(source)).count();
  }

  @Test
  public void exclusivelyOpenHardLinkedInputFailsNoRequest(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    SandboxHelper sandboxHelper =
        new SandboxHelper(execRoot, workDir)
            .addAndCreateInputFile("sdk/lib.dll", "sdk/lib.dll", "old");
    Path staged = workDir.getRelative("sdk/lib.dll");
    Path otherWorkDir = execRoot.getRelative("sandbox2/execroot/__main__");
    Path otherStaged = otherWorkDir.getRelative("sdk/lib.dll");
    WorkerExecRoot worker = newExecRootForWindows(useInMemoryTracking);
    WorkerExecRoot otherWorker = newExecRootForWindows(otherWorkDir, useInMemoryTracking);

    clock.advanceMillis(1);
    createFileSystemWithMetadata(worker, sandboxHelper);
    long nodeId = staged.stat().getNodeId();
    long modificationTime = staged.getLastModifiedTimeNanos();
    clock.advanceMillis(1);
    // This changes the change time, so the file would have to be read again.
    staged.setLastModifiedTimeNanos(modificationTime);
    fileSystem.exclusivelyOpen.add(nodeId);
    worker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs());

    createFileSystemWithMetadata(worker, sandboxHelper);
    assertThat(staged.stat().getNodeId()).isEqualTo(nodeId);

    clock.advanceMillis(1);
    editReadOnlyFile(staged, "bad");
    staged.setLastModifiedTimeNanos(modificationTime);
    createFileSystemWithMetadata(otherWorker, sandboxHelper);
    assertThat(FileSystemUtils.readContent(otherStaged, ISO_8859_1)).isEqualTo("old");
    otherWorker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs());

    fileSystem.exclusivelyOpen.clear();
    assertThrows(
        IOException.class,
        () -> worker.copyOutputs(execRoot, sandboxHelper.getSandboxOutputs()));
    createFileSystemWithMetadata(worker, sandboxHelper);
    assertThat(FileSystemUtils.readContent(staged, ISO_8859_1)).isEqualTo("old");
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

  @Test
  public void keepsUnchangedCopiesOfInputsWithKnownDigest(
      @TestParameter boolean useInMemoryTracking) throws Exception {
    fileSystem.copiesInsteadOfSymlinks = true;
    fileSystem.hardLinksFail = true;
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
    fileSystem.hardLinksFail = true;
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

      // The source of the changed file is read once for each of its versions.
      assertThat(
              fileSystem.digestedFiles.stream()
                  .filter(file -> file.startsWith(workDir.asFragment())))
          .containsNoDuplicates();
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
        new WorkerExecRoot(
            workDir, execRoot, ImmutableList.of(), useInMemoryTracking, inputStore);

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
    fileSystem.hardLinksFail = true;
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
  private static void createFileSystemWithMetadata(
      WorkerExecRoot workerExecRoot, SandboxHelper sandboxHelper) throws Exception {
    SandboxInputs inputs = sandboxHelper.getSandboxInputs();
    workerExecRoot.createFileSystem(
        sandboxHelper.getWorkerFiles(),
        inputs.withInputMetadata(
            input ->
                inputs.getFiles().containsKey(input)
                    ? FileArtifactValue.createForTesting(inputs.getFiles().get(input))
                    : null),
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

  /** Like a tool that clears the read-only attribute to edit a file in place. */
  private static void editReadOnlyFile(Path file, String contents) throws IOException {
    file.setWritable(true);
    FileSystemUtils.writeContentAsLatin1(file, contents);
  }

  private WorkerExecRoot newExecRootForWindows(boolean useInMemoryTracking) {
    return newExecRootForWindows(workDir, useInMemoryTracking);
  }

  private WorkerExecRoot newExecRootForWindows(Path workDir, boolean useInMemoryTracking) {
    return new WorkerExecRoot(
        workDir,
        execRoot,
        ImmutableList.of(),
        useInMemoryTracking,
        inputStore,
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

  /** Advances whenever it is read if {@code ticks}, so that no two changes have the same time. */
  private static final class TickingClock implements Clock {
    private final ManualClock clock;
    private boolean ticks = false;

    TickingClock(ManualClock clock) {
      this.clock = clock;
    }

    @Override
    public long currentTimeMillis() {
      return clock.advanceMillis(ticks ? 1 : 0);
    }

    @Override
    public long nanoTime() {
      return clock.nanoTime();
    }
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
    private final TickingClock clock;
    private int hardLinksCreated = 0;
    private int filesCopied = 0;
    private boolean hardLinksFail = false;
    // As without --windows_enable_symlinks.
    private boolean copiesInsteadOfSymlinks = false;
    private final Set<PathFragment> openFiles = new HashSet<>();
    // The node IDs of files that Windows doesn't let anyone else open or delete, through any link.
    private final Set<Long> exclusivelyOpen = new HashSet<>();
    private final List<PathFragment> digestedFiles = new ArrayList<>();
    // New contents that a file gets right after it was read for its digest.
    private final Map<PathFragment, String> writesAfterDigest = new HashMap<>();

    // Files to write right after a symlink was created, like a running worker could.
    private final Map<PathFragment, Path> writesAfterSymlink = new HashMap<>();
    private long clockStepBeforeWrite = 0;
    private final List<PathFragment> directoriesRead = new ArrayList<>();
    private final List<PathFragment> symlinksRead = new ArrayList<>();
    private final List<PathFragment> deleted = new ArrayList<>();

    WindowsLikeFileSystem(TickingClock clock) {
      super(clock, DigestHashFunction.SHA256);
      this.clock = clock;
    }

    @Override
    public PathFragment readSymbolicLink(PathFragment path) throws IOException {
      symlinksRead.add(path);
      return super.readSymbolicLink(path);
    }

    @Override
    public Collection<Dirent> readdir(PathFragment path, boolean followSymlinks)
        throws IOException {
      directoriesRead.add(path);
      return super.readdir(path, followSymlinks);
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
      boolean wasDeleted = super.delete(path);
      if (wasDeleted) {
        deleted.add(path);
      }
      return wasDeleted;
    }

    @Override
    public void createFSDependentHardLink(PathFragment linkPath, PathFragment originalPath)
        throws IOException {
      if (hardLinksFail) {
        throw new IOException(linkPath + " (Too many links)");
      }
      super.createFSDependentHardLink(linkPath, originalPath);
      // A new link changes the change time of the file, but not its modification time.
      Path link = getPath(linkPath);
      link.setLastModifiedTimeNanos(link.getLastModifiedTimeNanos());
      hardLinksCreated++;
    }

    @Override
    public void createSymbolicLink(
        PathFragment linkPath, PathFragment targetFragment, SymlinkTargetType type)
        throws IOException {
      if (!copiesInsteadOfSymlinks) {
        super.createSymbolicLink(linkPath, targetFragment, type);
        Path newFile = writesAfterSymlink.remove(linkPath);
        if (newFile != null) {
          clock.clock.advanceMillis(clockStepBeforeWrite);
          FileSystemUtils.writeContentAsLatin1(newFile, "late");
        }
        return;
      }
      Path target = getPath(targetFragment);
      if (target.isDirectory()) {
        // A junction, which Windows always has.
        super.createSymbolicLink(linkPath, targetFragment, type);
        return;
      }
      FileSystemUtils.copyFile(target, getPath(linkPath));
      filesCopied++;
    }
  }
}
