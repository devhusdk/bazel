// Copyright 2019 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.bazel.repository;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Preconditions;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.bazel.bzlmod.NonRegistryOverride;
import com.google.devtools.build.lib.bazel.bzlmod.VendorFileValue;
import com.google.devtools.build.lib.bazel.repository.RepositoryFunctionException.AlreadyReportedRepositoryAccessException;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.RequireRepoExtensionMetadataMode;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.CandidateRepo;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache.LinkedEntry;
import com.google.devtools.build.lib.bazel.repository.downloader.DownloadManager;
import com.google.devtools.build.lib.bazel.repository.starlark.NeedsSkyframeRestartException;
import com.google.devtools.build.lib.bazel.repository.starlark.RepoMetadata;
import com.google.devtools.build.lib.bazel.repository.starlark.RepoMetadata.Reproducibility;
import com.google.devtools.build.lib.bazel.repository.starlark.StarlarkRepositoryContext;
import com.google.devtools.build.lib.bazel.repository.starlark.StarlarkRepositoryDefinitionLocationEvent;
import com.google.devtools.build.lib.cmdline.LabelConstants;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.cmdline.StarlarkThreadContext;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.ProfilerTask;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.repository.RepoContentsMovedEvent;
import com.google.devtools.build.lib.repository.RepositoryFailedEvent;
import com.google.devtools.build.lib.repository.RepositoryFetchProgress;
import com.google.devtools.build.lib.rules.repository.RepoRecordedInput;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue.Failure;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue.Success;
import com.google.devtools.build.lib.runtime.ProcessWrapper;
import com.google.devtools.build.lib.runtime.RemoteRepoContentsCache;
import com.google.devtools.build.lib.runtime.RepositoryRemoteExecutor;
import com.google.devtools.build.lib.skyframe.AlreadyReportedException;
import com.google.devtools.build.lib.skyframe.IgnoredSubdirectoriesValue;
import com.google.devtools.build.lib.skyframe.PrecomputedValue;
import com.google.devtools.build.lib.skyframe.RepoEnvironmentFunction;
import com.google.devtools.build.lib.skyframe.RepositoryMappingValue;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException.Transience;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.WorkerSkyKeyComputeState;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import net.starlark.java.eval.Dict;
import net.starlark.java.eval.EvalException;
import net.starlark.java.eval.Mutability;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkCallable;
import net.starlark.java.eval.StarlarkSemantics;
import net.starlark.java.eval.StarlarkThread;
import net.starlark.java.eval.SymbolGenerator;

/** A {@link SkyFunction} that fetches the given repository. */
public final class RepositoryFetchFunction implements SkyFunction {

  private final BlazeDirectories directories;
  private final LocalRepoContentsCache repoContentsCache;
  private final Supplier<ImmutableMap<String, String>> repoEnvSupplier;
  private final Supplier<ImmutableMap<String, String>> nonstrictRepoEnvSupplier;

  /** The directory with the contents of each repo when this server last set it up. */
  private final ConcurrentHashMap<RepositoryName, PathFragment> contentsOfRepo =
      new ConcurrentHashMap<>();

  private double timeoutScaling = 1.0;
  @Nullable private DownloadManager downloadManager;
  @Nullable private ProcessWrapper processWrapper = null;
  @Nullable private RepositoryRemoteExecutor repositoryRemoteExecutor;
  @Nullable private RemoteRepoContentsCache remoteRepoContentsCache;
  @Nullable private SyscallCache syscallCache;

  public RepositoryFetchFunction(
      Supplier<ImmutableMap<String, String>> repoEnvSupplier,
      Supplier<ImmutableMap<String, String>> nonstrictRepoEnvSupplier,
      BlazeDirectories directories,
      LocalRepoContentsCache repoContentsCache) {
    this.repoEnvSupplier = repoEnvSupplier;
    this.nonstrictRepoEnvSupplier = nonstrictRepoEnvSupplier;
    this.directories = directories;
    this.repoContentsCache = repoContentsCache;
  }

  public void setTimeoutScaling(double timeoutScaling) {
    this.timeoutScaling = timeoutScaling;
  }

  public void setDownloadManager(DownloadManager downloadManager) {
    this.downloadManager = downloadManager;
  }

  public void setProcessWrapper(@Nullable ProcessWrapper processWrapper) {
    this.processWrapper = processWrapper;
  }

  public void setSyscallCache(SyscallCache syscallCache) {
    this.syscallCache = checkNotNull(syscallCache);
  }

  public void setRepositoryRemoteExecutor(RepositoryRemoteExecutor repositoryRemoteExecutor) {
    this.repositoryRemoteExecutor = repositoryRemoteExecutor;
  }

  public void setRemoteRepoContentsCache(RemoteRepoContentsCache remoteRepoContentsCache) {
    this.remoteRepoContentsCache = remoteRepoContentsCache;
  }

  @Nullable
  @Override
  public SkyValue compute(SkyKey skyKey, Environment env)
      throws InterruptedException, RepositoryFunctionException {
    StarlarkSemantics starlarkSemantics = PrecomputedValue.STARLARK_SEMANTICS.get(env);
    if (starlarkSemantics == null) {
      return null;
    }

    RepositoryName repositoryName = (RepositoryName) skyKey.argument();
    if (!repositoryName.isVisible()) {
      return new Failure(
          String.format(
              "No repository visible as '@%s' from %s",
              repositoryName.getName(), repositoryName.getContextRepoDisplayString()));
    }

    try (SilentCloseable c =
        Profiler.instance().profile(ProfilerTask.REPOSITORY_FETCH, repositoryName.toString())) {
      Path repoRoot =
          RepositoryUtils.getExternalRepositoryDirectory(directories)
              .getRelative(repositoryName.getName());

      RepoDefinition repoDefinition;
      switch ((RepoDefinitionValue) env.getValue(RepoDefinitionValue.key(repositoryName))) {
        case null -> {
          return null;
        }
        case RepoDefinitionValue.NotFound() -> {
          return new Failure(String.format("Repository '%s' is not defined", repositoryName));
        }
        case RepoDefinitionValue.RepoOverride(PathFragment repoPath) -> {
          repoContentsCache.forgetLink(repositoryName.getName());
          return reportMovedContents(
              setupOverride(repoPath, env, repoRoot, repositoryName),
              repositoryName,
              repoRoot,
              env.getListener());
        }
        case RepoDefinitionValue.Found(RepoDefinition rd) -> {
          repoDefinition = rd;
        }
      }

      // See below (the `catch CancellationException` clause) for why there's a `while` loop here.
      while (true) {
        var state = env.getState(WorkerSkyKeyComputeState<RepositoryDirectoryValue>::new);
        try {
          return state.startOrContinueWork(
              env,
              "starlark-repository-" + repositoryName.getName(),
              (workerEnv) ->
                  reportMovedContents(
                      computeInternal(
                          workerEnv, repositoryName, starlarkSemantics, repoRoot, repoDefinition),
                      repositoryName,
                      repoRoot,
                      workerEnv.getListener()));
        } catch (ExecutionException e) {
          Throwables.throwIfInstanceOf(e.getCause(), RepositoryFunctionException.class);
          Throwables.throwIfInstanceOf(e.getCause(), InterruptedException.class);
          Throwables.throwIfUnchecked(e.getCause());
          throw new IllegalStateException(
              "unexpected exception type: " + e.getCause().getClass(), e.getCause());
        } catch (CancellationException e) {
          // This can only happen if the state object was invalidated due to memory pressure, in
          // which case we can simply reattempt the fetch. Show a message and continue into the next
          // `while` iteration.
          env.getListener()
              .post(
                  RepositoryFetchProgress.ongoing(
                      repositoryName, "fetch interrupted due to memory pressure; restarting."));
        }
      }
    }
  }

  /**
   * Posts a {@link RepoContentsMovedEvent} if the repo has been set up and its contents are in
   * another directory than the last time. Also forgets what the repo linked in an earlier server.
   *
   * @param value the result of setting up the repo, which this returns
   */
  @Nullable
  private RepositoryDirectoryValue reportMovedContents(
      @Nullable RepositoryDirectoryValue value,
      RepositoryName repositoryName,
      Path repoRoot,
      ExtendedEventHandler listener)
      throws InterruptedException {
    if (!(value instanceof Success)) {
      return value;
    }
    repoContentsCache.forgetLinkOnDisk(repositoryName.getName());
    PathFragment contents;
    try {
      contents = repoRoot.readSymbolicLink();
    } catch (IOException e) {
      // Not a symlink, so the contents are in place.
      contents = repoRoot.asFragment();
    }
    PathFragment previousContents = contentsOfRepo.put(repositoryName, contents);
    if (previousContents != null && !previousContents.equals(contents)) {
      listener.post(new RepoContentsMovedEvent(repositoryName));
    }
    return value;
  }

  /**
   * The actual SkyFunction logic, run in a worker thread. Note that, although the worker thread
   * never sees Skyframe restarts, {@code env.valuesMissing()} can still be true due to deps in
   * error. So this function still needs to return {@code null} when appropriate. See Javadoc of
   * {@link com.google.devtools.build.skyframe.WorkerSkyFunctionEnvironment} for more information.
   */
  @Nullable
  private RepositoryDirectoryValue computeInternal(
      Environment env,
      RepositoryName repositoryName,
      StarlarkSemantics starlarkSemantics,
      Path repoRoot,
      RepoDefinition repoDefinition)
      throws InterruptedException, RepositoryFunctionException {
    // The paths below that set up the repo from the contents cache record the entry again.
    repoContentsCache.forgetLink(repositoryName.getName());
    var digestWriter =
        DigestWriter.create(env, directories, repositoryName, repoDefinition, starlarkSemantics);
    if (digestWriter == null) {
      return null;
    }

    var fetchReasons = new ArrayList<String>();
    boolean excludeRepoFromVendoring = true;
    if (RepositoryDirectoryValue.VENDOR_DIRECTORY.get(env).isPresent()) { // If vendor mode is on
      VendorFileValue vendorFile = (VendorFileValue) env.getValue(VendorFileValue.KEY);
      if (env.valuesMissing()) {
        return null;
      }
      boolean excludeRepoByDefault = isRepoExcludedFromVendoringByDefault(repoDefinition);
      if (!excludeRepoByDefault && !vendorFile.ignoredRepos().contains(repositoryName)) {
        RepositoryDirectoryValue repositoryDirectoryValue =
            tryGettingValueUsingVendoredRepo(
                env, repoRoot, repositoryName, digestWriter, vendorFile, fetchReasons);
        if (env.valuesMissing()) {
          return null;
        }
        if (repositoryDirectoryValue != null) {
          return repositoryDirectoryValue;
        }
      }
      excludeRepoFromVendoring =
          excludeRepoByDefault
              || vendorFile.ignoredRepos().contains(repositoryName)
              || vendorFile.pinnedRepos().contains(repositoryName);
    }

    Optional<String> ignoreCachedContentsReason =
        getIgnoreCachedRepoContentsReason(env, repoDefinition);
    if (ignoreCachedContentsReason.isPresent()) {
      fetchReasons.add(ignoreCachedContentsReason.get());
    } else {
      // Make sure marker file is up-to-date; correctly describes the current repository state
      Optional<String> outdatedReason = digestWriter.areRepositoryAndMarkerFileConsistent(env);
      // An up-to-date repo from the repo contents cache that may not be read-only as requested, or
      // vice versa, is set up again: a matching entry is looked up or fetched instead.
      if (outdatedReason.isEmpty()
          && repoContentsCache.isEnabled()
          && repoContentsCache.isLinkedToEntryWithOtherReadOnlySetting(
              repoRoot, digestWriter.predeclaredInputHash)) {
        outdatedReason =
            Optional.of("--experimental_repo_contents_cache_read_only changed since it was set up");
      }
      // A repo that links to a cache entry that is gone, or that is in the layout of older Bazel
      // versions, is set up again.
      if (outdatedReason.isEmpty()
          && repoContentsCache.useLinkedEntry(repositoryName.getName(), repoRoot)
              != LinkedEntry.USABLE) {
        outdatedReason =
            Optional.of("repo links to a repo contents cache entry that can't be used");
      }
      if (outdatedReason.isEmpty()) {
        return new Success(Root.fromPath(repoRoot), excludeRepoFromVendoring);
      }
      if (env.valuesMissing()) {
        return null;
      }
      fetchReasons.add(outdatedReason.get());

      // Then check if the local repo contents cache has this.
      if (repoContentsCache.isEnabled()) {
        ImmutableList<CandidateRepo> candidateRepos =
            repoContentsCache.getCandidateRepos(digestWriter.predeclaredInputHash);
        // Many candidates can be outdated for the same reason.
        var missReasons = new LinkedHashSet<String>();
        for (CandidateRepo candidate : candidateRepos) {
          Optional<String> unusableReason = repoContentsCache.useEntry(candidate);
          if (unusableReason.isPresent()) {
            missReasons.add(unusableReason.get());
            continue;
          }
          Optional<String> candidateOutdatedReason =
              digestWriter.areRepositoryAndMarkerFileConsistent(
                  env, candidate.recordedInputsFile());
          if (candidateOutdatedReason.isEmpty()) {
            // The recorded inputs file of an entry can outlive its contents directory, for example
            // if another process deleted it. Treat such an entry as a miss instead of failing.
            Boolean contentsDirExists = isDirectory(env, candidate.contentsDir());
            if (contentsDirExists == null) {
              return null;
            }
            if (!contentsDirExists) {
              missReasons.add("the contents of an entry are missing");
              continue;
            }
            if (setupOverride(candidate.contentsDir().asFragment(), env, repoRoot, repositoryName)
                == null) {
              return null;
            }
            repoContentsCache.recordHit(repositoryName.getName(), candidate);
            return new Success(Root.fromPath(repoRoot), excludeRepoFromVendoring);
          }
          if (env.valuesMissing()) {
            return null;
          }
          missReasons.add(candidateOutdatedReason.get());
        }
        if (missReasons.isEmpty()) {
          missReasons.add("no entry for the current " + digestWriter.predeclaredInputs);
        }
        // The marker file of a repo in this cache is stored in the cache. Without a marker file in
        // the output base, only the cache knows whether the repo has been fetched before.
        fetchReasons.remove(DigestWriter.NOT_FETCHED_YET);
        fetchReasons.add("local repo contents cache: " + String.join(", ", missReasons));
      }

      if (remoteRepoContentsCache != null) {
        try {
          boolean cacheHit =
              remoteRepoContentsCache.lookupCache(
                  repositoryName,
                  repoRoot,
                  digestWriter.predeclaredInputHash,
                  digestWriter.predeclaredInputs,
                  env);
          if (env.valuesMissing()) {
            return null;
          }
          if (cacheHit) {
            if (repoContentsCache.isEnabled()) {
              repoContentsCache.recordRemoteHit(
                  repositoryName.getName(), digestWriter.predeclaredInputHash);
            }
            return new Success(Root.fromPath(repoRoot), excludeRepoFromVendoring);
          }
        } catch (IOException e) {
          env.getListener()
              .handle(
                  Event.warn(
                      "Remote repo contents cache lookup failed for %s: %s"
                          .formatted(repositoryName, e.getMessage())));
        }
      }
    }

    /* At this point: This is a force fetch, a local repository, OR The repository cache is old or
    didn't exist. In any of those cases, we initiate the fetching process UNLESS this is offline
    mode (fetching is disabled) */
    if (!RepositoryDirectoryValue.FETCH_DISABLED.get(env)) {
      // Fetching a repository is a long-running operation that can easily be interrupted. If it
      // is and the marker file exists on disk, a new call of this method may treat this
      // repository as valid even though it is in an inconsistent state. Clear the marker file and
      // only recreate it after fetching is done to prevent this scenario.
      DigestWriter.clearMarkerFile(directories, repositoryName);
      repoContentsCache.forgetRemoteHit(repositoryName.getName());
      // Fetching replaces the state that explains why it was necessary, so that a later command
      // can't find out. The profile is written by default and keeps the reason.
      logFetchEvent("Fetching %s: %s".formatted(repositoryName, String.join("; ", fetchReasons)));
      // The fetch replaces what the repo links to, so the check below may delete that.
      repoContentsCache.forgetLinkOnDisk(repositoryName.getName());
      // Downloads check this too, but a repo rule can also write much without one, for example by
      // cloning a Git repository.
      repoContentsCache.freeSpaceDuringCommand();
      FetchResult result = fetchAndHandleEvents(repoDefinition, repoRoot, env, repositoryName);
      if (result == null) {
        return null;
      }
      digestWriter.writeMarkerFile(result.recordedInputValues());
      boolean uploadEnabled =
          remoteRepoContentsCache != null && remoteRepoContentsCache.isUploadEnabled(repoRoot);
      boolean contentsCacheEnabled = repoContentsCache.isEnabled() || uploadEnabled;
      if (repoDefinition.repoRule().local()) {
        if (contentsCacheEnabled) {
          logFetchEvent("Not caching %s: the repo rule is local".formatted(repositoryName));
        }
      } else if (result.reproducible() != Reproducibility.YES) {
        if (contentsCacheEnabled) {
          logFetchEvent(
              "Not caching %s: the repo rule didn't return repo_metadata(reproducible = True)"
                  .formatted(repositoryName));
        }
      } else {
        // This repo may be eligible for the local and remote repo contents cache.
        // Replant symlinks before caching to convert absolute symlinks relative if possible, which
        // can make more repos eligible.
        Path externalRepoRoot = RepositoryUtils.getExternalRepositoryDirectory(directories);
        RepositoryUtils.ReplantSymlinksResult replantSymlinksResult;
        try {
          replantSymlinksResult =
              RepositoryUtils.replantSymlinks(
                  repoRoot,
                  directories.getWorkspace(),
                  externalRepoRoot,
                  PathFragment.EMPTY_FRAGMENT,
                  // The local repo contents cache can't handle any cross-repo symlinks and while
                  // the remote repo contents cache could in theory handle main repo symlinks, this
                  // would add a lot of complexity for little gain (local files are always
                  // available).
                  /* replantSymlinksIntoMainRepo= */ false);
        } catch (IOException e) {
          throw new RepositoryFunctionException(
              new IOException(
                  "error replanting symlinks in repo %s before caching: %s"
                      .formatted(repositoryName, e.getMessage()),
                  e),
              Transience.TRANSIENT);
        }
        // Move the repo into the local repo contents cache before uploading it to the remote one:
        // the upload makes the repo's directory under the external root served from memory, which
        // would turn the move into a copy.
        CandidateRepo cacheEntry = null;
        Path uploadDir = repoRoot;
        if (repoContentsCache.isEnabled() && replantSymlinksResult.safeForLocalCache()) {
          try {
            // Another server may have added the same repo since the lookup above. A forced fetch
            // always adds what it fetched.
            if (ignoreCachedContentsReason.isEmpty()) {
              cacheEntry =
                  repoContentsCache.useIdenticalEntry(
                      repoRoot, digestWriter.markerPath, digestWriter.predeclaredInputHash);
            }
            if (cacheEntry == null) {
              cacheEntry =
                  repoContentsCache.moveToCache(
                      repositoryName.getName(),
                      repoRoot,
                      digestWriter.markerPath,
                      digestWriter.predeclaredInputHash,
                      env.getListener());
            }
            // An entry that another server added can link contents that entries share. The remote
            // cache must get these and not the link.
            uploadDir = cacheEntry.contentsDir().resolveSymbolicLinks();
          } catch (IOException e) {
            throw new RepositoryFunctionException(
                new IOException(
                    "error moving repo %s into the repo contents cache: %s"
                        .formatted(repositoryName, e.getMessage()),
                    e),
                Transience.TRANSIENT);
          }
          // Replaces an entry that an earlier hit of a query recorded for this repo.
          repoContentsCache.recordHit(repositoryName.getName(), cacheEntry);
        }
        if (remoteRepoContentsCache != null) {
          if (replantSymlinksResult.safeForRemoteCache()) {
            // If the repo has been moved into the local repo contents cache, upload it from there.
            remoteRepoContentsCache.addToCache(
                repositoryName,
                uploadDir,
                cacheEntry != null ? cacheEntry.recordedInputsFile() : digestWriter.markerPath,
                digestWriter.predeclaredInputHash,
                env.getListener());
          } else if (uploadEnabled) {
            logFetchEvent(
                "Not caching %s remotely: %s"
                    .formatted(repositoryName, replantSymlinksResult.remoteCacheObstacle().get()));
          }
        }
        if (cacheEntry != null) {
          Path cachedRepoDir = cacheEntry.contentsDir();
          RootedPath cachedRepoDirRootedPath =
              RootedPath.toRootedPath(
                  Root.absoluteRoot(cachedRepoDir.getFileSystem()), cachedRepoDir);
          // Don't forget to register a FileValue on the cache repo dir, so that we know to
          // refetch if the cache entry gets GC'd from under us or the entire cache is deleted.
          // The FileValue also depends on the parent directories of the entry, which is only safe
          // since those in the repo contents cache are never invalidated and thus can't be locked
          // in as non-existent before a refetch recreates them, see
          // ExternalFilesHelper.FileType.REPO_CONTENTS_CACHE_DIRS.
          if (env.getValue(FileValue.key(cachedRepoDirRootedPath)) == null) {
            return null;
          }
        } else if (repoContentsCache.isEnabled()) {
          logFetchEvent(
              "Not caching %s locally: %s"
                  .formatted(repositoryName, replantSymlinksResult.localCacheObstacle().get()));
        }
      }
      return new Success(Root.fromPath(repoRoot), excludeRepoFromVendoring);
    }

    boolean repoRootExists;
    try {
      repoRootExists = repoRoot.exists();
    } catch (IOException e) {
      throw new RepositoryFunctionException(
          new IOException(
              "error checking whether repository root %s exists: %s"
                  .formatted(repoRoot, e.getMessage()),
              e),
          Transience.TRANSIENT);
    }

    // A repo that links to a cache entry that is gone can't be used. One that links to an entry in
    // the layout of older Bazel versions is used like any other repo that isn't up-to-date.
    if (!repoRootExists
        || !repoContentsCache.useLinkedEntryWithoutFetching(repositoryName.getName(), repoRoot)) {
      // The repository isn't on the file system, there is nothing we can do.
      throw new RepositoryFunctionException(
          new IOException(
              "to fix, run\n\tbazel fetch //...\nExternal repository "
                  + repositoryName
                  + " not found and fetching repositories is disabled."),
          Transience.TRANSIENT);
    }

    // Try to build with whatever is on the file system and emit a warning.
    env.getListener()
        .handle(
            Event.warn(
                String.format(
                    "External repository '%s' is not up-to-date and fetching is disabled. To"
                        + " update, run the build without the '--nofetch' command line option.",
                    repositoryName)));

    return new Success(Root.fromPath(repoRoot), excludeRepoFromVendoring);
  }

  @Nullable
  private RepositoryDirectoryValue tryGettingValueUsingVendoredRepo(
      Environment env,
      Path repoRoot,
      RepositoryName repositoryName,
      DigestWriter digestWriter,
      VendorFileValue vendorFile,
      List<String> fetchReasons)
      throws RepositoryFunctionException, InterruptedException {
    Path vendorPath = RepositoryDirectoryValue.VENDOR_DIRECTORY.get(env).get();
    Path vendorRepoPath = vendorPath.getRelative(repositoryName.getName());

    boolean vendorRepoExists;
    try {
      vendorRepoExists = vendorRepoPath.exists();
    } catch (IOException e) {
      throw new RepositoryFunctionException(
          new IOException(
              "error checking whether vendored repo %s exists: %s"
                  .formatted(vendorRepoPath, e.getMessage()),
              e),
          Transience.TRANSIENT);
    }

    if (vendorRepoExists) {
      Path vendorMarker = vendorPath.getChild(repositoryName.getMarkerFileName());
      if (vendorFile.pinnedRepos().contains(repositoryName)) {
        // pinned repos are used as they are without checking their marker file
        try {
          // delete the marker as it may become out-of-date while it's pinned (old version or
          // manual changes)
          vendorMarker.delete();
        } catch (IOException e) {
          throw new RepositoryFunctionException(e, Transience.TRANSIENT);
        }
        return setupOverride(vendorRepoPath.asFragment(), env, repoRoot, repositoryName);
      }

      Optional<String> vendoredRepoOutOfDateReason =
          digestWriter.areRepositoryAndMarkerFileConsistent(env, vendorMarker);
      if (env.valuesMissing()) {
        return null;
      }
      // If our repo is up-to-date, or this is an offline build (--nofetch), then the vendored repo
      // is used.
      if (vendoredRepoOutOfDateReason.isEmpty()
          || (!RepositoryDirectoryValue.IS_VENDOR_COMMAND.get(env)
              && RepositoryDirectoryValue.FETCH_DISABLED.get(env))) {
        if (vendoredRepoOutOfDateReason.isPresent()) {
          env.getListener()
              .handle(
                  Event.warn(
                      String.format(
                          "Vendored repository '%s' is out-of-date (%s) and fetching is disabled."
                              + " Run build without the '--nofetch' option or run"
                              + " the bazel vendor command to update it",
                          repositoryName.getName(), vendoredRepoOutOfDateReason.get())));
        }
        return setupOverride(vendorRepoPath.asFragment(), env, repoRoot, repositoryName);
      } else if (!RepositoryDirectoryValue.IS_VENDOR_COMMAND
          .get(env)
          .booleanValue()) { // build command & fetch enabled
        // We will continue fetching but warn the user that we are not using the vendored repo
        env.getListener()
            .handle(
                Event.warn(
                    String.format(
                        "Vendored repository '%s' is out-of-date (%s). The up-to-date version will"
                            + " be fetched into the external cache and used. To update the repo"
                            + " in the vendor directory, run the bazel vendor command",
                        repositoryName.getName(), vendoredRepoOutOfDateReason.get())));
      }
      fetchReasons.add("vendored repo is out-of-date: " + vendoredRepoOutOfDateReason.get());
    } else if (vendorFile.pinnedRepos().contains(repositoryName)) {
      throw new RepositoryFunctionException(
          new IOException(
              "Pinned repository "
                  + repositoryName.getName()
                  + " not found under the vendor directory"),
          Transience.PERSISTENT);
    } else if (RepositoryDirectoryValue.FETCH_DISABLED.get(env)) {
      // repo not vendored & fetching is disabled (--nofetch)
      throw new RepositoryFunctionException(
          new IOException(
              "Vendored repository "
                  + repositoryName.getName()
                  + " not found under the vendor directory and fetching is disabled."
                  + " To fix, run the bazel vendor command or build without the '--nofetch'"),
          Transience.TRANSIENT);
    }
    return null;
  }

  /** Adds an event to the profile that explains a decision about fetching or caching a repo. */
  private static void logFetchEvent(String description) {
    Profiler.instance().logEvent(ProfilerTask.REPOSITORY_FETCH, description);
  }

  /**
   * Returns why cached repo contents (either the one in {@code $outputBase/external} or any
   * matching entry in the repo contents cache) must not be used, or empty if they can be.
   */
  private Optional<String> getIgnoreCachedRepoContentsReason(
      Environment env, RepoDefinition repoDefinition) throws InterruptedException {
    /* If fetching is enabled & this is a local repo: do NOT use cache!
     * Local repository are generally fast and do not rely on non-local data, making caching them
     * across server instances impractical. */
    if (!RepositoryDirectoryValue.FETCH_DISABLED.get(env) && repoDefinition.repoRule().local()) {
      return Optional.of("the repo rule is local");
    }

    /* For the non-local repositories, do NOT use cache if:
     * 1) Force fetch is enabled (bazel sync, or bazel fetch --force), OR
     * 2) Force fetch configure is enabled (bazel sync --configure) */
    if (!RepositoryDirectoryValue.FORCE_FETCH.get(env).isEmpty()) {
      return Optional.of("the command forces a fetch");
    }
    if (repoDefinition.repoRule().configure()
        && !RepositoryDirectoryValue.FORCE_FETCH_CONFIGURE.get(env).isEmpty()) {
      return Optional.of("the command forces a fetch of configure repos");
    }

    return Optional.empty();
  }

  private boolean isRepoExcludedFromVendoringByDefault(RepoDefinition repoDefinition) {
    return repoDefinition.repoRule().local() || repoDefinition.repoRule().configure();
  }

  @Nullable
  private FetchResult fetchAndHandleEvents(
      RepoDefinition repoDefinition, Path repoRoot, Environment env, RepositoryName repoName)
      throws InterruptedException, RepositoryFunctionException {
    env.getListener().post(RepositoryFetchProgress.ongoing(repoName, "starting"));

    FetchResult result;
    try {
      result = fetch(repoDefinition, repoRoot, env, repoName);
    } catch (RepositoryFunctionException e) {
      // Upon an exceptional exit, the fetching of that repository is over as well.
      env.getListener().post(RepositoryFetchProgress.finished(repoName));
      env.getListener().post(new RepositoryFailedEvent(repoName, e.getMessage()));

      if (e.getCause() instanceof AlreadyReportedException) {
        throw e;
      }
      env.getListener()
          .handle(
              Event.error(String.format("fetching %s: %s", repoDefinition.name(), e.getMessage())));

      // Rewrap the underlying exception to signal callers not to re-report this error.
      throw new RepositoryFunctionException(
          new AlreadyReportedRepositoryAccessException(e.getCause()),
          e.isTransient() ? Transience.TRANSIENT : Transience.PERSISTENT);
    }

    if (env.valuesMissing()) {
      return null;
    }
    env.getListener().post(RepositoryFetchProgress.finished(repoName));
    return Preconditions.checkNotNull(result);
  }

  private static void setupRepoRoot(Path repoRoot) throws RepositoryFunctionException {
    try {
      repoRoot.deleteTree();
      Preconditions.checkNotNull(repoRoot.getParentDirectory()).createDirectoryAndParents();
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }
  }

  /**
   * The result of the {@link #fetch} method.
   *
   * @param recordedInputValues Any recorded inputs (and their values) encountered during the fetch
   *     of the repo. Changes to these inputs will result in the repo being refetched in the future.
   * @param reproducible Whether the fetched repo contents are reproducible, hence cacheable.
   */
  private record FetchResult(
      ImmutableList<RepoRecordedInput.WithValue> recordedInputValues,
      Reproducibility reproducible) {}

  @Nullable
  private FetchResult fetch(
      RepoDefinition repoDefinition, Path outputDirectory, Environment env, RepositoryName repoName)
      throws RepositoryFunctionException, InterruptedException {
    setupRepoRoot(outputDirectory);

    String defInfo = RepositoryResolvedEvent.getRuleDefinitionInformation(repoDefinition);
    env.getListener()
        .post(new StarlarkRepositoryDefinitionLocationEvent(repoDefinition.name(), defInfo));

    StarlarkCallable function = repoDefinition.repoRule().impl();
    ImmutableMap<String, Optional<String>> envVarValues =
        RepoEnvironmentFunction.getEnvironmentView(env, repoDefinition.repoRule().environ());
    if (envVarValues == null) {
      return null;
    }
    StarlarkSemantics starlarkSemantics = PrecomputedValue.STARLARK_SEMANTICS.get(env);
    if (env.valuesMissing()) {
      return null;
    }
    RequireRepoExtensionMetadataMode requireRepoExtensionMetadataMode =
        checkNotNull(RepoMetadataRequirements.REQUIRE_REPO_EXTENSION_METADATA.get(env));

    PathPackageLocator packageLocator = PrecomputedValue.PATH_PACKAGE_LOCATOR.get(env);
    if (env.valuesMissing()) {
      return null;
    }

    IgnoredSubdirectoriesValue ignoredSubdirectories =
        (IgnoredSubdirectoriesValue) env.getValue(IgnoredSubdirectoriesValue.key());
    if (env.valuesMissing()) {
      return null;
    }

    ImmutableList<RepoRecordedInput.WithValue> recordedInputValues;
    RepoMetadata repoMetadata;
    try (Mutability mu = Mutability.create("Starlark repository");
        StarlarkRepositoryContext starlarkRepositoryContext =
            new StarlarkRepositoryContext(
                repoDefinition,
                packageLocator,
                outputDirectory,
                ignoredSubdirectories.asIgnoredSubdirectories(),
                env,
                repoEnvSupplier.get(),
                ImmutableMap.copyOf(nonstrictRepoEnvSupplier.get()),
                downloadManager,
                timeoutScaling,
                processWrapper,
                starlarkSemantics,
                repositoryRemoteExecutor,
                syscallCache,
                directories)) {
      StarlarkThread thread =
          StarlarkThread.create(
              mu,
              starlarkSemantics,
              "repository " + repoName.getNameWithAt(),
              SymbolGenerator.create("fetching " + repoName));
      thread.setPrintHandler(Event.makeDebugPrintHandler(env.getListener()));
      starlarkRepositoryContext.storeRepoMappingRecorderInThread(thread);

      // The thread context only serves to render labels in print() and fail() output with
      // apparent repo names. The main repo mapping is looked up lazily; since `env` is a worker
      // environment, the lookup blocks until the value is available instead of returning null.
      boolean isBootstrapRepoRule =
          NonRegistryOverride.BOOTSTRAP_REPO_RULES.contains(repoDefinition.repoRule().id());
      new StarlarkThreadContext() {
        @Override
        @Nullable
        public RepositoryMapping getMainRepoMapping() throws InterruptedException {
          if (isBootstrapRepoRule) {
            // The main repo mapping depends on these repos having been fetched, so looking it up
            // would form a cycle.
            return null;
          }
          var value =
              (RepositoryMappingValue)
                  env.getValue(RepositoryMappingValue.key(RepositoryName.MAIN));
          return value == null ? null : value.repositoryMapping();
        }
      }.storeInThread(thread);
      if (starlarkRepositoryContext.isRemotable()) {
        // If a rule is declared remotable then invalidate it if remote execution gets
        // enabled or disabled.
        PrecomputedValue.REMOTE_EXECUTION_ENABLED.get(env);
      }

      // This rule is mainly executed for its side effect. Nevertheless, the return value is
      // of importance, as it provides information on how the call has to be modified to be a
      // reproducible rule.
      //
      // Also we do a lot of stuff in there, maybe blocking operations and we should certainly make
      // it possible to return null and not block but it doesn't seem to be easy with Starlark
      // structure as it is.
      Object result;
      try (SilentCloseable c =
          Profiler.instance().profile(ProfilerTask.STARLARK_REPOSITORY_FN, repoDefinition::name)) {
        result = Starlark.positionalOnlyCall(thread, function, starlarkRepositoryContext);
        starlarkRepositoryContext.markSuccessful();
      }

      repoMetadata =
          switch (result) {
            case Dict<?, ?> dict ->
                new RepoMetadata(
                    RepoMetadata.Reproducibility.NO,
                    Dict.cast(dict, String.class, Object.class, "return value"));
            case RepoMetadata rm -> rm;
            default -> {
              if (shouldRequireRepoMetadata(requireRepoExtensionMetadataMode, repoDefinition)) {
                throwDefaultRepoMetadataError(
                    repoDefinition, requireRepoExtensionMetadataMode, env);
              }
              yield RepoMetadata.NONREPRODUCIBLE;
            }
          };
      RepositoryResolvedEvent resolved =
          new RepositoryResolvedEvent(repoDefinition, repoMetadata.attrsForReproducibility());
      if (resolved.isNewInformationReturned()) {
        // TODO: https://github.com/bazelbuild/bazel/issues/26511 - printing this information isn't
        //  super useful, as it's often not actionable. Figure out what to do instead.
        env.getListener().handle(Event.debug(resolved.getMessage()));
        env.getListener().handle(Event.debug(defInfo));
      }

      recordedInputValues = starlarkRepositoryContext.getRecordedInputs();
    } catch (NeedsSkyframeRestartException e) {
      return null;
    } catch (EvalException e) {
      env.getListener()
          .handle(
              Event.error(
                  e.getInnermostLocation(),
                  "An error occurred during the fetch of repository '"
                      + repoDefinition.name()
                      + "':\n   "
                      + e.getMessageWithStack()));
      env.getListener()
          .handle(Event.info(RepositoryResolvedEvent.getRuleDefinitionInformation(repoDefinition)));

      throw new RepositoryFunctionException(
          new AlreadyReportedRepositoryAccessException(e), Transience.TRANSIENT);
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }

    boolean isDirectory;
    try {
      isDirectory = outputDirectory.isDirectory();
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }
    if (!isDirectory) {
      throw new RepositoryFunctionException(
          new IOException(repoDefinition.name() + " must create a directory"),
          Transience.TRANSIENT);
    }

    boolean isOutputDirectoryValidRepoRoot;
    try {
      isOutputDirectoryValidRepoRoot = RepositoryUtils.isValidRepoRoot(outputDirectory);
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }

    // Make sure the fetched repo has a boundary file.
    if (!isOutputDirectoryValidRepoRoot) {
      boolean isSymbolicLink;
      try {
        isSymbolicLink = outputDirectory.isSymbolicLink();
      } catch (IOException e) {
        throw new RepositoryFunctionException(e, Transience.TRANSIENT);
      }
      if (isSymbolicLink) {
        // The created repo is actually just a symlink to somewhere else (think local_repository).
        // In this case, we shouldn't try to create the repo boundary file ourselves, but report an
        // error instead.
        throw new RepositoryFunctionException(
            new IOException(
                "No MODULE.bazel, REPO.bazel, or WORKSPACE file found in " + outputDirectory),
            Transience.TRANSIENT);
      }
      // Otherwise, we can just create an empty REPO.bazel file.
      try {
        FileSystemUtils.createEmptyFile(outputDirectory.getRelative(LabelConstants.REPO_FILE_NAME));
      } catch (IOException e) {
        throw new RepositoryFunctionException(e, Transience.TRANSIENT);
      }
    }

    return new FetchResult(recordedInputValues, repoMetadata.reproducible());
  }

  private static boolean shouldRequireRepoMetadata(
      RequireRepoExtensionMetadataMode requireRepoExtensionMetadataMode,
      RepoDefinition repoDefinition) {
    return switch (requireRepoExtensionMetadataMode) {
      case FALSE -> false;
      case ALL -> true;
      case ROOT -> repoDefinition.repoRule().id().bzlFileLabel().getRepository().isMain();
    };
  }

  private static void throwDefaultRepoMetadataError(
      RepoDefinition repoDefinition,
      RequireRepoExtensionMetadataMode requireRepoExtensionMetadataMode,
      Environment env)
      throws RepositoryFunctionException {
    String definitionInformation =
        RepositoryResolvedEvent.getRuleDefinitionInformation(repoDefinition);
    String message =
        ("repository rule for repo '%s' did not return repo_metadata (implementation at %s), but"
                + " --incompatible_require_repo_extension_metadata=%s requires it")
            .formatted(
                repoDefinition.name(),
                repoDefinition.repoRule().impl().getLocation(),
                requireRepoExtensionMetadataMode);
    env.getListener().handle(Event.error(message));
    env.getListener().handle(Event.info(definitionInformation));
    throw new RepositoryFunctionException(
        new AlreadyReportedRepositoryAccessException(new IOException(message)),
        Transience.PERSISTENT);
  }

  /**
   * Returns whether {@code path} is a directory, or null if Skyframe values are missing.
   *
   * <p>Uses the same {@link FileValue} key as {@link #symlinkRepoRoot}, so that the repo is
   * refetched if the directory goes away later.
   */
  @Nullable
  private static Boolean isDirectory(Environment env, Path path) throws InterruptedException {
    FileValue fileValue;
    try {
      fileValue =
          (FileValue)
              env.getValueOrThrow(
                  FileValue.key(
                      RootedPath.toRootedPath(Root.absoluteRoot(path.getFileSystem()), path)),
                  IOException.class);
    } catch (IOException e) {
      return false;
    }
    if (fileValue == null) {
      return null;
    }
    return fileValue.isDirectory();
  }

  @Nullable
  private RepositoryDirectoryValue setupOverride(
      PathFragment sourcePath, Environment env, Path repoRoot, RepositoryName repoName)
      throws RepositoryFunctionException, InterruptedException {
    DigestWriter.clearMarkerFile(directories, repoName);
    return symlinkRepoRoot(
        directories,
        repoRoot,
        directories.getWorkspace().getRelative(sourcePath),
        repoName.getName(),
        env);
  }

  @Nullable
  public static RepositoryDirectoryValue symlinkRepoRoot(
      BlazeDirectories directories,
      Path source,
      Path destination,
      String userDefinedPath,
      Environment env)
      throws RepositoryFunctionException, InterruptedException {
    try {
      if (source.isDirectory(Symlinks.NOFOLLOW)) {
        source.deleteTree();
      }
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }
    try {
      FileSystemUtils.ensureSymbolicLink(source, destination);
    } catch (IOException e) {
      throw new RepositoryFunctionException(
          new IOException(
              String.format(
                  "Could not create symlink to repository \"%s\" (absolute path: \"%s\"): %s",
                  userDefinedPath, destination, e.getMessage()),
              e),
          Transience.TRANSIENT);
    }

    // Check that the target directory exists and is a directory.
    // Note that we have to check `destination` and not `source` here, otherwise we'd have a
    // circular dependency between SkyValues.
    RootedPath targetDirRootedPath;
    if (destination.startsWith(directories.getInstallBase())) {
      // The install base only changes with the Bazel binary so it's acceptable not to add its
      // ancestors as Skyframe dependencies.
      targetDirRootedPath =
          RootedPath.toRootedPath(Root.fromPath(destination), PathFragment.EMPTY_FRAGMENT);
    } else {
      targetDirRootedPath =
          RootedPath.toRootedPath(Root.absoluteRoot(destination.getFileSystem()), destination);
    }

    FileValue targetDirValue;
    try {
      targetDirValue =
          (FileValue) env.getValueOrThrow(FileValue.key(targetDirRootedPath), IOException.class);
    } catch (IOException e) {
      throw new RepositoryFunctionException(
          new IOException("Could not access " + destination + ": " + e.getMessage()),
          Transience.PERSISTENT);
    }
    if (targetDirValue == null) {
      // TODO(bazel-team): If this returns null, we unnecessarily recreate the symlink above on the
      // second execution.
      return null;
    }

    if (!targetDirValue.isDirectory()) {
      throw new RepositoryFunctionException(
          new IOException(
              String.format(
                  "The repository's path is \"%s\" (absolute: \"%s\") "
                      + "but it does not exist or is not a directory.",
                  userDefinedPath, destination)),
          Transience.PERSISTENT);
    }

    // Check that the directory contains a repo boundary file.
    // Note that we need to do this here since we're not creating a repo boundary file ourselves,
    // but entrusting the entire contents of the repo root to this target directory.

    boolean isDestinationValidRepoRoot;
    try {
      isDestinationValidRepoRoot = RepositoryUtils.isValidRepoRoot(destination);
    } catch (IOException e) {
      throw new RepositoryFunctionException(e, Transience.TRANSIENT);
    }

    if (!isDestinationValidRepoRoot) {
      throw new RepositoryFunctionException(
          new IOException("No MODULE.bazel, REPO.bazel, or WORKSPACE file found in " + destination),
          Transience.TRANSIENT);
    }
    return new Success(Root.fromPath(source), /* excludeFromVendoring= */ true);
  }
}
