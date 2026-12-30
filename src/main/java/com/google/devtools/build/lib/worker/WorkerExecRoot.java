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

import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.flogger.GoogleLogger;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.sandbox.SandboxHelpers;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.EditTimestamp;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxContents;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.worker.WorkerInputStore.FileVersion;
import com.google.devtools.build.lib.worker.WorkerInputStore.StoredFile;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/** Creates and manages the contents of a working directory of a persistent worker. */
final class WorkerExecRoot {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  /** The file of a JDK that its JVM loads the JDK's classes from. */
  private static final PathFragment JVM_MODULES = PathFragment.create("lib/modules");

  /**
   * Whether the files that a worker process runs from are staged in the way that Windows needs.
   *
   * <p>Windows doesn't delete the link through which a process has a file open, though it deletes
   * other hard links to that file. A staged regular file with the right contents therefore stays in
   * place for the next request. Without {@code --windows_enable_symlinks}, that is every file,
   * since symlinks are emulated with copies.
   *
   * <p>The {@link #JVM_MODULES} are hard linked. On Windows Server 2025, {@code stat()} of the C
   * runtime returns a size of 0 for a symlink to that file, and the JVM doesn't start ("Unable to
   * load ...lib/modules"). All other files stay symlinks: a new hard link changes the source file's
   * change time, so the next build has to check that file's contents again.
   */
  private static final boolean STAGE_FOR_WINDOWS = OS.getCurrent() == OS.WINDOWS;

  private final Path workDir;
  private final Path execRoot;
  private final List<PathFragment> extraDirs;
  private final WorkerInputStore inputStore;

  /** The files in {@link #workDir} that are hard links into {@link #inputStore}. */
  private final Map<PathFragment, StoredFile> storedInputs = new ConcurrentHashMap<>();

  private final boolean useInMemoryTracking;
  private final boolean stageForWindows;
  private boolean stagedByThisWorker = false;
  @Nullable private SandboxContents sandboxContents;
  private boolean lastRequestPrepared = false;

  /**
   * Creates a new WorkerExecRoot.
   *
   * @param workDir The directory (workspace dir) that the worker will be executing in.
   * @param execRoot The exec root that the inputs are symlinks to.
   * @param extraDirs Directories that must survive sandbox cleanup, e.g. for things that are
   *     bind-mounted.
   * @param inputStore Where the inputs are hard linked from if the file system would copy them
   *     instead of creating symlinks.
   */
  public WorkerExecRoot(
      Path workDir,
      Path execRoot,
      List<PathFragment> extraDirs,
      boolean useInMemoryTracking,
      WorkerInputStore inputStore) {
    this(workDir, execRoot, extraDirs, useInMemoryTracking, inputStore, STAGE_FOR_WINDOWS);
  }

  @VisibleForTesting
  WorkerExecRoot(
      Path workDir,
      Path execRoot,
      List<PathFragment> extraDirs,
      boolean useInMemoryTracking,
      WorkerInputStore inputStore,
      boolean stageForWindows) {
    this.workDir = workDir;
    this.execRoot = execRoot;
    this.extraDirs = extraDirs;
    this.useInMemoryTracking = useInMemoryTracking;
    this.inputStore = inputStore;
    this.stageForWindows = stageForWindows;
  }

  public void createFileSystem(
      Set<PathFragment> workerFiles,
      SandboxInputs inputs,
      SandboxOutputs outputs,
      TreeDeleter treeDeleter)
      throws IOException, InterruptedException {
    workDir.createDirectoryAndParents();

    // First compute all the inputs and directories that we need. This is based only on
    // `workerFiles`, `inputs` and `outputs` and won't do any I/O.
    Set<PathFragment> inputsToCreate = new LinkedHashSet<>();
    LinkedHashSet<PathFragment> dirsToCreate = new LinkedHashSet<>(extraDirs);
    SandboxHelpers.populateInputsAndDirsToCreate(
        ImmutableSet.of(),
        inputsToCreate,
        dirsToCreate,
        Iterables.concat(workerFiles, inputs.getFiles().keySet(), inputs.getSymlinks().keySet()),
        outputs);

    ImmutableSet<PathFragment> jvmModules =
        stageForWindows ? getJvmModules(workerFiles) : ImmutableSet.of();
    EditTimestamp editTimestamp = newEditTimestamp();
    SandboxHelpers.StagedFileChecker stagedFileChecker =
        path -> {
          PathFragment file = path.relativeTo(workDir);
          StoredFile storedInput = storedInputs.get(file);
          if (storedInput != null) {
            // DigestUtils would read the file again for each worker that has a link to it.
            return storedInput.hasContents(inputs.getInputMetadata(file))
                && storedInput.isUnmodifiedLink(path, editTimestamp);
          }
          // A file of another worker can be an old version with the same size and modification
          // time. WorkerFactory gives each worker a new directory, so there should be none.
          boolean isOwnWorkerFile = stagedByThisWorker && workerFiles.contains(file);
          Path target = inputs.getFiles().get(file);
          if (isOwnWorkerFile
              && jvmModules.contains(file)
              && hasSameSizeAndModificationTime(path, target)) {
            return true;
          }
          try {
            return SandboxHelpers.isUnchangedCopy(path, file, inputs, editTimestamp);
          } catch (IOException e) {
            // A worker that has its own file open exclusively would do so again after a restart.
            if (isOwnWorkerFile && hasSameSizeAndModificationTime(path, target)) {
              return true;
            }
            throw e;
          }
        };

    try {
      deleteOldStoredInputs(inputs, editTimestamp);

      // If we have information about the previous contents of the sandbox, update it to reflect
      // filesystem changes that have happened in the interim, to speed up the cleanup process
      // below.
      // TODO(tjgq): Consider doing this asynchronously in between worker invocations.
      if (sandboxContents != null) {
        if (!lastRequestPrepared) {
          // It may have recorded a directory's change time without cleaning everything below it.
          sandboxContents.takeChangeTimes(null);
        }
        lastRequestPrepared = false;
        // Taken before the first read, so that a late write of the worker is found at the next
        // request if it is missed now.
        long timestamp = takeTimestamp();
        Set<PathFragment> neededDirs = new HashSet<>();
        for (PathFragment dir : dirsToCreate) {
          for (var parent = dir; parent != null && neededDirs.add(parent); ) {
            parent = parent.getParentDirectory();
          }
        }
        SandboxHelpers.updateContentMap(
            workDir.getParentDirectory(),
            execRoot,
            timestamp,
            sandboxContents,
            stagedFileChecker,
            /* isNeededDir= */ dir ->
                dir.startsWith(workDir) && neededDirs.contains(dir.relativeTo(workDir)));
      }

      // Then do a full traversal of the parent directory of `workDir`. This will use what we
      // computed above, delete anything unnecessary and update `inputsToCreate`/`dirsToCreate` if
      // something is can be left without changes (e.g., a symlink that already points to the right
      // destination). The traversal starts at the parent directory because that is where the
      // sandbox contents map is rooted; `workDir` is its only entry.
      SandboxHelpers.cleanExisting(
          workDir.getParentDirectory(),
          inputs,
          inputsToCreate,
          dirsToCreate,
          workDir,
          treeDeleter,
          execRoot,
          sandboxContents,
          stagedFileChecker);
    } catch (InterruptedIOException e) {
      throw e;
    } catch (IOException e) {
      throw new StaleSandboxException(e);
    }

    // Finally, create anything that is still missing. This is non-strict only for historical
    // reasons, we haven't seen what would break if we make it strict.
    SandboxHelpers.createDirectories(dirsToCreate, workDir, /* strict= */ false);
    storedInputs
        .entrySet()
        .removeIf(
            storedInput -> {
              PathFragment input = storedInput.getKey();
              if (inputs.getFiles().containsKey(input) && !inputsToCreate.contains(input)) {
                return false;
              }
              inputStore.release(storedInput.getValue());
              return true;
            });
    if (!workDir.getFileSystem().supportsSymbolicLinksNatively(workDir.asFragment())) {
      linkStoredInputs(inputsToCreate, inputs, editTimestamp);
    }
    createInputs(inputsToCreate, inputs, workDir, /* filesToHardLink= */ jvmModules);
    stagedByThisWorker = true;

    // Track the sandbox contents in memory. This makes the cleanup faster in subsequent runs.
    if (useInMemoryTracking) {
      SandboxContents contents =
          SandboxHelpers.createContentMap(workDir, execRoot, inputs, outputs);
      if (sandboxContents == null) {
        // The worker process hasn't been started yet.
        SandboxHelpers.recordChangeTimes(workDir.getParentDirectory(), contents, takeTimestamp());
      } else {
        contents.takeChangeTimes(sandboxContents);
      }
      sandboxContents = contents;
      lastRequestPrepared = true;
    }
  }

  private long takeTimestamp() throws IOException {
    return SandboxHelpers.takeContentMapTimestamp(
        workDir.getParentDirectory().getParentDirectory());
  }

  private EditTimestamp newEditTimestamp() {
    return new EditTimestamp(workDir.getParentDirectory().getParentDirectory());
  }

  /** Deletes the links that aren't needed anymore, as far as {@link #inputStore} can do that. */
  private void deleteOldStoredInputs(SandboxInputs inputs, EditTimestamp timestamp)
      throws IOException, InterruptedException {
    for (Iterator<Map.Entry<PathFragment, StoredFile>> it = storedInputs.entrySet().iterator();
        it.hasNext(); ) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Map.Entry<PathFragment, StoredFile> storedInput = it.next();
      PathFragment input = storedInput.getKey();
      StoredFile file = storedInput.getValue();
      if (!file.hasContents(inputs.getInputMetadata(input))
          && inputStore.deleteLink(file, workDir.getRelative(input), timestamp)) {
        it.remove();
      }
    }
  }

  /** Creates and removes those of {@code inputsToCreate} that {@link #inputStore} can link. */
  private void linkStoredInputs(
      Set<PathFragment> inputsToCreate, SandboxInputs inputs, EditTimestamp timestamp)
      throws IOException, InterruptedException {
    for (Iterator<PathFragment> it = inputsToCreate.iterator(); it.hasNext(); ) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      PathFragment input = it.next();
      Path source = inputs.getFiles().get(input);
      if (source == null) {
        continue;
      }
      StoredFile storedInput =
          inputStore.createLink(
              workDir.getRelative(input), source, inputs.getInputMetadata(input), timestamp);
      if (storedInput != null) {
        storedInputs.put(input, storedInput);
        it.remove();
      }
    }
  }

  /** Must be called after {@link #workDir} was deleted. */
  void releaseStoredInputs() {
    storedInputs.values().forEach(inputStore::release);
    storedInputs.clear();
  }

  /** Creates {@code filesToCreate}, which must all be worker files, in {@code dir}. */
  static void createWorkerFiles(Set<PathFragment> filesToCreate, SandboxInputs inputs, Path dir)
      throws IOException, InterruptedException {
    createInputs(
        filesToCreate,
        inputs,
        dir,
        STAGE_FOR_WINDOWS ? getJvmModules(filesToCreate) : ImmutableSet.of());
  }

  private static ImmutableSet<PathFragment> getJvmModules(Set<PathFragment> workerFiles) {
    return workerFiles.stream()
        .filter(file -> file.endsWith(JVM_MODULES))
        .collect(toImmutableSet());
  }

  /** Creates {@code inputsToCreate} in {@code dir}, all as symlinks. */
  static void createInputs(Iterable<PathFragment> inputsToCreate, SandboxInputs inputs, Path dir)
      throws IOException, InterruptedException {
    createInputs(inputsToCreate, inputs, dir, /* filesToHardLink= */ ImmutableSet.of());
  }

  private static void createInputs(
      Iterable<PathFragment> inputsToCreate,
      SandboxInputs inputs,
      Path dir,
      Set<PathFragment> filesToHardLink)
      throws IOException, InterruptedException {
    for (PathFragment fragment : inputsToCreate) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path key = dir.getRelative(fragment);
      if (inputs.getFiles().containsKey(fragment)) {
        Path fileDest = inputs.getFiles().get(fragment);
        if (fileDest == null) {
          FileSystemUtils.createEmptyFile(key);
        } else if (filesToHardLink.contains(fragment)) {
          createHardLink(key, fileDest);
        } else {
          key.createSymbolicLink(fileDest);
        }
      } else if (inputs.getSymlinks().containsKey(fragment)) {
        PathFragment symlinkDest = inputs.getSymlinks().get(fragment);
        if (symlinkDest != null) {
          key.createSymbolicLink(symlinkDest);
        }
      }
    }
  }

  /** Creates {@code link} as a hard link to {@code target} if that is an existing file. */
  private static void createHardLink(Path link, Path target) throws IOException {
    FileStatus stat = target.statIfFound();
    if (stat == null || !stat.isFile()) {
      link.createSymbolicLink(target);
      return;
    }
    // A hard link to a symlink would be another symlink.
    Path source = target.resolveSymbolicLinks();
    IOException failure = null;
    if (source.asFragment().getDriveStr().equals(link.asFragment().getDriveStr())) {
      try {
        source.createHardLink(link);
        return;
      } catch (IOException e) {
        // NTFS allows 1024 links per file, which the workers of all output bases with the same repo
        // contents cache share.
        failure = e;
      }
    }
    logger.atWarning().withCause(failure).log(
        "Copying %s to %s (%d bytes), since it can't be hard linked", source, link, stat.getSize());
    FileSystemUtils.copyFile(source, link);
  }

  /**
   * Returns whether the worker file {@code path}, which this worker staged, looks like {@code
   * target}. All requests to a worker have worker files with the same digests.
   *
   * <p>This is enough for the {@link #JVM_MODULES}, which are large and usually a hard link to
   * {@code target}. If they had to be copied, an edit that keeps both goes unnoticed.
   */
  private static boolean hasSameSizeAndModificationTime(Path path, @Nullable Path target)
      throws IOException {
    FileStatus stat = path.statIfFound(Symlinks.NOFOLLOW);
    FileStatus targetStat = target == null ? null : target.statIfFound();
    return stat != null
        && stat.isFile()
        && targetStat != null
        && targetStat.isFile()
        && stat.getSize() == targetStat.getSize()
        && stat.getLastModifiedTimeNanos() == targetStat.getLastModifiedTimeNanos();
  }

  /**
   * Moves the outputs of the current request to {@code execRoot}.
   *
   * @throws IOException also if an input was modified, which reaches the sandboxes of all workers
   *     that have a link to it. The hermetic Linux sandbox checks this too.
   */
  public void copyOutputs(Path execRoot, SandboxOutputs outputs)
      throws IOException, InterruptedException {
    Set<FileVersion> inputVersions = new HashSet<>();
    EditTimestamp editTimestamp = newEditTimestamp();
    for (Map.Entry<PathFragment, StoredFile> storedInput : storedInputs.entrySet()) {
      if (storedInput.getValue().wasModified(editTimestamp)) {
        throw new IOException(
            "input dependency " + storedInput.getKey() + " was modified during execution.");
      }
      inputVersions.add(storedInput.getValue().version());
    }
    // Windows has no node IDs here, but an output that is a hard link to an input has its size and
    // modification time. Any other output with the same ones is only copied needlessly.
    SandboxHelpers.moveOutputs(
        outputs,
        workDir,
        execRoot,
        inputVersions.isEmpty()
            ? SandboxHelpers.SharedFileChecker.NONE_SHARED
            : stat -> inputVersions.contains(FileVersion.of(stat)));
  }
}
