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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.Spawns;
import com.google.devtools.build.lib.actions.cache.VirtualActionInput;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.exec.local.LocalEnvProvider;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import java.util.SortedMap;
import javax.annotation.Nullable;

/**
 * Runs a spawn in its own execution root whose inputs are hard links to (or, across volumes, copies
 * of) the files in the main execution root.
 *
 * <p>The spawn is not isolated from the rest of the file system. This runner exists for hosts
 * without any other sandbox, such as Windows without the BuildXL sandbox, so that spawns whose
 * paths are rewritten by a {@link com.google.devtools.build.lib.actions.PathMapper}, which can't
 * run in the main execution root, can still run locally. Hard links instead of symlinks keep tools
 * that resolve symlinks inside the sandbox, and need no symlink privilege on Windows.
 *
 * <p>Creating thousands of hard links can take longer than the spawn itself on Windows, so the
 * execution roots are reused during a command; see {@link HardlinkSandboxStash}.
 */
final class HardlinkSandboxedSpawnRunner extends AbstractSandboxSpawnRunner {

  /**
   * Spawns of one mnemonic come in a few kinds with different inputs, such as the crates of one
   * rule set and the tests of another. Keeping more trees than can run at once lets a spawn find
   * one that was last used by its own kind.
   */
  private static final int STASHED_TREES_PER_CPU = 4;

  private final Path execRoot;
  private final Path sandboxBase;
  private final LocalEnvProvider localEnvProvider;
  private final TreeDeleter treeDeleter;
  @Nullable private final HardlinkSandboxStash stash;
  private final HardlinkSources linkSources;

  HardlinkSandboxedSpawnRunner(
      CommandEnvironment cmdEnv, Path sandboxBase, TreeDeleter treeDeleter) {
    super(cmdEnv);
    this.execRoot = cmdEnv.getExecRoot();
    this.localEnvProvider = LocalEnvProvider.forCurrentOs(cmdEnv.getClientEnv());
    this.sandboxBase = sandboxBase;
    this.treeDeleter = treeDeleter;
    this.stash =
        getSandboxOptions().reuseSandboxDirectories
            ? new HardlinkSandboxStash(
                STASHED_TREES_PER_CPU * Runtime.getRuntime().availableProcessors(), treeDeleter)
            : null;
    // Unique to the command, since the sandbox base isn't cleaned up with --sandbox_debug.
    this.linkSources =
        new HardlinkSources(
            sandboxBase.getRelative(getName()).getRelative("sources-" + cmdEnv.getCommandId()));
  }

  @VisibleForTesting
  Path linkSourcesDirectory() {
    return linkSources.directory();
  }

  @Override
  protected SandboxedSpawn prepareSpawn(Spawn spawn, SpawnExecutionContext context)
      throws IOException, InterruptedException {
    Path sandboxPath =
        sandboxBase.getRelative(getName()).getRelative(Integer.toString(context.getId()));
    sandboxPath.createDirectoryAndParents();

    // The execroot of the sandboxed process must end with the workspace name, just like the main
    // execroot does.
    Path sandboxExecRoot = sandboxPath.getRelative("execroot").getRelative(execRoot.getBaseName());
    sandboxExecRoot.createDirectoryAndParents();
    Path sandboxTmp = sandboxPath.getRelative("tmp");
    sandboxTmp.createDirectory();

    ImmutableMap<String, String> environment =
        localEnvProvider.rewriteLocalEnv(
            spawn.getEnvironment(), binTools, sandboxTmp.getPathString());

    SortedMap<PathFragment, ActionInput> inputMapping =
        context.getInputMapping(PathFragment.EMPTY_FRAGMENT, /* willAccessRepeatedly= */ true);
    InputMetadataProvider inputMetadataProvider = context.getInputMetadataProvider();
    SandboxInputs inputs =
        SandboxHelpers.processInputFiles(inputMapping, execRoot)
            .withInputDigests(
                path -> {
                  ActionInput input = inputMapping.get(path);
                  if (input == null || input instanceof VirtualActionInput) {
                    return null;
                  }
                  FileArtifactValue metadata = inputMetadataProvider.getInputMetadata(input);
                  return metadata == null ? null : metadata.getDigest();
                });
    SandboxOutputs outputs = SandboxHelpers.getOutputs(spawn);

    return new StashingHardlinkedSandboxedSpawn(
        sandboxPath,
        sandboxExecRoot,
        absoluteArgv0(spawn.getArguments(), sandboxExecRoot),
        environment,
        inputs,
        outputs,
        getWritableDirs(sandboxExecRoot, environment),
        treeDeleter,
        getSandboxOptions().sandboxDebug,
        spawn.getMnemonic(),
        stash,
        linkSources);
  }

  /**
   * Resolves a relative executable path against the sandbox execroot, since {@link
   * com.google.devtools.build.lib.shell.SubprocessBuilder} rejects relative paths with a parent
   * directory, and a bare name must still be looked up in {@code PATH}.
   */
  private static ImmutableList<String> absoluteArgv0(
      ImmutableList<String> arguments, Path sandboxExecRoot) {
    PathFragment argv0 = PathFragment.create(arguments.get(0));
    if (argv0.isAbsolute() || argv0.segmentCount() < 2) {
      return arguments;
    }
    return ImmutableList.<String>builderWithExpectedSize(arguments.size())
        .add(sandboxExecRoot.getRelative(argv0).getPathFile().getPath())
        .addAll(arguments.subList(1, arguments.size()))
        .build();
  }

  @Override
  public boolean canExec(Spawn spawn) {
    return super.canExec(spawn) && Spawns.usesPathMapping(spawn);
  }

  @Override
  public String getName() {
    return "hardlink-sandbox";
  }
}
