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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionInputHelper;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.LocalHostCapacity;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.actions.SpawnResult;
import com.google.devtools.build.lib.exec.util.FakeActionInputFileCache;
import com.google.devtools.build.lib.exec.util.SpawnBuilder;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.sandbox.SpawnRunnerTestUtil.SpawnExecutionContextForTesting;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.util.io.FileOutErr;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.time.Duration;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link HardlinkSandboxedSpawnRunner}. */
@RunWith(JUnit4.class)
public final class HardlinkSandboxedSpawnRunnerTest extends SandboxedSpawnRunnerTestCase {

  private static final PathFragment CONFIG_PREFIX = PathFragment.create("bazel-out/k8-opt");
  private static final PathFragment MAPPED_PREFIX = PathFragment.create("bazel-out/cfg");

  /** Maps the config segment of output paths away, like {@code --experimental_output_paths}. */
  private static final PathMapper STRIP_CONFIG =
      new PathMapper() {
        @Override
        public PathFragment map(PathFragment execPath) {
          return execPath.startsWith(CONFIG_PREFIX)
              ? MAPPED_PREFIX.getRelative(execPath.relativeTo(CONFIG_PREFIX))
              : execPath;
        }
      };

  private CommandEnvironment commandEnvironment;
  private Path execRoot;
  private Path sandboxBase;
  private HardlinkSandboxedSpawnRunner runner;
  private int nextId;

  @Before
  public void createRunner() throws Exception {
    commandEnvironment = runtimeWrapper.newCommand();
    commandEnvironment
        .getLocalResourceManager()
        .setAvailableResources(LocalHostCapacity.getLocalHostCapacity());
    execRoot = commandEnvironment.getExecRoot();
    execRoot.createDirectoryAndParents();
    sandboxBase = execRoot.getRelative("sandbox");
    sandboxBase.createDirectory();
    runner =
        new HardlinkSandboxedSpawnRunner(
            commandEnvironment, sandboxBase, new SynchronousTreeDeleter());
  }

  private static String[] copyCommand(String from, String to) {
    if (OS.getCurrent() == OS.WINDOWS) {
      return new String[] {
        System.getenv("SYSTEMROOT") + "\\System32\\cmd.exe",
        "/c",
        "copy",
        from.replace('/', '\\'),
        to.replace('/', '\\')
      };
    }
    return new String[] {"/bin/sh", "-c", "cp " + from + " " + to};
  }

  @Test
  public void pathMappedSpawn_runsAgainstMappedPathsAndMovesOutputsToExecPaths() throws Exception {
    Path input = execRoot.getRelative("bazel-out/k8-opt/bin/in.txt");
    input.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(input, UTF_8, "mapped");
    Spawn spawn =
        new SpawnBuilder(copyCommand("bazel-out/cfg/bin/in.txt", "bazel-out/cfg/bin/out.txt"))
            .withInput("bazel-out/k8-opt/bin/in.txt")
            .withOutput("bazel-out/k8-opt/bin/out.txt")
            .setPathMapper(STRIP_CONFIG)
            .build();
    FileOutErr fileOutErr =
        new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));

    assertThat(runner.canExec(spawn)).isTrue();
    SpawnResult result =
        runner.exec(
            spawn, new SpawnExecutionContextForTesting(spawn, fileOutErr, Duration.ofMinutes(1)));

    assertThat(result.status()).isEqualTo(SpawnResult.Status.SUCCESS);
    assertThat(
            FileSystemUtils.readContent(
                execRoot.getRelative("bazel-out/k8-opt/bin/out.txt"), UTF_8))
        .isEqualTo("mapped");
    assertThat(execRoot.getRelative("bazel-out/cfg").exists()).isFalse();
  }

  private static final String IN = "bazel-out/k8-opt/bin/pkg/in.txt";
  private static final String OTHER = "bazel-out/k8-opt/bin/pkg/other.txt";
  private static final String THIRD = "bazel-out/k8-opt/bin/pkg/third.txt";
  private static final String DIR = "bazel-out/cfg/bin/pkg";

  /** Runs a command that prints to the standard output, and returns what it prints. */
  private String run(String command, Map<String, String> inputDigests, String... outputs)
      throws Exception {
    FakeActionInputFileCache metadata = new FakeActionInputFileCache();
    SpawnBuilder builder =
        OS.getCurrent() == OS.WINDOWS
            ? new SpawnBuilder(
                System.getenv("SYSTEMROOT") + "\\System32\\cmd.exe", "/c", command)
            : new SpawnBuilder("/bin/sh", "-c", command);
    inputDigests.forEach(
        (path, digest) -> {
          ActionInput input = ActionInputHelper.fromPath(path);
          builder.withInput(input);
          if (!digest.isEmpty()) {
            metadata.put(
                input,
                FileArtifactValue.createForNormalFile(
                    digest.getBytes(UTF_8), /* proxy= */ null, /* size= */ 1));
          }
        });
    for (String output : outputs) {
      builder.withOutput(output);
    }
    Spawn spawn = builder.setPathMapper(STRIP_CONFIG).build();
    FileOutErr outErr = new FileOutErr(testRoot.getChild("stdout"), testRoot.getChild("stderr"));
    outErr.clearOut();
    var context = new SpawnExecutionContextForTesting(spawn, outErr, Duration.ofMinutes(1));
    context.id = nextId++;
    context.inputMetadataProvider = metadata;
    SpawnResult result = runner.exec(spawn, context);
    assertThat(result.status()).isEqualTo(SpawnResult.Status.SUCCESS);
    return outErr.outAsLatin1().replace("\r", "").trim();
  }

  private static String command(String unix, String windows) {
    return OS.getCurrent() == OS.WINDOWS
        ? windows.replace("DIR", DIR.replace('/', '\\'))
        : unix.replace("DIR", DIR);
  }

  private static final String PRINT = command("cat DIR/in.txt", "type DIR\\in.txt");
  private static final String LIST =
      command("find DIR -mindepth 1 | sort | sed 's,.*/,,'", "dir /b /s /on DIR");

  /** Replaces the file instead of writing to it, like Bazel does before it runs an action. */
  private void write(String path, String content) throws Exception {
    Path file = execRoot.getRelative(path);
    file.getParentDirectory().createDirectoryAndParents();
    file.delete();
    FileSystemUtils.writeContent(file, UTF_8, content);
  }

  /** Returns the last segments of the paths that {@link #LIST} printed. */
  private static ImmutableList<String> names(String list) {
    return list.lines()
        .map(line -> line.substring(line.lastIndexOf('\\') + 1))
        .collect(toImmutableList());
  }

  @Test
  public void inputWithSameDigest_keepsLinkOfPreviousSpawn() throws Exception {
    write(IN, "first");
    assertThat(run(PRINT, ImmutableMap.of(IN, "a"))).isEqualTo("first");

    // Only the content tells whether the input was linked again.
    write(IN, "second");
    assertThat(run(PRINT, ImmutableMap.of(IN, "a"))).isEqualTo("first");
  }

  @Test
  public void inputWithOtherDigest_isLinkedAgain() throws Exception {
    write(IN, "first");
    write(OTHER, "other");
    write(THIRD, "third");
    assertThat(run(PRINT, ImmutableMap.of(IN, "a", OTHER, "o", THIRD, "t"))).isEqualTo("first");

    write(IN, "second");
    write(OTHER, "changed");
    assertThat(run(PRINT, ImmutableMap.of(IN, "b", OTHER, "o", THIRD, "t"))).isEqualTo("second");
    // The tree was still reused.
    assertThat(
            run(
                command("cat DIR/other.txt", "type DIR\\other.txt"),
                ImmutableMap.of(IN, "b", OTHER, "o", THIRD, "t")))
        .isEqualTo("other");
  }

  @Test
  public void inputWithoutDigest_isLinkedAgain() throws Exception {
    write(IN, "first");
    write(OTHER, "other");
    write(THIRD, "third");
    ImmutableMap<String, String> inputs = ImmutableMap.of(IN, "", OTHER, "o", THIRD, "t");
    assertThat(run(PRINT, inputs)).isEqualTo("first");

    write(IN, "second");
    assertThat(run(PRINT, inputs)).isEqualTo("second");
  }

  @Test
  public void inputsOfPreviousSpawn_areRemoved() throws Exception {
    String nested = "bazel-out/k8-opt/bin/pkg/sub/nested.txt";
    write(IN, "in");
    write(OTHER, "other");
    write(THIRD, "third");
    write(nested, "nested");
    assertThat(
            names(
                run(LIST, ImmutableMap.of(IN, "a", OTHER, "o", THIRD, "t", nested, "n"))))
        .containsExactly("in.txt", "nested.txt", "other.txt", "sub", "third.txt");

    assertThat(names(run(LIST, ImmutableMap.of(IN, "a", OTHER, "o", THIRD, "t"))))
        .containsExactly("in.txt", "other.txt", "third.txt");
    assertThat(names(run(LIST, ImmutableMap.of(IN, "a", OTHER, "o"))))
        .containsExactly("in.txt", "other.txt");
  }

  @Test
  public void filesThatPreviousSpawnCreated_areRemoved() throws Exception {
    write(IN, "in");
    String create =
        command(
            "mkdir DIR/new && echo x > DIR/new/file.txt && echo x > DIR/out.txt"
                + " && echo x > DIR/stray.txt",
            "mkdir DIR\\new && echo x> DIR\\new\\file.txt && echo x> DIR\\out.txt"
                + " && echo x> DIR\\stray.txt");
    String unused = run(create, ImmutableMap.of(IN, "a"), "bazel-out/k8-opt/bin/pkg/out.txt");

    assertThat(execRoot.getRelative("bazel-out/k8-opt/bin/pkg/out.txt").exists()).isTrue();
    assertThat(names(run(LIST, ImmutableMap.of(IN, "a")))).containsExactly("in.txt");
  }

  @Test
  public void inputThatPreviousSpawnReplaced_isLinkedAgain() throws Exception {
    write(IN, "in");
    write(OTHER, "other");
    ImmutableMap<String, String> inputs = ImmutableMap.of(IN, "a", OTHER, "o");
    String unused =
        run(
            command(
                "rm DIR/in.txt && echo replaced > DIR/in.txt",
                "del DIR\\in.txt && echo replaced> DIR\\in.txt"),
            inputs);

    assertThat(run(PRINT, inputs)).isEqualTo("in");
  }

  @Test
  public void inputThatPreviousSpawnDeleted_isLinkedAgain() throws Exception {
    write(IN, "in");
    write(OTHER, "other");
    ImmutableMap<String, String> inputs = ImmutableMap.of(IN, "a", OTHER, "o");
    String unused = run(command("rm -r DIR", "rmdir /s /q DIR"), inputs);

    assertThat(run(PRINT, inputs)).isEqualTo("in");
  }

  @Test
  public void cleanupSandboxBase_deletesStashedTrees() throws Exception {
    write(IN, "in");
    String unused = run(PRINT, ImmutableMap.of(IN, "a"));
    assertThat(sandboxBase.getChild("hardlink-sandbox").getDirectoryEntries()).isNotEmpty();

    runner.cleanupSandboxBase(sandboxBase, new SynchronousTreeDeleter());

    assertThat(sandboxBase.getDirectoryEntries()).isEmpty();
  }

  @Test
  public void cleanupSandboxBase_deletesCopiesOfInputs() throws Exception {
    write(IN, "in");
    String unused = run(PRINT, ImmutableMap.of(IN, "a"));
    // Where the runner copies inputs that can't be linked, which only a file system with a low
    // link limit makes it do.
    Path copy = runner.linkSourcesDirectory().getChild("0");
    copy.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(copy, UTF_8, "in");

    runner.cleanupSandboxBase(sandboxBase, new SynchronousTreeDeleter());

    assertThat(sandboxBase.getDirectoryEntries()).isEmpty();
  }

  @Test
  public void withoutReuseSandboxDirectories_treesAreDeleted() throws Exception {
    runtimeWrapper.addOptions("--noreuse_sandbox_directories");
    createRunner();
    write(IN, "in");
    String unused = run(PRINT, ImmutableMap.of(IN, "a"));

    assertThat(sandboxBase.getChild("hardlink-sandbox").getDirectoryEntries()).isEmpty();
  }

  @Test
  public void spawnWithoutPathMapping_isRejected() {
    assertThat(runner.canExec(new SpawnBuilder("tool").build())).isFalse();
  }

  @Test
  public void windowsSandbox_rejectsPathMappedSpawns() {
    WindowsSandboxedSpawnRunner windowsSandbox =
        new WindowsSandboxedSpawnRunner(
            commandEnvironment, Duration.ZERO, PathFragment.create("sandbox.exe"));

    assertThat(windowsSandbox.canExec(new SpawnBuilder("tool").build())).isTrue();
    assertThat(windowsSandbox.canExec(new SpawnBuilder("tool").setPathMapper(STRIP_CONFIG).build()))
        .isFalse();
  }
}
