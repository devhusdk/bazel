// Copyright 2026 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.sandbox;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Contents;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Reused;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * A {@link HardlinkedSandboxedSpawn} that takes its tree from a {@link HardlinkSandboxStash}, and
 * gives it back instead of deleting it.
 */
final class StashingHardlinkedSandboxedSpawn extends HardlinkedSandboxedSpawn {

  @Nullable private final HardlinkSandboxStash stash;
  private final HardlinkSources linkSources;

  /**
   * The directory that is stashed: the parent of the execroot, since external repositories can be
   * siblings of the main one. All paths below are relative to it.
   */
  private final Path root;

  private final PathFragment workspace;

  /** The inputs, with their digests if known. */
  private final Map<PathFragment, byte[]> wantedFiles = new HashMap<>();
  private final Set<PathFragment> wantedDirectories = new HashSet<>();
  private final Set<PathFragment> linkedFiles = new HashSet<>();
  private Reused reused = new Reused(new HashSet<>(), new HashMap<>(), new HashSet<>());

  /** Set once the tree is complete and can be stashed after the spawn. */
  @Nullable private Contents contents;

  StashingHardlinkedSandboxedSpawn(
      Path sandboxPath,
      Path sandboxExecRoot,
      ImmutableList<String> arguments,
      ImmutableMap<String, String> environment,
      SandboxInputs inputs,
      SandboxOutputs outputs,
      Set<Path> writableDirs,
      TreeDeleter treeDeleter,
      boolean sandboxDebug,
      String mnemonic,
      @Nullable HardlinkSandboxStash stash,
      HardlinkSources linkSources) {
    super(
        sandboxPath,
        sandboxExecRoot,
        arguments,
        environment,
        inputs,
        outputs,
        writableDirs,
        treeDeleter,
        /* sandboxDebugPath= */ null,
        /* statisticsPath= */ null,
        sandboxDebug,
        /* interactiveDebugArguments= */ null,
        mnemonic);
    this.stash = stash;
    this.linkSources = linkSources;
    this.root = sandboxExecRoot.getParentDirectory();
    this.workspace = sandboxExecRoot.relativeTo(root);
  }

  @Override
  public boolean useSubprocessTimeout() {
    return true;
  }

  @Override
  protected void filterInputsAndDirsToCreate(
      Set<PathFragment> inputsToCreate, Set<PathFragment> dirsToCreate)
      throws IOException, InterruptedException {
    if (stash == null) {
      return;
    }
    for (PathFragment input : inputsToCreate) {
      wantedFiles.put(workspace.getRelative(input), digest(input));
    }
    addWithParents(workspace);
    for (PathFragment directory : dirsToCreate) {
      addWithParents(workspace.getRelative(directory));
    }

    sandboxExecRoot.delete();
    root.delete();
    Reused taken = stash.take(getMnemonic(), root, wantedFiles, wantedDirectories);
    if (taken != null) {
      reused = taken;
      inputsToCreate.removeIf(input -> reused.files().contains(workspace.getRelative(input)));
      dirsToCreate.removeIf(
          directory -> reused.directories().containsKey(workspace.getRelative(directory)));
    }
    // Not part of a reused tree if the previous spawn deleted it.
    sandboxExecRoot.createDirectoryAndParents();
  }

  private void addWithParents(PathFragment directory) {
    while (directory != null && wantedDirectories.add(directory)) {
      directory = directory.getParentDirectory();
    }
  }

  @Override
  protected void copyFile(Path source, Path target) throws IOException, InterruptedException {
    if (hardLinkRecursive(source, target)) {
      linkedFiles.add(target.relativeTo(root));
    }
  }

  @Override
  protected boolean linkFailed(Path source, Path target)
      throws IOException, InterruptedException {
    PathFragment file = target.relativeTo(root);
    byte[] digest;
    if (stash != null) {
      digest = wantedFiles.get(file);
    } else {
      // Without a stash the digests aren't needed for anything else, so they are only looked up
      // for the few inputs that can't be linked.
      digest =
          digest(
              file.startsWith(workspace)
                  ? file.relativeTo(workspace)
                  : PathFragment.create("..").getRelative(file));
    }
    return linkSources.linkOrCopy(source, digest, target);
  }

  /**
   * Returns the digest of the input at {@code input} below the execroot, or null if it isn't known,
   * such as for a file inside an input directory.
   */
  @Nullable
  private byte[] digest(PathFragment input) throws IOException {
    return inputs.getFiles().get(input) != null ? inputs.getInputDigest(input) : null;
  }

  @Override
  public void createFileSystem() throws IOException, InterruptedException {
    super.createFileSystem();
    if (stash != null) {
      try (SilentCloseable c = Profiler.instance().profile("sandbox.recordContents")) {
        contents = recordContents();
      }
    }
  }

  @Nullable
  private Contents recordContents() throws IOException, InterruptedException {
    Map<PathFragment, byte[]> files = new HashMap<>(wantedFiles);
    files.replaceAll(
        (file, digest) ->
            linkedFiles.contains(file) || reused.files().contains(file) ? digest : null);

    // The root changes when it is moved.
    Set<PathFragment> changed = new HashSet<>(reused.changedDirectories());
    changed.add(PathFragment.EMPTY_FRAGMENT);
    for (PathFragment file : wantedFiles.keySet()) {
      if (!reused.files().contains(file)) {
        changed.add(file.getParentDirectory());
      }
    }
    for (PathFragment directory : wantedDirectories) {
      if (!reused.directories().containsKey(directory)) {
        changed.add(directory);
        if (directory.getParentDirectory() != null) {
          changed.add(directory.getParentDirectory());
        }
      }
    }

    // Sorted, so that parents come before their children.
    Map<PathFragment, Long> directories = new TreeMap<>(PathFragment.HIERARCHICAL_COMPARATOR);
    for (PathFragment directory : wantedDirectories) {
      directories.put(
          directory,
          changed.contains(directory)
              ? (Long) changeTime(root.getRelative(directory))
              : reused.directories().get(directory));
    }
    return waitForLaterChangeTime(Collections.max(directories.values()))
        ? new Contents(files, directories)
        : null;
  }

  /**
   * Waits until the file system gives changes a later time than {@code time}. Otherwise, a change
   * that the spawn makes right after it starts could leave the change time of a directory as it is.
   *
   * @return false if that takes longer than any clock tick, such as after the clock was set back
   */
  private boolean waitForLaterChangeTime(long time) throws IOException, InterruptedException {
    Path probe = sandboxPath.getChild("probe");
    for (int i = 0; i < 100; i++) {
      FileSystemUtils.createEmptyFile(probe);
      if (changeTime(probe) > time) {
        return true;
      }
      probe.delete();
      Thread.sleep(1);
    }
    return false;
  }

  private static long changeTime(Path path) throws IOException {
    return path.stat(Symlinks.NOFOLLOW).getLastChangeTime();
  }

  @Override
  public void delete() {
    if (contents == null || linkedFiles.isEmpty() && reused.files().isEmpty()) {
      super.delete();
      return;
    }
    try {
      treeDeleter.deleteTree(sandboxPath.getChild("tmp"));
    } catch (IOException e) {
      // A process that outlived the spawn still has a file open there. It may use the tree too.
      super.delete();
      return;
    }
    stash.add(getMnemonic(), root, contents);
  }
}
