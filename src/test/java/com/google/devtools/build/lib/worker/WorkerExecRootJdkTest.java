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
package com.google.devtools.build.lib.worker;

import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.sandbox.HardlinkSources;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxInputs;
import com.google.devtools.build.lib.sandbox.SandboxHelpers.SandboxOutputs;
import com.google.devtools.build.lib.sandbox.SynchronousTreeDeleter;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.OsUtils;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.util.FileSystems;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Runs a JDK staged in a {@link WorkerExecRoot} on the native file system from an external repo
 * that, like in the execroot, is a symlink (a junction on Windows) to the JDK.
 */
@RunWith(JUnit4.class)
public final class WorkerExecRootJdkTest {

  @Test
  public void stagedJdk_startsOnEveryRequest() throws Exception {
    FileSystem fs = FileSystems.getNativeFileSystem();
    Path javaHome = fs.getPath(System.getProperty("java.home").replace('\\', '/'));
    Path root = fs.getPath(TestUtils.tmpDir());
    Path repo = root.getRelative("execroot/_main/external/jdk");
    repo.getParentDirectory().createDirectoryAndParents();
    repo.createSymbolicLink(javaHome);
    Path workDir = root.getRelative("worker/execroot/_main");
    Map<PathFragment, Path> files = new HashMap<>();
    addFiles(repo, PathFragment.create("jdk"), files);
    SandboxInputs inputs = new SandboxInputs(files, ImmutableMap.of(), ImmutableMap.of());
    WorkerExecRoot workerExecRoot =
        new WorkerExecRoot(workDir, ImmutableList.of(), /* useInMemoryTracking= */ false);
    Path java = workDir.getRelative("jdk/bin/java" + OsUtils.executableExtension());

    for (int request = 0; request < 2; request++) {
      workerExecRoot.createFileSystem(
          files.keySet(),
          inputs,
          SandboxOutputs.getEmptyInstance(),
          new SynchronousTreeDeleter(),
          new HardlinkSources(root.getRelative("link_sources")));

      Process process =
          new ProcessBuilder(java.getPathString(), "-version").redirectErrorStream(true).start();
      String output = new String(process.getInputStream().readAllBytes(), UTF_8);
      assertWithMessage(output).that(process.waitFor()).isEqualTo(0);
    }
  }

  private static void addFiles(Path dir, PathFragment stagedDir, Map<PathFragment, Path> files)
      throws IOException {
    for (Path entry : dir.getDirectoryEntries()) {
      PathFragment staged = stagedDir.getChild(entry.getBaseName());
      if (entry.isDirectory()) {
        addFiles(entry, staged, files);
      } else {
        files.put(staged, entry);
      }
    }
  }
}
