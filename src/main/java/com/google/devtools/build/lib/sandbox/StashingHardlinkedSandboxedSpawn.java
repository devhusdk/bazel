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
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileArtifactValue.ConstantMetadataValue;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Contents;
import com.google.devtools.build.lib.sandbox.HardlinkSandboxStash.Reused;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * A {@link HardlinkedSandboxedSpawn} that takes its tree from a {@link HardlinkSandboxStash}, and
 * gives it back instead of deleting it.
 */
final class StashingHardlinkedSandboxedSpawn extends HardlinkedSandboxedSpawn {

  @Nullable private final HardlinkSandboxStash stash;

  /**
   * The directory that is stashed: the parent of the execroot, since external repositories can be
   * siblings of the main one. All paths below are relative to it.
   */
  private final Path root;

  private final PathFragment workspace;

  private final Map<PathFragment, byte[]> wantedFiles = new HashMap<>();
  private final Set<PathFragment> wantedDirectories = new HashSet<>();

  /** The inputs that are hard links, whether this or an earlier spawn made them. */
  private final Set<PathFragment> linkedFiles = new HashSet<>();

  /** Set once the tree is complete. */
  @Nullable private Contents contents;

  private boolean copiedOutputs = false;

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
      @Nullable HardlinkSandboxStash stash) {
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
    this.root = sandboxExecRoot.getParentDirectory();
    this.workspace = sandboxExecRoot.relativeTo(root);
  }

  @Override
  public boolean useSubprocessTimeout() {
    return true;
  }

  @Override
  protected void filterInputsAndDirsToCreate(
      Set<PathFragment> inputsToCreate, Set<PathFragment> dirsToCreate) throws IOException {
    if (stash == null) {
      return;
    }
    for (PathFragment input : inputsToCreate) {
      wantedFiles.put(workspace.getRelative(input), getDigest(input));
    }
    addWithParents(workspace);
    for (PathFragment directory : dirsToCreate) {
      addWithParents(workspace.getRelative(directory));
    }

    sandboxExecRoot.delete();
    root.delete();
    Reused reused = stash.take(getMnemonic(), root, wantedFiles, wantedDirectories);
    if (reused != null) {
      linkedFiles.addAll(reused.files());
      inputsToCreate.removeIf(input -> reused.files().contains(workspace.getRelative(input)));
      dirsToCreate.removeIf(
          directory -> reused.directories().contains(workspace.getRelative(directory)));
    }
  }

  /** Returns the digest of an input if a link to a file with that digest can stand in for it. */
  @Nullable
  private byte[] getDigest(PathFragment input) throws IOException {
    if (inputs.getFiles().get(input) == null) {
      return null;
    }
    FileArtifactValue metadata = inputs.getInputMetadata(input);
    // Constant metadata has the same digest whatever the file contains.
    return metadata == null
            || !metadata.getType().isFile()
            || metadata instanceof ConstantMetadataValue
        ? null
        : metadata.getDigest();
  }

  private void addWithParents(PathFragment directory) {
    while (directory != null && wantedDirectories.add(directory)) {
      directory = directory.getParentDirectory();
    }
  }

  @Override
  protected void copyFile(Path source, Path target) throws IOException {
    if (hardLinkRecursive(source, target)) {
      linkedFiles.add(target.relativeTo(root));
    }
  }

  @Override
  public void createFileSystem() throws IOException, InterruptedException {
    super.createFileSystem();
    if (stash == null) {
      return;
    }
    Map<PathFragment, byte[]> files = new HashMap<>(wantedFiles);
    files.replaceAll((file, digest) -> linkedFiles.contains(file) ? digest : null);
    if (files.values().stream().noneMatch(Objects::nonNull)) {
      return;
    }
    contents =
        new Contents(
            files,
            ImmutableList.sortedCopyOf(PathFragment.HIERARCHICAL_COMPARATOR, wantedDirectories),
            SandboxHelpers.takeContentMapTimestamp(sandboxPath));
  }

  @Override
  public void copyOutputs(Path execRoot) throws IOException, InterruptedException {
    super.copyOutputs(execRoot);
    copiedOutputs = true;
  }

  @Override
  public void delete() {
    // A spawn that was interrupted, for example because its remote branch won, may have left
    // processes behind that still use the tree.
    if (contents == null || !copiedOutputs) {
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
