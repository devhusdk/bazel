// Copyright 2025 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.skyframe;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.vfs.Path;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Tests globs in external repositories, where a glob only looks up a directory as a package if it
 * has a BUILD file.
 */
@RunWith(TestParameterInjector.class)
public final class ExternalRepositoryGlobIntegrationTest extends BuildIntegrationTestCase {

  @Before
  public void writeRepository() throws Exception {
    write(
        "MODULE.bazel",
        """
        bazel_dep(name = "ext")
        local_path_override(
            module_name = "ext",
            path = "ext",
        )
        """);
    write("ext/MODULE.bazel", "module(name = 'ext')");
    write("ext/BUILD", "filegroup(name = 'files', srcs = glob(['dir/**']))");
    write("ext/dir/a.txt");
    write("ext/dir/plain/b.txt");
    write("ext/dir/sub/BUILD");
    write("ext/dir/sub/c.txt");
  }

  @Test
  public void deletedPackagesChanged() throws Exception {
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");

    addOptions("--deleted_packages=@@ext+//dir/sub");
    assertThat(globbedFiles())
        .containsExactly("dir/a.txt", "dir/plain/b.txt", "dir/sub/BUILD", "dir/sub/c.txt");

    setupOptions();
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");
  }

  @Test
  public void ignoredDirectoriesChanged() throws Exception {
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");

    Path repoFile = write("ext/REPO.bazel", "ignore_directories(['dir/plain', 'dir/sub'])");
    assertThat(globbedFiles()).containsExactly("dir/a.txt");

    // Only becomes visible to the glob once the directory is no longer ignored.
    write("ext/dir/plain/BUILD");
    repoFile.delete();
    assertThat(globbedFiles()).containsExactly("dir/a.txt");

    getWorkspace().getRelative("ext/dir/plain/BUILD").delete();
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");
  }

  @Test
  public void buildFileReplacedByDirectory() throws Exception {
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");

    Path buildFile = getWorkspace().getRelative("ext/dir/sub/BUILD");
    buildFile.delete();
    write("ext/dir/sub/BUILD/d.txt");
    assertThat(globbedFiles())
        .containsExactly("dir/a.txt", "dir/plain/b.txt", "dir/sub/BUILD/d.txt", "dir/sub/c.txt");

    buildFile.deleteTree();
    write("ext/dir/sub/BUILD");
    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");
  }

  /**
   * The flag drops the FILE_STATE nodes of BUILD files once the package lookup of the subpackage
   * has evaluated their FILE nodes. Only FILE nodes may miss them, so Bazel would crash if the glob
   * were a GLOB or GLOBS node here. It is not, because the flag needs --notrack_incremental_state.
   */
  @Test
  public void heuristicallyDropNodes(@TestParameter boolean rewindLostInputs) throws Exception {
    addOptions(
        "--notrack_incremental_state",
        "--nokeep_state_after_build",
        "--heuristically_drop_nodes",
        // Selects the GraphInconsistencyReceiver.
        "--rewind_lost_inputs=" + rewindLostInputs);
    // A local repository is a symlink, and the file states below it belong to the target of the
    // symlink. Nothing evaluates the FILE nodes there, so none of these file states is dropped.
    write("BUILD");
    write(
        "MODULE.bazel",
        """
        ext = use_repo_rule("//:ext.bzl", "ext")
        ext(name = "ext")
        """);
    write(
        "ext.bzl",
        """
        def _ext_impl(rctx):
            rctx.file("BUILD", "filegroup(name = 'files', srcs = glob(['dir/**']))")
            rctx.file("dir/a.txt")
            rctx.file("dir/plain/b.txt")
            rctx.file("dir/sub/BUILD")
            rctx.file("dir/sub/c.txt")

        ext = repository_rule(implementation = _ext_impl)
        """);

    assertThat(globbedFiles()).containsExactly("dir/a.txt", "dir/plain/b.txt");
  }

  private ImmutableList<String> globbedFiles() throws Exception {
    buildTarget("@ext//:files");
    return getConfiguredTarget("@ext//:files")
        .getProvider(FileProvider.class)
        .getFilesToBuild()
        .toList()
        .stream()
        .map(artifact -> artifact.getOwnerLabel().getName())
        .collect(toImmutableList());
  }
}
