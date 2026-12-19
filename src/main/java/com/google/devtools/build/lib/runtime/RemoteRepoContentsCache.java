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

package com.google.devtools.build.lib.runtime;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.skyframe.SkyFunction;
import java.io.IOException;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;

/** A remote cache for the contents of external repositories. */
public interface RemoteRepoContentsCache {
  /**
   * Adds a repository that has been fetched locally to the remote cache.
   *
   * @param movesToLocalCache whether the caller moves the repo into the local repo contents cache
   *     next, which requires all accesses to it to keep going to the native file system
   */
  void addToCache(
      RepositoryName repoName,
      Path fetchedRepoDir,
      Path fetchedRepoMarkerFile,
      String predeclaredInputHash,
      boolean movesToLocalCache,
      ExtendedEventHandler reporter)
      throws InterruptedException;

  /**
   * Keeps the hits of {@link #lookupCache} on the local disk, where other servers and output bases
   * find them. A stored hit can stand in for the lookup for as long as the remote cache guarantees
   * that the blobs it references stay available.
   */
  interface LocalHitStore {
    /**
     * Returns the stored hits for the given predeclared input hash by their key, the most recent
     * first.
     */
    ImmutableMap<String, byte[]> read(String predeclaredInputHash);

    /** Stores a hit, replacing an earlier one with the same key. */
    void write(String predeclaredInputHash, String key, byte[] hit) throws IOException;

    /**
     * Replaces the hit with the given key by the result of {@code update} for it, unless there is
     * no such hit or the result is null. A hit deleted before or during the update stays deleted.
     */
    void update(String predeclaredInputHash, String key, UnaryOperator<byte[]> update)
        throws IOException;

    /** Deletes the hit with the given key, if there is one. */
    void delete(String predeclaredInputHash, String key) throws IOException;
  }

  /**
   * Retrieves a repository from the remote cache if possible.
   *
   * <p>Callers have to check {@code env.valuesMissing()} after this method returns.
   *
   * @param localHits where hits are stored and looked up before asking the remote cache, or null
   * @return true if there was a cache hit and the repository has been fetched into the given
   *     directory.
   */
  boolean lookupCache(
      RepositoryName repoName,
      Path repoDir,
      String predeclaredInputHash,
      SkyFunction.Environment env,
      @Nullable LocalHitStore localHits)
      throws IOException, InterruptedException;

  /** Whether this command found the remote cache unreachable and stopped using it. */
  boolean isUnreachable();
}
