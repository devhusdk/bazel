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
package com.google.devtools.build.lib.remote;

import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.IOException;
import javax.annotation.Nullable;

/**
 * A file system that may keep the contents of certain directory trees in memory, backed by remote
 * storage, and that supports materializing them to the local file system on demand.
 */
public interface LazyMaterializer {
  /**
   * Materializes the given external repository to the local file system if its contents are
   * currently only available in memory.
   *
   * <p>Does nothing if the repository is already backed by the local file system.
   *
   * @param requester a human-readable description of what requires the repository (e.g.
   *     "repository @@foo at defs.bzl:1:2"), which is shown in the progress bar while the
   *     repository is being materialized
   */
  void ensureMaterialized(RepositoryName repo, @Nullable String requester)
      throws IOException, InterruptedException;

  /** Returns the recorded file permissions, or the default for a path outside the overlay. */
  int getMaterializationPermissions(PathFragment path, int defaultPermissions) throws IOException;

  /**
   * Whether the file at the given path, once downloaded, may share its contents with a cache entry
   * through a hard link. Only true for a file of a repo whose contents are served from memory, as
   * its metadata never comes from the local file system, so that neither a change of the ctime of
   * the link nor its link count affects anything but the prefetcher. A repo that is materialized,
   * e.g. to be vendored and edited, gets copies.
   */
  boolean mayLinkRepoFile(PathFragment path);

  /**
   * Materializes the subtree rooted at the given path to the local file system if its contents are
   * currently only available in memory, together with the targets of any symlinks below it.
   *
   * <p>Does nothing if the subtree is already backed by the local file system.
   */
  void ensureSubtreeMaterialized(PathFragment path) throws IOException, InterruptedException;

  /**
   * Notes that a process other than Bazel may have changed the files below the given path, e.g. a
   * command that a repo rule executed, so that state derived from them is recomputed.
   */
  void notifyModifiedByOtherProcess(PathFragment path);
}
