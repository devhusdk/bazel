// Copyright 2023 The Bazel Authors. All rights reserved.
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
//

package com.google.devtools.build.lib.bazel.bzlmod;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.LockfileMode;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.ProfilerTask;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.server.FailureDetails.ExternalDeps.Code;
import com.google.devtools.build.lib.skyframe.PrecomputedValue.Precomputed;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyFunctionException.Transience;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.gson.JsonSyntaxException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Reads the contents of the lockfiles into {@link BazelLockFileValue}s.
 *
 * <p>See {@link BazelLockFileValue} for more information.
 */
public class BazelLockFileFunction implements SkyFunction {

  public static final Precomputed<LockfileMode> LOCKFILE_MODE = new Precomputed<>("lockfile_mode");

  /** The state of the workspace lockfile, injected before each command. */
  public static final Precomputed<LockfileState> WORKSPACE_LOCKFILE_STATE =
      new Precomputed<>("workspace_lockfile_state");

  /** The state of the hidden lockfile in the output base, injected before each command. */
  public static final Precomputed<LockfileState> HIDDEN_LOCKFILE_STATE =
      new Precomputed<>("hidden_lockfile_state");

  /**
   * The on-disk state of a lockfile, used to detect changes to it.
   *
   * <p>The lockfile values depend on this instead of the lockfile's {@code FileValue} so that
   * Bazel's own writes to the lockfiles at the end of a command don't invalidate their dependents
   * on the next command: every module extension depends on the lockfiles, so such an invalidation
   * marks most of the graph as dirty. See {@link OwnLockfileWrites}.
   */
  public record LockfileState(long size, long lastModifiedTime, long lastChangeTime, long nodeId) {
    public static final LockfileState NONEXISTENT = new LockfileState(-1, -1, -1, -1);

    private static final AtomicLong statFailures = new AtomicLong();

    /** Reads the state of the lockfile in the given directory, which may be null. */
    public static LockfileState read(@Nullable Path root) {
      if (root == null) {
        return NONEXISTENT;
      }
      try {
        FileStatus status =
            root.getRelative(LabelConstants.MODULE_LOCKFILE_NAME).statIfFound(Symlinks.FOLLOW);
        if (status == null) {
          return NONEXISTENT;
        }
        return new LockfileState(
            status.getSize(),
            status.getLastModifiedTime(),
            status.getLastChangeTime(),
            status.getNodeId());
      } catch (IOException e) {
        // Return a state that differs from every other one so that the lockfile is read again,
        // which reports the error if it persists.
        return new LockfileState(-2, -2, -2, statFailures.incrementAndGet());
      }
    }
  }

  private static final Pattern LOCKFILE_VERSION_PATTERN =
      Pattern.compile("\"lockFileVersion\":\\s*(\\d+)");

  private static final Pattern POSSIBLE_MERGE_CONFLICT_PATTERN =
      Pattern.compile("<<<<<<<|=======|" + Pattern.quote("|||||||") + "|>>>>>>>");

  private final Path rootDirectory;
  private final Path outputBase;
  private final OwnLockfileWrites ownLockfileWrites;

  public BazelLockFileFunction(Path rootDirectory, Path outputBase) {
    this(rootDirectory, outputBase, new OwnLockfileWrites());
  }

  public BazelLockFileFunction(
      Path rootDirectory, Path outputBase, OwnLockfileWrites ownLockfileWrites) {
    this.rootDirectory = rootDirectory;
    this.outputBase = outputBase;
    this.ownLockfileWrites = ownLockfileWrites;
  }

  @Override
  @Nullable
  public SkyValue compute(SkyKey skyKey, Environment env)
      throws BazelLockfileFunctionException, InterruptedException {
    if (LOCKFILE_MODE.get(env) == LockfileMode.OFF) {
      return BazelLockFileValue.EMPTY_LOCKFILE;
    }

    boolean forHiddenLockfile = skyKey == BazelLockFileValue.HIDDEN_KEY;
    RootedPath lockfilePath =
        RootedPath.toRootedPath(
            Root.fromPath(forHiddenLockfile ? outputBase : rootDirectory),
            LabelConstants.MODULE_LOCKFILE_NAME);

    // Add dependency on the lockfile's state to recognize changes to it.
    if ((forHiddenLockfile ? HIDDEN_LOCKFILE_STATE : WORKSPACE_LOCKFILE_STATE).get(env) == null) {
      return null;
    }
    // While a write by this server is recorded, the injected state is the one from before the
    // write, but the file read below has the written contents. If the write is dropped, the file
    // must be read again even if it is back to the injected state, e.g. because this server
    // created it and it has since been deleted.
    if (!ownLockfileWrites.dependOnGenerationIfWritten(env, skyKey)) {
      return null;
    }

    try (SilentCloseable c =
        Profiler.instance()
            .profile(
                ProfilerTask.BZLMOD,
                forHiddenLockfile ? "parse hidden lockfile" : "parse lockfile")) {
      return getLockfileValue(
          lockfilePath, forHiddenLockfile ? LockfileMode.UPDATE : LOCKFILE_MODE.get(env));
    } catch (IOException
        | JsonSyntaxException
        | NullPointerException
        | IllegalArgumentException e) {
      if (forHiddenLockfile) {
        return BazelLockFileValue.EMPTY_LOCKFILE;
      }
      String actionSuffix;
      if (e.getMessage() != null
          && POSSIBLE_MERGE_CONFLICT_PATTERN.matcher(e.getMessage()).find()) {
        actionSuffix =
            " This looks like a merge conflict. See"
                + " https://bazel.build/external/lockfile#merge-conflicts for advice.";
      } else {
        actionSuffix = " Try deleting it and rerun the build.";
      }
      throw new BazelLockfileFunctionException(
          ExternalDepsException.withMessage(
              Code.BAD_LOCKFILE,
              "Failed to read and parse the MODULE.bazel.lock file with error: %s.%s",
              e.getMessage(),
              actionSuffix),
          Transience.PERSISTENT);
    }
  }

  public static BazelLockFileValue getLockfileValue(
      RootedPath lockfilePath, LockfileMode lockfileMode)
      throws IOException, BazelLockfileFunctionException {
    try {
      String json = FileSystemUtils.readContent(lockfilePath.asPath(), UTF_8);
      Matcher matcher = LOCKFILE_VERSION_PATTERN.matcher(json);
      int version = matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
      if (version == BazelLockFileValue.LOCK_FILE_VERSION) {
        BazelLockFileValue lockFileValue =
            GsonTypeAdapterUtil.LOCKFILE_GSON.fromJson(json, BazelLockFileValue.class);
        if (!isValidLockfile(lockFileValue)) {
          if (lockfileMode == LockfileMode.ERROR) {
            throw new BazelLockfileFunctionException(
                ExternalDepsException.withMessage(
                    Code.BAD_LOCKFILE,
                    "The version of MODULE.bazel.lock is not supported by this version of Bazel."
                        + " Please run `bazel mod deps --lockfile_mode=update` to update your"
                        + " lockfile."),
                Transience.PERSISTENT);
          }
          return BazelLockFileValue.EMPTY_LOCKFILE;
        }
        return lockFileValue;
      } else {
        // This is an old version, its information can't be used.
        if (lockfileMode == LockfileMode.ERROR) {
          throw new BazelLockfileFunctionException(
              ExternalDepsException.withMessage(
                  Code.BAD_LOCKFILE,
                  "The version of MODULE.bazel.lock is not supported by this version of Bazel."
                      + " Please run `bazel mod deps --lockfile_mode=update` to update your"
                      + " lockfile."),
              Transience.PERSISTENT);
        }
        return BazelLockFileValue.EMPTY_LOCKFILE;
      }
    } catch (FileNotFoundException e) {
      return BazelLockFileValue.EMPTY_LOCKFILE;
    }
  }

  private static boolean isValidLockfile(@Nullable BazelLockFileValue lockFileValue) {
    if (lockFileValue == null || lockFileValue.getModuleExtensions() == null) {
      return false;
    }
    for (var extensionMap : lockFileValue.getModuleExtensions().values()) {
      for (var extension : extensionMap.values()) {
        if (extension.getGeneratedRepoSpecs() == null) {
          return false;
        }
        for (var repoSpec : extension.getGeneratedRepoSpecs().values()) {
          if (repoSpec.repoRuleId() == null) {
            return false;
          }
        }
      }
    }
    return true;
  }

  static final class BazelLockfileFunctionException extends SkyFunctionException {

    BazelLockfileFunctionException(ExternalDepsException cause, Transience transience) {
      super(cause, transience);
    }
  }
}
