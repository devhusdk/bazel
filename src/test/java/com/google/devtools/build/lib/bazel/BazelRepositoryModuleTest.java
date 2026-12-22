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
package com.google.devtools.build.lib.bazel;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.util.io.CommandExtensionReporter.NO_OP_COMMAND_EXTENSION_REPORTER;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ConfiguredRuleClassProvider;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.test.TestConfiguration.TestOptions;
import com.google.devtools.build.lib.authandtls.AuthAndTLSOptions;
import com.google.devtools.build.lib.authandtls.credentialhelper.CredentialModule;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.CandidateRepo;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.exec.BinTools;
import com.google.devtools.build.lib.exec.ExecutionOptions;
import com.google.devtools.build.lib.pkgcache.PackageOptions;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue;
import com.google.devtools.build.lib.runtime.BlazeCommand;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.BlazeRuntime;
import com.google.devtools.build.lib.runtime.BlazeServerStartupOptions;
import com.google.devtools.build.lib.runtime.BlazeWorkspace;
import com.google.devtools.build.lib.runtime.ClientOptions;
import com.google.devtools.build.lib.runtime.Command;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.runtime.CommonCommandOptions;
import com.google.devtools.build.lib.runtime.ConfigFlagDefinitions;
import com.google.devtools.build.lib.runtime.commands.BuildCommand;
import com.google.devtools.build.lib.runtime.commands.QueryCommand;
import com.google.devtools.build.lib.runtime.proto.InvocationPolicyOuterClass.InvocationPolicy;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.skyframe.SkyframeExecutor;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.JavaIoFileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryNodeEntry;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.common.options.OptionsParser;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link BazelRepositoryModule}. */
@RunWith(JUnit4.class)
public final class BazelRepositoryModuleTest {
  private static final String ENTRY_HASH = "a".repeat(64);

  // Not 1: NTFS stores timestamps in 100ns ticks, so 1ns would read back as 0.
  private static final long OLD_MTIME_NANOS = Duration.ofSeconds(1).toNanos();

  private final BazelRepositoryModule module = new BazelRepositoryModule(ImmutableMap.of());
  private boolean diskIsFull;
  private Path cachePath;
  private BlazeWorkspace workspace;

  @Before
  public void setUp() throws Exception {
    Path root =
        TestUtils.createUniqueTmpDir(
            new JavaIoFileSystem(DigestHashFunction.SHA256) {
              @Override
              public OutputStream getOutputStream(
                  PathFragment path, boolean append, boolean internal) throws IOException {
                if (diskIsFull) {
                  throw new IOException(path + " (No space left on device)");
                }
                return super.getOutputStream(path, append, internal);
              }
            });
    cachePath = root.getChild("repo_contents_cache");
    var serverDirectories =
        new ServerDirectories(
            createDirectory(root.getChild("install_base")),
            createDirectory(root.getChild("output_base")),
            createDirectory(root.getChild("output_user_root")));
    var runtime =
        new BlazeRuntime.Builder()
            .setProductName(TestConstants.PRODUCT_NAME)
            .setFileSystem(root.getFileSystem())
            .setServerDirectories(serverDirectories)
            .setStartupOptionsProvider(
                OptionsParser.builder().optionsClasses(BlazeServerStartupOptions.class).build())
            .addBlazeService(new CompressionServiceImpl())
            .addBlazeModule(new CredentialModule())
            .addBlazeModule(module)
            .addBlazeModule(
                new BlazeModule() {
                  @Override
                  public void initializeRuleClasses(ConfiguredRuleClassProvider.Builder builder) {
                    builder.setRunfilesPrefix(TestConstants.WORKSPACE_NAME);
                  }
                })
            .build();
    var directories =
        new BlazeDirectories(
            serverDirectories,
            createDirectory(root.getChild("workspace")),
            TestConstants.PRODUCT_NAME);
    workspace = runtime.initWorkspace(directories, BinTools.empty(directories));
  }

  private static Path createDirectory(Path path) throws IOException {
    path.createDirectoryAndParents();
    return path;
  }

  private CommandEnvironment initCommand(
      Class<? extends BlazeCommand> commandClass, String... args) throws Exception {
    var options =
        OptionsParser.builder()
            .optionsClasses(
                AuthAndTLSOptions.class,
                ClientOptions.class,
                CommonCommandOptions.class,
                CoreOptions.class,
                ExecutionOptions.class,
                PackageOptions.class,
                RepositoryOptions.class,
                TestOptions.class)
            .build();
    options.parse(args);
    return workspace.initCommand(
        commandClass.getAnnotation(Command.class),
        options,
        InvocationPolicy.getDefaultInstance(),
        /* warnings= */ new ArrayList<>(),
        /* waitTimeInMs= */ 0,
        /* commandStartTime= */ 0,
        /* idleTaskResultsFromPreviousIdlePeriod= */ ImmutableList.of(),
        /* shutdownReasonConsumer= */ s -> {},
        /* commandExtensions= */ ImmutableList.of(),
        NO_OP_COMMAND_EXTENSION_REPORTER,
        /* attemptNumber= */ 1,
        /* buildRequestIdOverride= */ null,
        ConfigFlagDefinitions.NONE);
  }

  private String cacheOption() {
    return "--repo_contents_cache=" + cachePath;
  }

  /** Adds an entry that was last used a long time ago to the repo contents cache. */
  private CandidateRepo addEntry() throws IOException {
    Path entryDir = cachePath.getRelative(LocalRepoContentsCache.LAYOUT_DIR).getChild(ENTRY_HASH);
    String name = UUID.randomUUID().toString();
    Path contentsDir = createDirectory(entryDir.getChild(name));
    FileSystemUtils.writeContentAsLatin1(contentsDir.getChild("data"), "data");
    Path recordedInputs =
        entryDir.getChild(name + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    FileSystemUtils.writeContentAsLatin1(recordedInputs, "inputs");
    recordedInputs.setLastModifiedTimeNanos(OLD_MTIME_NANOS);
    return new CandidateRepo(recordedInputs, contentsDir);
  }

  /** Runs a command in which the repo {@code repo} is a hit in the repo contents cache. */
  private void runCommandThatLinks(
      CandidateRepo entry, Class<? extends BlazeCommand> commandClass) throws Exception {
    module.beforeCommand(initCommand(commandClass, cacheOption()));
    var cache = module.getRepoContentsCache();
    assertThat(cache.useEntry(entry)).isTrue();
    cache.recordHit("repo", entry);
    module.afterCommand();
  }

  private ImmutableList<String> leasedEntries() throws IOException {
    var leased = ImmutableList.<String>builder();
    for (Path file :
        cachePath
            .getRelative(LocalRepoContentsCache.LAYOUT_DIR)
            .getChild(LocalRepoContentsCache.LEASES_PATH)
            .getDirectoryEntries()) {
      if (file.getBaseName().endsWith(".entries")) {
        FileSystemUtils.readContent(file, ISO_8859_1)
            .lines()
            .filter(line -> !line.isEmpty())
            .forEach(leased::add);
      }
    }
    return leased.build();
  }

  @Test
  public void fullDisk_repoContentsCacheStillFreesSpace() throws Exception {
    var entry = addEntry();
    var env =
        initCommand(
            BuildCommand.class,
            cacheOption(),
            "--repo_contents_cache_gc_min_free_space=" + Long.MAX_VALUE);

    diskIsFull = true;
    assertThrows(AbruptExitException.class, () -> module.beforeCommand(env));
    module.afterCommand();

    ImmutableList<IdleTask> freeSpaceTasks =
        env.getIdleTasks().stream()
            .filter(task -> task.displayName().equals("Repo contents cache free disk space check"))
            .collect(toImmutableList());
    assertThat(freeSpaceTasks).hasSize(1);
    freeSpaceTasks.get(0).run();
    assertThat(entry.contentsDir().exists()).isFalse();
  }

  @Test
  public void disabledRepoContentsCache_leasesTheEntriesLinkedInEarlierCommands()
      throws Exception {
    var entry = addEntry();
    runCommandThatLinks(entry, BuildCommand.class);
    assertThat(leasedEntries()).isEmpty();

    module.beforeCommand(initCommand(BuildCommand.class, "--repo_contents_cache="));

    assertThat(module.getRepoContentsCache().isEnabled()).isFalse();
    assertThat(leasedEntries())
        .containsExactly(ENTRY_HASH + "/" + entry.contentsDir().getBaseName());
    module.afterCommand();
    assertThat(leasedEntries()).isEmpty();
  }

  @Test
  public void disabledRepoContentsCache_marksTheEntriesUsedByAnalysis() throws Exception {
    var entry = addEntry();
    // A query leaves this to the next command whose analysis uses the repo.
    runCommandThatLinks(entry, QueryCommand.class);
    assertThat(entry.recordedInputsFile().getLastModifiedTimeNanos()).isEqualTo(OLD_MTIME_NANOS);

    var env = spy(initCommand(BuildCommand.class, "--repo_contents_cache="));
    doReturn(skyframeExecutorWithTargetIn("repo")).when(env).getSkyframeExecutor();
    module.beforeCommand(env);
    module.afterCommand();

    assertThat(entry.recordedInputsFile().getLastModifiedTimeNanos())
        .isGreaterThan(OLD_MTIME_NANOS);
  }

  @Test
  public void buildWithoutReverseEdges_marksTheEntriesOfTheReposItNeeded() throws Exception {
    var entry = addEntry();
    runCommandThatLinks(entry, QueryCommand.class);

    runBuildWith(skyframeExecutorWithoutReverseEdges("other_repo"));
    assertThat(entry.recordedInputsFile().getLastModifiedTimeNanos()).isEqualTo(OLD_MTIME_NANOS);

    runBuildWith(skyframeExecutorWithoutReverseEdges("repo"));
    assertThat(entry.recordedInputsFile().getLastModifiedTimeNanos())
        .isGreaterThan(OLD_MTIME_NANOS);
  }

  private void runBuildWith(SkyframeExecutor skyframeExecutor) throws Exception {
    var env = spy(initCommand(BuildCommand.class, cacheOption()));
    doReturn(skyframeExecutor).when(env).getSkyframeExecutor();
    module.beforeCommand(env);
    module.afterCommand();
  }

  /** Returns a Skyframe executor with a configured target that depends on the given repo. */
  private static SkyframeExecutor skyframeExecutorWithTargetIn(String repoName) {
    SkyKey target = mock(SkyKey.class);
    when(target.functionName()).thenReturn(SkyFunctions.CONFIGURED_TARGET);
    var repo = mock(InMemoryNodeEntry.class);
    when(repo.isDone()).thenReturn(true);
    when(repo.keepsEdges()).thenReturn(true);
    when(repo.getReverseDepsForDoneEntry()).thenReturn(ImmutableList.of(target));
    return skyframeExecutorWithRepo(repoName, repo);
  }

  /**
   * Returns a Skyframe executor as after a command with {@code --notrack_incremental_state} that
   * needed the given repo.
   */
  private static SkyframeExecutor skyframeExecutorWithoutReverseEdges(String repoName) {
    var repo = mock(InMemoryNodeEntry.class);
    when(repo.isDone()).thenReturn(true);
    when(repo.keepsEdges()).thenReturn(false);
    when(repo.getReverseDepsForDoneEntry()).thenThrow(new IllegalStateException("no edges"));
    return skyframeExecutorWithRepo(repoName, repo);
  }

  private static SkyframeExecutor skyframeExecutorWithRepo(
      String repoName, InMemoryNodeEntry repo) {
    var graph = mock(InMemoryGraph.class);
    when(graph.getIfPresent(
            RepositoryDirectoryValue.key(RepositoryName.createUnvalidated(repoName))))
        .thenReturn(repo);
    var evaluator = mock(MemoizingEvaluator.class);
    when(evaluator.getInMemoryGraph()).thenReturn(graph);
    var skyframeExecutor = mock(SkyframeExecutor.class);
    when(skyframeExecutor.getEvaluator()).thenReturn(evaluator);
    return skyframeExecutor;
  }
}
