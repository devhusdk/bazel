// Copyright 2022 The Bazel Authors. All rights reserved.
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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import com.google.devtools.build.lib.actions.ExecutionRequirements;
import com.google.devtools.build.lib.actions.LocalHostCapacity;
import com.google.devtools.build.lib.actions.ResourceManager;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.SpawnResult;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.sandbox.SpawnRunnerTestUtil.CacheRecheck;
import com.google.devtools.build.lib.sandbox.SpawnRunnerTestUtil.SpawnExecutionContextForTesting;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ProcessWrapperSandboxSpawnRunner}. */
@RunWith(JUnit4.class)
public final class ProcessWrapperSandboxedSpawnRunnerTest extends SandboxedSpawnRunnerTestCase {

  /** Tree deleter to use by default for all tests. */
  private static final TreeDeleter treeDeleter = new SynchronousTreeDeleter();

  @Test
  public void processWrapperSandboxedSpawnRunner_canRunEcho() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper support in windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    CommandEnvironment commandEnvironment = runtimeWrapper.newCommand();
    commandEnvironment
        .getLocalResourceManager()
        .setAvailableResources(LocalHostCapacity.getLocalHostCapacity());

    Path execRoot = commandEnvironment.getExecRoot();
    execRoot.createDirectory();

    SpawnRunnerTestUtil.copyProcessWrapperIntoPath(execRoot);

    Path sandboxBase = execRoot.getRelative("sandbox");
    sandboxBase.createDirectory();

    Duration policyTimeout = Duration.ofSeconds(60);

    ProcessWrapperSandboxedSpawnRunner runner =
        new ProcessWrapperSandboxedSpawnRunner(commandEnvironment, sandboxBase, treeDeleter);

    Spawn spawn = new SpawnBuilder("echo", "cooee").build();

    FileOutErr fileOutErr =
        new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));
    SpawnExecutionContextForTesting policy =
        new SpawnExecutionContextForTesting(spawn, fileOutErr, policyTimeout);

    SpawnResult spawnResult = runner.exec(spawn, policy);

    assertThat(spawnResult.status()).isEqualTo(SpawnResult.Status.SUCCESS);
    assertThat(spawnResult.exitCode()).isEqualTo(0);
    assertThat(spawnResult.setupSuccess()).isTrue();
  }

  @Test
  public void regularPriorityPrefetchesBeforeAcquiringResources() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper support in windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    assertThat(prefetchedWhileHoldingResources(new SpawnBuilder("echo", "cooee").build()))
        .isFalse();
  }

  @Test
  public void lowLocalPriorityPrefetchesAfterAcquiringResources() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper support in windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    Spawn spawn =
        new SpawnBuilder("echo", "cooee")
            .withExecutionInfo(ExecutionRequirements.LOW_LOCAL_PRIORITY, "")
            .build();
    assertThat(prefetchedWhileHoldingResources(spawn)).isTrue();
  }

  private boolean prefetchedWhileHoldingResources(Spawn spawn) throws Exception {
    CommandEnvironment commandEnvironment = runtimeWrapper.newCommand();
    ResourceManager resourceManager = commandEnvironment.getLocalResourceManager();
    resourceManager.setAvailableResources(LocalHostCapacity.getLocalHostCapacity());

    Path execRoot = commandEnvironment.getExecRoot();
    execRoot.createDirectory();
    SpawnRunnerTestUtil.copyProcessWrapperIntoPath(execRoot);
    Path sandboxBase = execRoot.getRelative("sandbox");
    sandboxBase.createDirectory();

    ProcessWrapperSandboxedSpawnRunner runner =
        new ProcessWrapperSandboxedSpawnRunner(commandEnvironment, sandboxBase, treeDeleter);
    FileOutErr fileOutErr =
        new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));
    SpawnExecutionContextForTesting policy =
        new SpawnExecutionContextForTesting(spawn, fileOutErr, Duration.ofSeconds(60));
    AtomicBoolean heldResources = new AtomicBoolean();
    policy.onPrefetch = () -> heldResources.set(resourceManager.threadHasResources());

    SpawnResult spawnResult = runner.exec(spawn, policy);

    assertThat(spawnResult.status()).isEqualTo(SpawnResult.Status.SUCCESS);
    assertThat(policy.prefetchCalled).isTrue();
    return heldResources.get();
  }

  @Test
  public void cacheRecheckHit_doesNotRunSpawn() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper support in windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    SpawnResult cachedResult =
        new SpawnResult.Builder()
            .setStatus(SpawnResult.Status.SUCCESS)
            .setCacheHit(true)
            .setRunnerName("remote cache hit")
            .build();
    CommandEnvironment commandEnvironment = runtimeWrapper.newCommand();
    ResourceManager resourceManager = commandEnvironment.getLocalResourceManager();
    AtomicBoolean heldResources = new AtomicBoolean();

    SpawnResult result =
        execWithoutSubprocess(
            commandEnvironment,
            () -> {
              heldResources.set(resourceManager.threadHasResources());
              return cachedResult;
            });

    assertThat(result).isSameInstanceAs(cachedResult);
    assertThat(heldResources.get()).isTrue();
    assertThat(resourceManager.inUse()).isFalse();
  }

  @Test
  public void cacheRecheckInterrupted_releasesResources() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper support in windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    CommandEnvironment commandEnvironment = runtimeWrapper.newCommand();

    assertThrows(
        InterruptedException.class,
        () ->
            execWithoutSubprocess(
                commandEnvironment,
                () -> {
                  throw new InterruptedException();
                }));

    assertThat(commandEnvironment.getLocalResourceManager().inUse()).isFalse();
  }

  /** Runs a low priority spawn, whose inputs would be prefetched after acquiring resources. */
  private SpawnResult execWithoutSubprocess(
      CommandEnvironment commandEnvironment, CacheRecheck recheck) throws Exception {
    commandEnvironment
        .getLocalResourceManager()
        .setAvailableResources(LocalHostCapacity.getLocalHostCapacity());

    Path execRoot = commandEnvironment.getExecRoot();
    execRoot.createDirectory();
    SpawnRunnerTestUtil.copyProcessWrapperIntoPath(execRoot);
    Path sandboxBase = execRoot.getRelative("sandbox");
    sandboxBase.createDirectory();

    ProcessWrapperSandboxedSpawnRunner runner =
        new ProcessWrapperSandboxedSpawnRunner(commandEnvironment, sandboxBase, treeDeleter);
    Path marker = testRoot.getChild("marker");
    Spawn spawn =
        new SpawnBuilder("touch", marker.getPathString())
            .withExecutionInfo(ExecutionRequirements.LOW_LOCAL_PRIORITY, "")
            .build();
    FileOutErr fileOutErr =
        new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));
    SpawnExecutionContextForTesting policy =
        new SpawnExecutionContextForTesting(spawn, fileOutErr, Duration.ofSeconds(60));
    policy.onRecheckCache = recheck;

    try {
      return runner.exec(spawn, policy);
    } finally {
      assertThat(marker.exists()).isFalse();
      assertThat(sandboxBase.getDirectoryEntries()).isEmpty();
      assertThat(policy.prefetchCalled).isFalse();
      assertThat(policy.lockOutputFilesCalled).isFalse();
    }
  }

  @Test
  public void hasExecutionStatistics_whenOptionIsEnabled() throws Exception {
    // TODO(b/62588075) Currently no process-wrapper or execution statistics support in Windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);

    int minimumWallTimeToSpend = 10 * 1000;
    // Because of e.g. interference, wall time taken may be much larger than CPU time used.
    int maximumWallTimeToSpend = 40 * 1000;

    int minimumUserTimeToSpend = minimumWallTimeToSpend;
    int maximumUserTimeToSpend = minimumUserTimeToSpend + 2 * 1000;

    int minimumSystemTimeToSpend = 0;
    int maximumSystemTimeToSpend = minimumSystemTimeToSpend + 2 * 1000;

    CommandEnvironment commandEnvironment = runtimeWrapper.newCommand();
    commandEnvironment
        .getLocalResourceManager()
        .setAvailableResources(LocalHostCapacity.getLocalHostCapacity());
    Path execRoot = commandEnvironment.getExecRoot();
    execRoot.createDirectory();

    SpawnRunnerTestUtil.copyProcessWrapperIntoPath(execRoot);

    Path sandboxBase = execRoot.getRelative("sandbox");
    sandboxBase.createDirectory();

    Path cpuTimeSpenderPath = SpawnRunnerTestUtil.copyCpuTimeSpenderIntoPath(execRoot);

    Duration policyTimeout = Duration.ofSeconds(60);

    ProcessWrapperSandboxedSpawnRunner runner =
        new ProcessWrapperSandboxedSpawnRunner(commandEnvironment, sandboxBase, treeDeleter);

    Spawn spawn =
        new SpawnBuilder(
                cpuTimeSpenderPath.getPathString(),
                String.valueOf(minimumUserTimeToSpend / 1000),
                String.valueOf(minimumSystemTimeToSpend / 1000))
            .build();

    FileOutErr fileOutErr =
        new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));
    SpawnExecutionContextForTesting policy =
        new SpawnExecutionContextForTesting(spawn, fileOutErr, policyTimeout);

    SpawnResult spawnResult = runner.exec(spawn, policy);

    assertThat(spawnResult.status()).isEqualTo(SpawnResult.Status.SUCCESS);
    assertThat(spawnResult.exitCode()).isEqualTo(0);
    assertThat(spawnResult.setupSuccess()).isTrue();

    assertThat(spawnResult.getWallTimeInMs()).isAtLeast(minimumWallTimeToSpend);
    assertThat(spawnResult.getWallTimeInMs()).isAtMost(maximumWallTimeToSpend);
    assertThat(spawnResult.getUserTimeInMs()).isAtLeast(minimumUserTimeToSpend);
    assertThat(spawnResult.getUserTimeInMs()).isAtMost(maximumUserTimeToSpend);
    assertThat(spawnResult.getSystemTimeInMs()).isAtLeast(minimumSystemTimeToSpend);
    assertThat(spawnResult.getSystemTimeInMs()).isAtMost(maximumSystemTimeToSpend);
    assertThat(spawnResult.getNumBlockOutputOperations()).isAtLeast(0L);
    assertThat(spawnResult.getNumBlockInputOperations()).isAtLeast(0L);
    assertThat(spawnResult.getNumInvoluntaryContextSwitches()).isAtLeast(0L);
  }
}
