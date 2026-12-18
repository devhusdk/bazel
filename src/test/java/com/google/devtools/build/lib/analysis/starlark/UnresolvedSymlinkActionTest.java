// Copyright 2015 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.analysis.starlark;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.actions.util.ActionsTestUtil.NULL_ACTION_OWNER;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionExecutionContext;
import com.google.devtools.build.lib.actions.ActionExecutionContext.LostInputsCheck;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionInputPrefetcher;
import com.google.devtools.build.lib.actions.ActionResult;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SpecialArtifact;
import com.google.devtools.build.lib.actions.Artifact.SpecialArtifactType;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.DiscoveredModulesPruner;
import com.google.devtools.build.lib.actions.Executor;
import com.google.devtools.build.lib.actions.ThreadStateReceiver;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.exec.util.TestExecutorBuilder;
import com.google.devtools.build.lib.remote.RemoteActionFileSystem;
import com.google.devtools.build.lib.remote.RemoteActionInputFetcher;
import com.google.devtools.build.lib.skyframe.serialization.testutils.SerializationDepsUtils;
import com.google.devtools.build.lib.skyframe.serialization.testutils.SerializationTester;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.util.EmulatedSymlinksFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import javax.annotation.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Tests {@link UnresolvedSymlinkAction}. */
@RunWith(TestParameterInjector.class)
public class UnresolvedSymlinkActionTest extends BuildViewTestCase {

  private Path output;
  private Artifact.DerivedArtifact outputArtifact;
  private UnresolvedSymlinkAction action;

  @Override
  protected FileSystem createFileSystem() {
    return new EmulatedSymlinksFileSystem();
  }

  @Before
  public final void setUp() throws Exception {
    ArtifactRoot binDir = targetConfig.getBinDirectory(RepositoryName.MAIN);
    outputArtifact =
        SpecialArtifact.create(
            binDir,
            binDir.getExecPath().getRelative("symlink"),
            ActionsTestUtil.NULL_ARTIFACT_OWNER,
            SpecialArtifactType.UNRESOLVED_SYMLINK);
    outputArtifact.setGeneratingActionKey(ActionsTestUtil.NULL_ACTION_LOOKUP_DATA);
    output = outputArtifact.getPath();
    output.getParentDirectory().createDirectoryAndParents();
    action =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "../some/relative/path",
            SymlinkTargetType.UNSPECIFIED,
            "Creating unresolved symlink");
  }

  @Test
  public void testInputsAreEmpty() {
    assertThat(action.getInputs().toList()).isEmpty();
  }

  @Test
  public void testOutputArtifactIsOutput() {
    assertThat(action.getOutputs()).containsExactly(outputArtifact);
  }

  @Test
  public void testTargetAffectsKey() {
    UnresolvedSymlinkAction action1 =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "some/path",
            SymlinkTargetType.UNSPECIFIED,
            "Creating unresolved symlink");
    UnresolvedSymlinkAction action2 =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "some/other/path",
            SymlinkTargetType.UNSPECIFIED,
            "Creating unresolved symlink");

    assertThat(computeKey(action1)).isNotEqualTo(computeKey(action2));
  }

  @Test
  public void testTargetTypeAffectsKey() {
    UnresolvedSymlinkAction action1 =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "some/path",
            SymlinkTargetType.UNSPECIFIED,
            "Creating unresolved symlink");
    UnresolvedSymlinkAction action2 =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "some/path",
            SymlinkTargetType.FILE,
            "Creating unresolved symlink");
    UnresolvedSymlinkAction action3 =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            "some/path",
            SymlinkTargetType.DIRECTORY,
            "Creating unresolved symlink");

    assertThat(computeKey(action1)).isNotEqualTo(computeKey(action2));
    assertThat(computeKey(action2)).isNotEqualTo(computeKey(action3));
  }

  @Test
  public void testSymlink() throws Exception {
    ActionResult actionResult = execute(action, /* actionFileSystem= */ null);
    assertThat(actionResult.spawnResults()).isEmpty();
    assertThat(output.isSymbolicLink()).isTrue();
    assertThat(output.readSymbolicLink()).isEqualTo(PathFragment.create("../some/relative/path"));
    assertThat(action.getPrimaryInput()).isNull();
    assertThat(action.getPrimaryOutput()).isEqualTo(outputArtifact);
  }

  @Test
  public void testEmulatedSymlink_sameLinkBeforeAndAfterTargetIsCreated(
      @TestParameter SymlinkTargetType targetType, @TestParameter boolean useActionFileSystem)
      throws Exception {
    ((EmulatedSymlinksFileSystem) fileSystem).setEmulateSymlinks(true);
    PathFragment target = PathFragment.create("../some/relative/path");
    UnresolvedSymlinkAction action =
        UnresolvedSymlinkAction.create(
            NULL_ACTION_OWNER,
            outputArtifact,
            target.getPathString(),
            targetType,
            "Creating unresolved symlink");

    execute(action, useActionFileSystem ? createActionFileSystem() : null);
    assertThat(output.readSymbolicLink()).isEqualTo(target);

    output.delete();
    Path targetPath = output.getParentDirectory().getRelative(target);
    targetPath.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContentAsLatin1(targetPath, "content");

    FileSystem actionFileSystem = useActionFileSystem ? createActionFileSystem() : null;
    execute(action, actionFileSystem);
    // This is the file system on disk, whether or not the action used its own.
    assertThat(output.readSymbolicLink()).isEqualTo(target);
    if (useActionFileSystem) {
      assertThat(actionFileSystem.getPath(output.asFragment()).readSymbolicLink())
          .isEqualTo(target);
    }
  }

  @Test
  public void testCodec() throws Exception {
    new SerializationTester(action)
        .addDependency(FileSystem.class, scratch.getFileSystem())
        .addDependency(Root.RootCodecDependencies.class, new Root.RootCodecDependencies(root))
        .addDependencies(SerializationDepsUtils.SERIALIZATION_DEPS_FOR_TEST)
        .setVerificationFunction(
            (in, out) -> {
              UnresolvedSymlinkAction inAction = (UnresolvedSymlinkAction) in;
              UnresolvedSymlinkAction outAction = (UnresolvedSymlinkAction) out;
              assertThat(inAction.getPrimaryInput()).isEqualTo(outAction.getPrimaryInput());
              assertThat(inAction.getPrimaryOutput().getFilename())
                  .isEqualTo(outAction.getPrimaryOutput().getFilename());
              assertThat(inAction.getOwner()).isEqualTo(outAction.getOwner());
              assertThat(inAction.getProgressMessage()).isEqualTo(outAction.getProgressMessage());
            })
        .runTests();
  }

  private FileSystem createActionFileSystem() throws Exception {
    FileSystem actionFileSystem =
        new RemoteActionFileSystem(
            fileSystem,
            directories.getExecRoot(TestConstants.WORKSPACE_NAME).asFragment(),
            directories.getRelativeOutputPath(),
            new ActionInputMap(0),
            mock(RemoteActionInputFetcher.class));
    actionFileSystem.getPath(output.asFragment()).getParentDirectory().createDirectoryAndParents();
    return actionFileSystem;
  }

  private ActionResult execute(
      UnresolvedSymlinkAction action, @Nullable FileSystem actionFileSystem) throws Exception {
    Executor executor = new TestExecutorBuilder(fileSystem, directories).build();
    return action.execute(
        new ActionExecutionContext(
            executor,
            /* inputMetadataProvider= */ null,
            ActionInputPrefetcher.NONE,
            actionKeyContext,
            /* outputMetadataStore= */ null,
            /* rewindingEnabled= */ false,
            LostInputsCheck.NONE,
            /* fileOutErr= */ null,
            new StoredEventHandler(),
            /* clientEnv= */ ImmutableMap.of(),
            actionFileSystem,
            DiscoveredModulesPruner.DEFAULT,
            SyscallCache.NO_CACHE,
            ThreadStateReceiver.NULL_INSTANCE));
  }

  private String computeKey(UnresolvedSymlinkAction action) {
    Fingerprint fp = new Fingerprint();
    action.computeKey(actionKeyContext, /* inputMetadataProvider= */ null, fp);
    return fp.hexDigestAndReset();
  }
}
