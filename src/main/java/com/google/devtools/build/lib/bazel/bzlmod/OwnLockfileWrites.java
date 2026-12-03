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

package com.google.devtools.build.lib.bazel.bzlmod;

import com.google.devtools.build.lib.bazel.bzlmod.BazelLockFileFunction.LockfileState;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.skyframe.SkyKey;
import javax.annotation.Nullable;

/**
 * Tracks this server's own writes to the lockfiles so that they don't invalidate Skyframe.
 *
 * <p>Every module extension depends on both lockfile values, so a changed lockfile marks most of
 * the graph as dirty. A lockfile written at the end of a command would thus make the next command
 * slow even though nothing changed that this server doesn't already know about. Instead, as long as
 * a lockfile is unchanged since this server wrote it, the state from before the write keeps being
 * injected as {@link BazelLockFileFunction#WORKSPACE_LOCKFILE_STATE} or {@link
 * BazelLockFileFunction#HIDDEN_LOCKFILE_STATE}, and the lockfile values in Skyframe keep their
 * contents from before the write. Readers of these values call {@link #currentContents} to get the
 * written contents, which are what reading the file would return.
 *
 * <p>Any other change to a lockfile changes its state, which drops the recorded write and
 * invalidates the lockfile value and its readers as usual.
 */
public final class OwnLockfileWrites {
  private final TrackedLockfile workspaceLockfile = new TrackedLockfile();
  private final TrackedLockfile hiddenLockfile = new TrackedLockfile();

  private TrackedLockfile get(SkyKey lockfileKey) {
    return lockfileKey.equals(BazelLockFileValue.HIDDEN_KEY) ? hiddenLockfile : workspaceLockfile;
  }

  /**
   * Returns the state to inject for the lockfile with the given key, located in the given directory.
   * Must be called before each command.
   */
  public LockfileState stateToInject(SkyKey lockfileKey, @Nullable Path lockfileRoot) {
    return get(lockfileKey).stateToInject(lockfileRoot);
  }

  /**
   * Returns the current contents of the lockfile with the given key, given the value of that key in
   * Skyframe.
   */
  public BazelLockFileValue currentContents(SkyKey lockfileKey, BazelLockFileValue skyframeValue) {
    return get(lockfileKey).currentContents(skyframeValue);
  }

  /**
   * Records that this server wrote the given contents to the lockfile with the given key, located
   * in the given directory, or failed to do so.
   */
  public void recordWrite(
      SkyKey lockfileKey, Path lockfileRoot, BazelLockFileValue written, boolean success) {
    get(lockfileKey).recordWrite(lockfileRoot, written, success);
  }

  // Synchronized since currentContents is called from Skyframe threads and recordWrite from the
  // threads that write the lockfiles in parallel. The two don't overlap in time.
  private static final class TrackedLockfile {
    @Nullable private LockfileState injectedState;
    @Nullable private LockfileState stateAfterOwnWrite;
    @Nullable private BazelLockFileValue ownWrite;

    synchronized LockfileState stateToInject(@Nullable Path lockfileRoot) {
      LockfileState state = LockfileState.read(lockfileRoot);
      if (injectedState == null || !state.equals(stateAfterOwnWrite)) {
        injectedState = state;
        stateAfterOwnWrite = null;
        ownWrite = null;
      }
      return injectedState;
    }

    synchronized BazelLockFileValue currentContents(BazelLockFileValue skyframeValue) {
      return ownWrite != null ? ownWrite : skyframeValue;
    }

    synchronized void recordWrite(
        Path lockfileRoot, BazelLockFileValue written, boolean success) {
      if (success) {
        stateAfterOwnWrite = LockfileState.read(lockfileRoot);
        ownWrite = written;
      } else {
        // The file may have been partially written, so its contents are unknown. The next
        // stateToInject injects whatever state it has now.
        stateAfterOwnWrite = null;
        ownWrite = null;
      }
    }
  }
}
