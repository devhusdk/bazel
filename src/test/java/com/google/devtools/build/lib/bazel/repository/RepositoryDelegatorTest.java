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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.bazel.bzlmod.BzlmodTestUtil.createModuleKey;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.base.Suppliers;
import com.google.common.collect.ConcurrentHashMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Range;
import com.google.common.hash.HashFunction;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ConfiguredRuleClassProvider;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.analysis.util.AnalysisMock;
import com.google.devtools.build.lib.bazel.bzlmod.BazelDepGraphFunction;
import com.google.devtools.build.lib.bazel.bzlmod.BazelLockFileFunction;
import com.google.devtools.build.lib.bazel.bzlmod.BazelModuleResolutionFunction;
import com.google.devtools.build.lib.bazel.bzlmod.FakeRegistry;
import com.google.devtools.build.lib.bazel.bzlmod.HiddenLockfileCache;
import com.google.devtools.build.lib.bazel.bzlmod.ModuleExtensionRepoMappingEntriesFunction;
import com.google.devtools.build.lib.bazel.bzlmod.ModuleFileFunction;
import com.google.devtools.build.lib.bazel.bzlmod.RegistryFunction;
import com.google.devtools.build.lib.bazel.bzlmod.RepoSpecFunction;
import com.google.devtools.build.lib.bazel.bzlmod.SingleExtensionEvalFunction;
import com.google.devtools.build.lib.bazel.bzlmod.SingleExtensionFunction;
import com.google.devtools.build.lib.bazel.bzlmod.SingleExtensionUsagesFunction;
import com.google.devtools.build.lib.bazel.bzlmod.YankedVersionsFunction;
import com.google.devtools.build.lib.bazel.bzlmod.YankedVersionsUtil;
import com.google.devtools.build.lib.bazel.repository.RepositoryFunctionException.AlreadyReportedRepositoryAccessException;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.BazelCompatibilityMode;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.CheckDirectDepsMode;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.LockfileMode;
import com.google.devtools.build.lib.bazel.repository.RepositoryOptions.RequireRepoExtensionMetadataMode;
import com.google.devtools.build.lib.bazel.repository.cache.DownloadCache;
import com.google.devtools.build.lib.bazel.repository.cache.LocalRepoContentsCache;
import com.google.devtools.build.lib.bazel.repository.downloader.DownloadManager;
import com.google.devtools.build.lib.bazel.repository.downloader.Downloader;
import com.google.devtools.build.lib.bazel.repository.downloader.HttpDownloader;
import com.google.devtools.build.lib.clock.BlazeClock;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.events.ExtendedEventHandler.FetchProgress;
import com.google.devtools.build.lib.events.ExtendedEventHandler.Postable;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.packages.PackageLoadingListener;
import com.google.devtools.build.lib.packages.semantics.BuildLanguageOptions;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.repository.RepoContentsMovedEvent;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue.Failure;
import com.google.devtools.build.lib.rules.repository.RepositoryDirectoryValue.Success;
import com.google.devtools.build.lib.runtime.RemoteRepoContentsCache;
import com.google.devtools.build.lib.runtime.RepositoryRemoteExecutor;
import com.google.devtools.build.lib.runtime.RepositoryRemoteExecutor.ExecutionResult;
import com.google.devtools.build.lib.skyframe.BazelSkyframeExecutorConstants;
import com.google.devtools.build.lib.skyframe.BzlCompileFunction;
import com.google.devtools.build.lib.skyframe.BzlLoadFunction;
import com.google.devtools.build.lib.skyframe.ClientEnvironmentFunction;
import com.google.devtools.build.lib.skyframe.ContainingPackageLookupFunction;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper.ExternalFileAction;
import com.google.devtools.build.lib.skyframe.FileFunction;
import com.google.devtools.build.lib.skyframe.FileStateFunction;
import com.google.devtools.build.lib.skyframe.IgnoredSubdirectoriesFunction;
import com.google.devtools.build.lib.skyframe.LocalRepositoryLookupFunction;
import com.google.devtools.build.lib.skyframe.PackageFunction;
import com.google.devtools.build.lib.skyframe.PackageLookupFunction;
import com.google.devtools.build.lib.skyframe.PackageLookupFunction.CrossRepositoryLabelViolationStrategy;
import com.google.devtools.build.lib.skyframe.PrecomputedFunction;
import com.google.devtools.build.lib.skyframe.PrecomputedValue;
import com.google.devtools.build.lib.skyframe.RepositoryMappingFunction;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.skyframe.StarlarkBuiltinsFunction;
import com.google.devtools.build.lib.testutil.ExternalFileSystemLock;
import com.google.devtools.build.lib.testutil.FoundationTestCase;
import com.google.devtools.build.lib.testutil.TestConstants;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.io.TimestampGranularityMonitor;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStateKey;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropper;
import com.google.devtools.build.skyframe.EvaluationContext.UnnecessaryTemporaryStateDropperReceiver;
import com.google.devtools.build.skyframe.EvaluationResult;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.NotifyingHelper;
import com.google.devtools.build.skyframe.NotifyingHelper.EventType;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.RecordingDifferencer;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import net.starlark.java.eval.StarlarkSemantics;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link RepositoryFetchFunction} */
@RunWith(JUnit4.class)
public class RepositoryDelegatorTest extends FoundationTestCase {
  private static final SkyKey READING_REPO_KEY =
      RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("+reading_repo+reading"));

  private Path overrideDirectory;
  private MemoizingEvaluator evaluator;
  private RecordingDifferencer differencer;
  private Path rootPath;
  private FakeRegistry.Factory registryFactory;
  private RepositoryFetchFunction delegatorFunction;
  private SingleExtensionEvalFunction singleExtensionEvalFunction;

  /**
   * What runs once, just before the given file is written or renamed. This lets another server act
   * at a fixed point of a fetch.
   */
  private final Map<PathFragment, FetchAction> beforeWrite = new ConcurrentHashMap<>();

  private final Map<PathFragment, FetchAction> beforeRename = new ConcurrentHashMap<>();

  private boolean directorySymlinksSupported = true;

  private interface FetchAction {
    void run() throws IOException;
  }

  /** The Skyframe state of a server. */
  private record Server(
      MemoizingEvaluator evaluator,
      RecordingDifferencer differencer,
      RepositoryFetchFunction delegatorFunction,
      SingleExtensionEvalFunction singleExtensionEvalFunction) {}

  @Override
  protected FileSystem createFileSystem() {
    return new InMemoryFileSystem(BlazeClock.instance(), DigestHashFunction.SHA256) {
      @Override
      public OutputStream getOutputStream(PathFragment path, boolean append, boolean internal)
          throws IOException {
        runOnce(beforeWrite, path);
        return super.getOutputStream(path, append, internal);
      }

      @Override
      public void renameTo(PathFragment sourcePath, PathFragment targetPath) throws IOException {
        runOnce(beforeRename, sourcePath);
        super.renameTo(sourcePath, targetPath);
      }

      @Override
      public boolean supportsDirectorySymbolicLinksNatively(PathFragment path) {
        return directorySymlinksSupported;
      }

      private void runOnce(Map<PathFragment, FetchAction> actions, PathFragment path)
          throws IOException {
        FetchAction action = actions.remove(path);
        if (action != null) {
          action.run();
        }
      }
    };
  }

  @Before
  public void setupDelegator() throws Exception {
    rootPath = scratch.dir("/outputbase");
    Server server = setUpServer(rootPath, new LocalRepoContentsCache());
    evaluator = server.evaluator();
    differencer = server.differencer();
    delegatorFunction = server.delegatorFunction();
    singleExtensionEvalFunction = server.singleExtensionEvalFunction();
    overrideDirectory = scratch.dir("/foo");
    scratch.file("/foo/REPO.bazel");
  }

  /** Sets up a server whose output base is also its workspace. */
  private Server setUpServer(Path rootPath, LocalRepoContentsCache repoContentsCache)
      throws Exception {
    return setUpServer(rootPath, repoContentsCache, /* remoteRepoContentsCache= */ null);
  }

  private Server setUpServer(
      Path rootPath,
      LocalRepoContentsCache repoContentsCache,
      @Nullable RemoteRepoContentsCache remoteRepoContentsCache)
      throws Exception {
    scratch.file(
        rootPath.getRelative("MODULE.bazel").getPathString(),
        "module(name='test',version='0.1')",
        "bazel_dep(name='bazel_tools',version='1.0')");
    BlazeDirectories directories =
        new BlazeDirectories(
            new ServerDirectories(rootPath, rootPath, rootPath),
            rootPath,
            TestConstants.PRODUCT_NAME);
    repoContentsCache.setExternalRepoDir(rootPath.getChild("external"));
    RepositoryFetchFunction delegatorFunction =
        new RepositoryFetchFunction(
            ImmutableMap::of, ImmutableMap::of, directories, repoContentsCache);
    delegatorFunction.setRemoteRepoContentsCache(remoteRepoContentsCache);
    AtomicReference<PathPackageLocator> pkgLocator =
        new AtomicReference<>(
            new PathPackageLocator(
                rootPath,
                ImmutableList.of(Root.fromPath(rootPath)),
                BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY));
    ExternalFilesHelper externalFilesHelper =
        ExternalFilesHelper.createForTesting(
            pkgLocator,
            ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
            directories);
    RecordingDifferencer differencer = new SequencedRecordingDifferencer();

    ConfiguredRuleClassProvider ruleClassProvider = AnalysisMock.get().createRuleClassProvider();

    registryFactory = new FakeRegistry.Factory();
    FakeRegistry registry =
        registryFactory
            .newFakeRegistry(scratch.dir("modules").getPathString())
            .addModule(
                createModuleKey("bazel_tools", "1.0"),
                "module(name='bazel_tools', version='1.0');");
    ModuleFileFunction.REGISTRIES.set(differencer, ImmutableList.of(registry.getUrl()));

    SingleExtensionEvalFunction singleExtensionEvalFunction =
        new SingleExtensionEvalFunction(
            directories,
            new HiddenLockfileCache(directories.getOutputBase()),
            ImmutableMap::of,
            ImmutableMap::of);

    HashFunction hashFunction = fileSystem.getDigestFunction().getHashFunction();
    MemoizingEvaluator evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.<SkyFunctionName, SkyFunction>builder()
                .put(
                    FileStateKey.FILE_STATE,
                    new FileStateFunction(
                        Suppliers.ofInstance(
                            new TimestampGranularityMonitor(BlazeClock.instance())),
                        SyscallCache.NO_CACHE,
                        externalFilesHelper))
                .put(SkyFunctions.FILE, new FileFunction(pkgLocator, directories))
                .put(SkyFunctions.REPOSITORY_DIRECTORY, delegatorFunction)
                .put(SkyFunctions.PACKAGE, PackageFunction.newBuilder().build())
                .put(
                    SkyFunctions.PACKAGE_LOOKUP,
                    new PackageLookupFunction(
                        new AtomicReference<>(ImmutableSet.of()),
                        CrossRepositoryLabelViolationStrategy.ERROR,
                        BazelSkyframeExecutorConstants.BUILD_FILES_BY_PRIORITY))
                .put(SkyFunctions.LOCAL_REPOSITORY_LOOKUP, new LocalRepositoryLookupFunction())
                .put(SkyFunctions.PRECOMPUTED, new PrecomputedFunction())
                .put(
                    SkyFunctions.BZL_COMPILE,
                    new BzlCompileFunction(
                        ruleClassProvider.getBazelStarlarkEnvironment(),
                        hashFunction,
                        PackageLoadingListener.NOOP_LISTENER))
                .put(
                    SkyFunctions.BZL_LOAD,
                    BzlLoadFunction.create(
                        ruleClassProvider,
                        directories,
                        hashFunction,
                        PackageLoadingListener.NOOP_LISTENER,
                        Caffeine.newBuilder().build()))
                .put(
                    SkyFunctions.STARLARK_BUILTINS,
                    new StarlarkBuiltinsFunction(ruleClassProvider.getBazelStarlarkEnvironment()))
                .put(SkyFunctions.CONTAINING_PACKAGE_LOOKUP, new ContainingPackageLookupFunction())
                .put(SkyFunctions.IGNORED_SUBDIRECTORIES, IgnoredSubdirectoriesFunction.NOOP)
                .put(
                    SkyFunctions.REPOSITORY_MAPPING,
                    new RepositoryMappingFunction(ruleClassProvider))
                .put(
                    SkyFunctions.MODULE_FILE,
                    new ModuleFileFunction(
                        ruleClassProvider.getBazelStarlarkEnvironment(),
                        rootPath,
                        ImmutableMap.of()))
                .put(SkyFunctions.BAZEL_DEP_GRAPH, new BazelDepGraphFunction())
                .put(SkyFunctions.BAZEL_LOCK_FILE, new BazelLockFileFunction(rootDirectory))
                .put(SkyFunctions.BAZEL_MODULE_RESOLUTION, new BazelModuleResolutionFunction())
                .put(RepoDefinitionValue.REPO_DEFINITION, new RepoDefinitionFunction(directories))
                .put(
                    SkyFunctions.REGISTRY,
                    new RegistryFunction(registryFactory, directories.getWorkspace()))
                .put(SkyFunctions.REPO_SPEC, new RepoSpecFunction())
                .put(SkyFunctions.YANKED_VERSIONS, new YankedVersionsFunction())
                .put(SkyFunctions.SINGLE_EXTENSION, new SingleExtensionFunction())
                .put(SkyFunctions.SINGLE_EXTENSION_EVAL, singleExtensionEvalFunction)
                .put(SkyFunctions.SINGLE_EXTENSION_USAGES, new SingleExtensionUsagesFunction())
                .put(
                    SkyFunctions.MODULE_EXTENSION_REPO_MAPPING_ENTRIES,
                    new ModuleExtensionRepoMappingEntriesFunction())
                .put(
                    SkyFunctions.CLIENT_ENVIRONMENT_VARIABLE,
                    new ClientEnvironmentFunction(new AtomicReference<>(ImmutableMap.of())))
                .build(),
            differencer);
    RepoDefinitionFunction.REPOSITORY_OVERRIDES.set(differencer, ImmutableMap.of());
    RepositoryDirectoryValue.IS_VENDOR_COMMAND.set(differencer, false);
    RepositoryDirectoryValue.VENDOR_DIRECTORY.set(differencer, Optional.empty());
    RepositoryDirectoryValue.FETCH_DISABLED.set(differencer, false);
    RepositoryDirectoryValue.FORCE_FETCH.set(
        differencer, RepositoryDirectoryValue.FORCE_FETCH_DISABLED);
    PrecomputedValue.PATH_PACKAGE_LOCATOR.set(differencer, pkgLocator.get());
    StarlarkSemantics semantics = StarlarkSemantics.DEFAULT;
    PrecomputedValue.STARLARK_SEMANTICS.set(differencer, semantics);
    ModuleFileFunction.IGNORE_DEV_DEPS.set(differencer, false);
    ModuleFileFunction.INJECTED_REPOSITORIES.set(differencer, ImmutableMap.of());
    ModuleFileFunction.INJECTED_MODULES.set(differencer, ImmutableMap.of());
    ModuleFileFunction.MODULE_OVERRIDES.set(differencer, ImmutableMap.of());
    YankedVersionsUtil.ALLOWED_YANKED_VERSIONS.set(differencer, ImmutableList.of());
    BazelModuleResolutionFunction.CHECK_DIRECT_DEPENDENCIES.set(
        differencer, CheckDirectDepsMode.WARNING);
    BazelModuleResolutionFunction.BAZEL_COMPATIBILITY_MODE.set(
        differencer, BazelCompatibilityMode.ERROR);
    RepoMetadataRequirements.REQUIRE_REPO_EXTENSION_METADATA.set(
        differencer, RequireRepoExtensionMetadataMode.FALSE);
    BazelLockFileFunction.LOCKFILE_MODE.set(differencer, LockfileMode.UPDATE);
    return new Server(
        evaluator, differencer, delegatorFunction, singleExtensionEvalFunction);
  }

  private static final RepositoryName CACHED_REPO =
      RepositoryName.createUnvalidated("+cached_repo+cached");

  /** Creates the path of a repo contents cache that several servers can use. */
  private Path newRepoContentsCachePath() throws Exception {
    Path cachePath = TestUtils.createUniqueTmpDir(fileSystem);
    // The entries are in memory, but servers always lock files on the real file system.
    Files.createDirectories(
        java.nio.file.Path.of(
            cachePath.getPathString(),
            LocalRepoContentsCache.LAYOUT_DIR,
            LocalRepoContentsCache.LEASES_PATH));
    return cachePath;
  }

  /** Sets up a server with the given output base that defines {@link #CACHED_REPO}. */
  private Server setUpServerWithCachedRepo(Path rootPath, Path cachePath) throws Exception {
    return setUpServerWithCachedRepo(rootPath, cachePath, /* remoteRepoContentsCache= */ null);
  }

  private Server setUpServerWithCachedRepo(
      Path rootPath, Path cachePath, @Nullable RemoteRepoContentsCache remoteRepoContentsCache)
      throws Exception {
    var repoContentsCache = new LocalRepoContentsCache();
    repoContentsCache.setPath(cachePath);
    return setUpServerWithCachedRepo(rootPath, repoContentsCache, remoteRepoContentsCache);
  }

  private Server setUpServerWithCachedRepo(
      Path rootPath,
      LocalRepoContentsCache repoContentsCache,
      @Nullable RemoteRepoContentsCache remoteRepoContentsCache)
      throws Exception {
    Server server = setUpServer(rootPath, repoContentsCache, remoteRepoContentsCache);
    scratch.file(rootPath.getRelative("BUILD").getPathString());
    scratch.file(
        rootPath.getRelative("cached_repo.bzl").getPathString(),
        "def _impl(repo_ctx):",
        "    repo_ctx.file('BUILD')",
        "    return repo_ctx.repo_metadata(reproducible = True)",
        "cached_repo = repository_rule(implementation = _impl)");
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(),
        "cached_repo = use_repo_rule('//:cached_repo.bzl', 'cached_repo')",
        "cached_repo(name = 'cached')");
    return server;
  }

  /** Fetches {@link #CACHED_REPO} and returns its directory. */
  private static Path fetchCachedRepo(Server server) throws InterruptedException {
    SkyKey key = RepositoryDirectoryValue.key(CACHED_REPO);
    EvaluationResult<SkyValue> result =
        server
            .evaluator()
            .evaluate(
                ImmutableList.of(key),
                EvaluationContext.newBuilder()
                    .setKeepGoing(false)
                    .setParallelism(8)
                    .setEventHandler(new StoredEventHandler())
                    .build());
    assertThat(result.hasError()).isFalse();
    return ((Success) result.get(key)).root().asPath();
  }

  /** Returns the contents directories of all entries in the cache. */
  private static ImmutableList<Path> cacheEntries(Path cachePath) throws IOException {
    var entries = ImmutableList.<Path>builder();
    for (Path entryDir :
        cachePath.getChild(LocalRepoContentsCache.LAYOUT_DIR).getDirectoryEntries()) {
      if (entryDir.getBaseName().startsWith("_")) {
        continue;
      }
      for (Path file : entryDir.getDirectoryEntries()) {
        if (file.getBaseName().endsWith(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX)) {
          entries.add(
              file.replaceName(
                  file.getBaseName().replace(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX, "")));
        }
      }
    }
    return entries.build();
  }

  private static PathFragment repoDirectory(Path rootPath) {
    return rootPath.getRelative("external/" + CACHED_REPO.getName()).asFragment();
  }

  private static PathFragment markerFile(Path rootPath) {
    return rootPath.getRelative("external/@" + CACHED_REPO.getName() + ".marker").asFragment();
  }

  /** Returns an action in which another server fetches {@link #CACHED_REPO}. */
  private FetchAction fetchInAnotherServer(Path cachePath, AtomicReference<Path> fetchedRepo)
      throws Exception {
    Server server = setUpServerWithCachedRepo(scratch.dir("/other_outputbase"), cachePath);
    return () -> {
      try {
        fetchedRepo.set(fetchCachedRepo(server));
      } catch (InterruptedException e) {
        throw new InterruptedIOException(e.getMessage());
      }
    };
  }

  @Test
  public void nofetch_keepsTheOldLayoutEntryItUsesFromGarbageCollection() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    var repoContentsCache = new LocalRepoContentsCache();
    repoContentsCache.setPath(cachePath);
    Server server =
        setUpServerWithCachedRepo(
            rootPath, repoContentsCache, /* remoteRepoContentsCache= */ null);
    Path entry =
        cachePath.getRelative("a".repeat(64) + "/123e4567-e89b-12d3-a456-426614174000");
    scratch.file(entry.getRelative("BUILD").getPathString());
    scratch.file(entry.getPathString() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    Path repoRoot = fileSystem.getPath(repoDirectory(rootPath));
    repoRoot.getParentDirectory().createDirectoryAndParents();
    repoRoot.createSymbolicLink(entry);
    RepositoryDirectoryValue.FETCH_DISABLED.set(server.differencer(), true);

    repoContentsCache.startCommand();
    try {
      assertThat(fetchCachedRepo(server).resolveSymbolicLinks()).isEqualTo(entry);
      // Garbage collection needs this lock exclusively to delete entries in the old layout.
      assertThrows(
          IOException.class,
          () ->
              ExternalFileSystemLock.getExclusive(
                      cachePath.getChild(LocalRepoContentsCache.LOCK_PATH))
                  .close());
    } finally {
      repoContentsCache.endCommand();
    }
  }

  @Test
  public void fetch_checksTheFreeSpaceBeforeARepoRuleThatDownloadsNothing() throws Exception {
    Path rootPath = scratch.dir("/cached_outputbase");
    // Has no path, so nothing is added to it, which would check the free space as well.
    var repoContentsCache = new LocalRepoContentsCache();
    var fetchedBeforeCheck = new ArrayList<Boolean>();
    repoContentsCache.setMinFreeSpace(
        1,
        minFreeSpace ->
            fetchedBeforeCheck.add(
                fileSystem.exists(repoDirectory(rootPath).getRelative("BUILD"))));
    Server server =
        setUpServerWithCachedRepo(
            rootPath, repoContentsCache, /* remoteRepoContentsCache= */ null);

    fetchCachedRepo(server);

    assertThat(fetchedBeforeCheck).containsExactly(false);
  }

  @Test
  public void fetch_forgetsTheContentsItReplacesBeforeItChecksTheFreeSpace() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    Path entry =
        cachePath
            .getChild(LocalRepoContentsCache.LAYOUT_DIR)
            .getRelative("a".repeat(64) + "/123e4567-e89b-12d3-a456-426614174000");
    scratch.file(entry.getRelative("BUILD").getPathString());
    scratch.file(entry.getPathString() + LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX);
    // An earlier server set up the repo with these contents.
    Path repoRoot = fileSystem.getPath(repoDirectory(rootPath));
    repoRoot.getParentDirectory().createDirectoryAndParents();
    repoRoot.createSymbolicLink(entry);
    var repoContentsCache = new LocalRepoContentsCache();
    repoContentsCache.setPath(cachePath);
    var linksAtChecks = new ArrayList<ImmutableSet<String>>();
    repoContentsCache.setMinFreeSpace(
        1, minFreeSpace -> linksAtChecks.add(repoContentsCache.getReposWithLinks()));
    Server server =
        setUpServerWithCachedRepo(
            rootPath, repoContentsCache, /* remoteRepoContentsCache= */ null);

    repoContentsCache.startCommand();
    try {
      assertThat(repoContentsCache.getReposWithLinks()).containsExactly(CACHED_REPO.getName());
      fetchCachedRepo(server);
    } finally {
      repoContentsCache.endCommand();
    }

    assertThat(linksAtChecks.getFirst()).isEmpty();
  }

  @Test
  public void fetch_usesTheEntryThatAnotherServerAddedDuringTheFetch() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    Server server = setUpServerWithCachedRepo(rootPath, cachePath);
    var otherRepo = new AtomicReference<Path>();
    beforeWrite.put(
        repoDirectory(rootPath).getRelative("BUILD"), fetchInAnotherServer(cachePath, otherRepo));

    Path repo = fetchCachedRepo(server);

    assertThat(otherRepo.get()).isNotNull();
    assertThat(cacheEntries(cachePath)).hasSize(1);
    assertThat(repo.resolveSymbolicLinks()).isEqualTo(cacheEntries(cachePath).getFirst());
    assertThat(otherRepo.get().resolveSymbolicLinks())
        .isEqualTo(cacheEntries(cachePath).getFirst());
    assertThat(repo.getRelative("BUILD").exists()).isTrue();
    assertThat(fileSystem.getPath(markerFile(rootPath)).exists()).isFalse();
  }

  @Test
  public void fetch_ofABuildKeepsTheEntryThatAQueryOfAnotherServerAdded() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    Server server = setUpServerWithCachedRepo(rootPath, cachePath);
    var cacheOfQuery = new LocalRepoContentsCache();
    cacheOfQuery.setPath(cachePath);
    cacheOfQuery.setCommandAnalyzes(false);
    Server queryServer =
        setUpServerWithCachedRepo(
            scratch.dir("/other_outputbase"), cacheOfQuery, /* remoteRepoContentsCache= */ null);
    beforeWrite.put(
        repoDirectory(rootPath).getRelative("BUILD"),
        () -> {
          try {
            fetchCachedRepo(queryServer);
          } catch (InterruptedException e) {
            throw new InterruptedIOException(e.getMessage());
          }
          // Long enough ago to be deleted if no build uses the entry.
          Path entry = cacheEntries(cachePath).getFirst();
          for (String suffix :
              ImmutableList.of(LocalRepoContentsCache.RECORDED_INPUTS_SUFFIX, ".query_only")) {
            Path file = entry.replaceName(entry.getBaseName() + suffix);
            file.setLastModifiedTimeNanos(
                file.getLastModifiedTimeNanos() - Duration.ofDays(2).toNanos());
          }
        });

    Path repo = fetchCachedRepo(server);
    cacheOfQuery.createGcIdleTask(Duration.ofDays(14), 0, Duration.ZERO).run();

    assertThat(cacheEntries(cachePath)).containsExactly(repo.resolveSymbolicLinks());
    assertThat(repo.getRelative("BUILD").exists()).isTrue();
  }

  @Test
  public void fetch_uploadsTheContentsThatTheEntryOfAnotherServerShares() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    var uploadedDir = new AtomicReference<Path>();
    Server server =
        setUpServerWithCachedRepo(rootPath, cachePath, new RecordingRemoteCache(uploadedDir));
    Path shared =
        cachePath.getRelative(
            LocalRepoContentsCache.LAYOUT_DIR
                + "/"
                + LocalRepoContentsCache.SHARED_CONTENTS_DIR
                + "/digest");
    FetchAction fetchInAnotherServer =
        fetchInAnotherServer(cachePath, /* fetchedRepo= */ new AtomicReference<>());
    beforeWrite.put(
        repoDirectory(rootPath).getRelative("BUILD"),
        () -> {
          fetchInAnotherServer.run();
          // What garbage collection does with entries whose contents are identical.
          Path contentsDir = cacheEntries(cachePath).getFirst();
          shared.getParentDirectory().createDirectory();
          contentsDir.renameTo(shared);
          contentsDir.createSymbolicLink(
              PathFragment.create("../" + LocalRepoContentsCache.SHARED_CONTENTS_DIR + "/digest"));
        });

    fetchCachedRepo(server);

    assertThat(cacheEntries(cachePath)).hasSize(1);
    // An upload of the symlink would lack the files.
    assertThat(uploadedDir.get()).isEqualTo(shared);
  }

  /** A remote cache without entries that records the directory it gets. */
  private record RecordingRemoteCache(AtomicReference<Path> uploadedDir)
      implements RemoteRepoContentsCache {
    @Override
    public boolean isUploadEnabled(Path fetchedRepoDir) {
      return true;
    }

    @Override
    public void addToCache(
        RepositoryName repoName,
        Path fetchedRepoDir,
        Path fetchedRepoMarkerFile,
        String predeclaredInputHash,
        ExtendedEventHandler reporter) {
      uploadedDir.set(fetchedRepoDir);
    }

    @Override
    public boolean lookupCache(
        RepositoryName repoName,
        Path repoDir,
        String predeclaredInputHash,
        String predeclaredInputs,
        SkyFunction.Environment env) {
      return false;
    }
  }

  @Test
  public void fetch_addsAnEntryIfAnotherServerAddsOneJustBeforeTheMove() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    Server server = setUpServerWithCachedRepo(rootPath, cachePath);
    var otherRepo = new AtomicReference<Path>();
    // Moving the marker file is the first step of the move into the cache.
    beforeRename.put(markerFile(rootPath), fetchInAnotherServer(cachePath, otherRepo));

    Path repo = fetchCachedRepo(server);

    assertThat(cacheEntries(cachePath))
        .containsExactly(repo.resolveSymbolicLinks(), otherRepo.get().resolveSymbolicLinks());
    assertThat(repo.getRelative("BUILD").exists()).isTrue();
    assertThat(otherRepo.get().getRelative("BUILD").exists()).isTrue();
  }

  @Test
  public void forcedFetch_addsAnEntryEvenIfAnotherServerAddedOneDuringTheFetch() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path rootPath = scratch.dir("/cached_outputbase");
    Server server = setUpServerWithCachedRepo(rootPath, cachePath);
    RepositoryDirectoryValue.FORCE_FETCH.set(server.differencer(), "forced");
    var otherRepo = new AtomicReference<Path>();
    beforeWrite.put(
        repoDirectory(rootPath).getRelative("BUILD"), fetchInAnotherServer(cachePath, otherRepo));

    Path repo = fetchCachedRepo(server);

    assertThat(cacheEntries(cachePath))
        .containsExactly(repo.resolveSymbolicLinks(), otherRepo.get().resolveSymbolicLinks());
  }

  @Test
  public void fetch_doesNotUseAnEntryAddedWithAnotherTypeOfDirectorySymlinks() throws Exception {
    Path cachePath = newRepoContentsCachePath();
    Path repo =
        fetchCachedRepo(setUpServerWithCachedRepo(scratch.dir("/symlink_outputbase"), cachePath));

    directorySymlinksSupported = false;
    Path repoWithJunctions =
        fetchCachedRepo(setUpServerWithCachedRepo(scratch.dir("/junction_outputbase"), cachePath));

    assertThat(cacheEntries(cachePath))
        .containsExactly(repo.resolveSymbolicLinks(), repoWithJunctions.resolveSymbolicLinks());
    assertThat(repo.resolveSymbolicLinks())
        .isNotEqualTo(repoWithJunctions.resolveSymbolicLinks());
  }

  @Test
  public void testOverride() throws Exception {
    RepoDefinitionFunction.REPOSITORY_OVERRIDES.set(
        differencer, ImmutableMap.of("foo", overrideDirectory.asFragment()));

    StoredEventHandler eventHandler = new StoredEventHandler();
    SkyKey key = RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("foo"));
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(key), evaluationContext);
    assertThat(result.hasError()).isFalse();
    RepositoryDirectoryValue repositoryDirectoryValue = (RepositoryDirectoryValue) result.get(key);
    Path expectedPath = scratch.dir("/outputbase/external/foo");
    Path actualPath = ((Success) repositoryDirectoryValue).root().asPath();
    assertThat(actualPath).isEqualTo(expectedPath);
    assertThat(actualPath.isSymbolicLink()).isTrue();
    assertThat(actualPath.readSymbolicLink()).isEqualTo(overrideDirectory.asFragment());
  }

  /** Sets up a repo again that is overridden with a path, and returns the events about it. */
  private ImmutableList<Postable> setUpOverriddenRepo(RepositoryName repo, Path path)
      throws Exception {
    RepoDefinitionFunction.REPOSITORY_OVERRIDES.set(
        differencer, ImmutableMap.of(repo.getName(), path.asFragment()));
    SkyKey key = RepositoryDirectoryValue.key(repo);
    differencer.invalidate(ImmutableSet.of(key));
    StoredEventHandler eventHandler = new StoredEventHandler();
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    assertThat(evaluator.evaluate(ImmutableList.of(key), evaluationContext).hasError()).isFalse();
    return eventHandler.getPosts().stream()
        .filter(RepoContentsMovedEvent.class::isInstance)
        .collect(toImmutableList());
  }

  @Test
  public void repoLinkedToAnotherDirectory_postsRepoContentsMovedEvent() throws Exception {
    RepositoryName foo = RepositoryName.createUnvalidated("foo");
    // The old directory still exists.
    Path otherDirectory = scratch.dir("/other_foo");
    scratch.file("/other_foo/REPO.bazel");

    assertThat(setUpOverriddenRepo(foo, overrideDirectory)).isEmpty();
    assertThat(setUpOverriddenRepo(foo, overrideDirectory)).isEmpty();
    assertThat(setUpOverriddenRepo(foo, otherDirectory))
        .containsExactly(new RepoContentsMovedEvent(foo));
    assertThat(setUpOverriddenRepo(foo, otherDirectory)).isEmpty();
  }

  @Test
  public void testFetchRepositoryException_eventHandled() throws Exception {
    scratch.file(
        rootPath.getRelative("rule.bzl").getPathString(),
        "def _impl(ctx):",
        "    pass",
        "sample = rule(",
        "    implementation = _impl,",
        "    toolchains = ['//:toolchain_type'],",
        ")");
    scratch.file(
        rootPath.getRelative("BUILD").getPathString(),
        "load('rule.bzl', 'sample')",
        "toolchain_type(name = 'toolchain_type')",
        "sample(name = 'sample')");
    scratch.file(
        rootPath.getRelative("repo_rule.bzl").getPathString(),
        "def _impl(repo_ctx):",
        "# Error: no file written",
        "    pass",
        "broken_repo = repository_rule(implementation = _impl)");
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(),
        "broken_repo = use_repo_rule('//:repo_rule.bzl', 'broken_repo')",
        "broken_repo(name = 'broken')");

    StoredEventHandler eventHandler = new StoredEventHandler();
    SkyKey key =
        RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("+broken_repo+broken"));
    // Make it be evaluated every time, as we are testing evaluation.
    differencer.invalidate(ImmutableSet.of(key));
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(key), evaluationContext);

    assertThat(result.hasError()).isTrue();
    assertThat(result.getError().getException())
        .isInstanceOf(AlreadyReportedRepositoryAccessException.class);
    assertThat(eventHandler.hasErrors()).isTrue();
    assertThat(eventHandler.getEvents()).hasSize(1);
  }

  /** What a download does once it has started. */
  @FunctionalInterface
  private interface DownloadBody {
    void run(String fileName) throws IOException, InterruptedException;
  }

  /** Lets repo rules and module extensions download files that contain a BUILD file's text. */
  private void setDownloader(DownloadBody body) {
    Downloader downloader =
        (urls,
            headers,
            credentials,
            checksum,
            canonicalId,
            output,
            eventHandler,
            clientEnv,
            type,
            context) -> {
          body.run(urls.getFirst().getPath().substring(1));
          FileSystemUtils.writeContentAsLatin1(output, "# downloaded");
        };
    DownloadManager downloadManager =
        new DownloadManager(
            new DownloadCache(), downloader, new HttpDownloader(), new StoredEventHandler());
    delegatorFunction.setDownloadManager(downloadManager);
    singleExtensionEvalFunction.setDownloadManager(downloadManager);
  }

  /** Defines the repos 'repo0' to 'repoN', which each download the file of the same name. */
  private ImmutableList<SkyKey> defineDownloadingRepos(int count) throws Exception {
    scratch.file(rootPath.getRelative("BUILD").getPathString());
    scratch.file(
        rootPath.getRelative("repo_rule.bzl").getPathString(),
        "def _impl(ctx):",
        "    ctx.download('https://example.com/' + ctx.original_name, 'BUILD')",
        "http_repo = repository_rule(implementation = _impl)");
    StringBuilder moduleFile =
        new StringBuilder("http_repo = use_repo_rule('//:repo_rule.bzl', 'http_repo')\n");
    ImmutableList.Builder<SkyKey> keys = ImmutableList.builder();
    for (int i = 0; i < count; i++) {
      moduleFile.append("http_repo(name = 'repo%d')\n".formatted(i));
      keys.add(
          RepositoryDirectoryValue.key(
              RepositoryName.createUnvalidated("+http_repo+repo" + i)));
    }
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(), moduleFile.toString());
    return keys.build();
  }

  private EvaluationResult<SkyValue> evaluateWithOneThread(ImmutableList<SkyKey> keys)
      throws InterruptedException {
    return evaluateWithOneThread(keys, /* keepGoing= */ true);
  }

  private EvaluationResult<SkyValue> evaluateWithOneThread(
      ImmutableList<SkyKey> keys, boolean keepGoing) throws InterruptedException {
    return evaluator.evaluate(
        keys,
        EvaluationContext.newBuilder()
            .setKeepGoing(keepGoing)
            .setParallelism(1)
            .setEventHandler(new StoredEventHandler())
            .build());
  }

  /** Waits until as many downloads as the latch counts are running at the same time. */
  private static void awaitOthers(CountDownLatch started) throws IOException, InterruptedException {
    started.countDown();
    if (!started.await(30, SECONDS)) {
      // The downloads after this one needn't wait as well.
      while (started.getCount() > 0) {
        started.countDown();
      }
      throw new IOException("the other downloads didn't start");
    }
  }

  @Test
  public void download_oneThread_reposDownloadAtTheSameTime() throws Exception {
    ImmutableList<SkyKey> keys = defineDownloadingRepos(3);
    CountDownLatch started = new CountDownLatch(3);
    setDownloader(unused -> awaitOthers(started));

    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys);

    assertThat(result.hasError()).isFalse();
    for (SkyKey key : keys) {
      assertThat(((Success) result.get(key)).root().getRelative("BUILD").exists()).isTrue();
    }
  }

  @Test
  public void download_oneThread_failureDoesNotAffectOtherRepos() throws Exception {
    ImmutableList<SkyKey> keys = defineDownloadingRepos(3);
    CountDownLatch started = new CountDownLatch(3);
    setDownloader(
        fileName -> {
          awaitOthers(started);
          if (fileName.equals("repo0")) {
            throw new IOException("no such file");
          }
        });

    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys);

    assertThat(result.getError(keys.get(0)).getException())
        .hasMessageThat()
        .contains("no such file");
    assertThat(result.get(keys.get(1))).isInstanceOf(Success.class);
    assertThat(result.get(keys.get(2))).isInstanceOf(Success.class);
  }

  @Test
  public void download_oneThread_noKeepGoing_failureStopsOtherDownloads() throws Exception {
    ImmutableList<SkyKey> keys = defineDownloadingRepos(3);
    CountDownLatch started = new CountDownLatch(3);
    CountDownLatch interrupted = new CountDownLatch(2);
    setDownloader(
        fileName -> {
          awaitOthers(started);
          if (fileName.equals("repo0")) {
            throw new IOException("no such file");
          }
          try {
            // Only an interrupt ends this early.
            SECONDS.sleep(60);
          } catch (InterruptedException e) {
            interrupted.countDown();
            throw e;
          }
        });

    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys, /* keepGoing= */ false);

    assertThat(result.getError().getException()).hasMessageThat().contains("no such file");
    // No download outlives the evaluation, as it would write to the directory of the next fetch.
    assertThat(interrupted.getCount()).isEqualTo(0);

    // The stopped fetches didn't fail, so they can be done again.
    setDownloader(unused -> {});
    result = evaluateWithOneThread(keys.subList(1, 3), /* keepGoing= */ false);
    assertThat(result.hasError()).isFalse();
  }

  @Test
  public void download_oneThread_interruptStopsDownloadsAndAllowsRefetch() throws Exception {
    ImmutableList<SkyKey> keys = defineDownloadingRepos(3);
    CountDownLatch started = new CountDownLatch(3);
    CountDownLatch interrupted = new CountDownLatch(3);
    Thread evaluatingThread = Thread.currentThread();
    AtomicBoolean interruptSent = new AtomicBoolean();
    setDownloader(
        unused -> {
          try {
            awaitOthers(started);
            if (interruptSent.compareAndSet(false, true)) {
              evaluatingThread.interrupt();
            }
            new CountDownLatch(1).await();
          } finally {
            interrupted.countDown();
          }
        });

    assertThrows(InterruptedException.class, () -> evaluateWithOneThread(keys));
    // No download outlives the evaluation, as it would write to the directory of the next fetch.
    assertThat(interrupted.getCount()).isEqualTo(0);

    setDownloader(unused -> {});
    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys);
    assertThat(result.hasError()).isFalse();
  }

  @Test
  public void download_oneThread_extensionsDownloadAtTheSameTime() throws Exception {
    scratch.file(rootPath.getRelative("BUILD").getPathString());
    scratch.file(
        rootPath.getRelative("ext.bzl").getPathString(),
        "def _repo_impl(ctx):",
        "    ctx.file('BUILD', ctx.attr.content)",
        "_repo = repository_rule(implementation = _repo_impl, attrs = {'content': attr.string()})",
        "def _ext_impl(ctx):",
        "    ctx.download('https://example.com/ext', 'file')",
        "    _repo(name = 'repo', content = ctx.read('file'))",
        "ext1 = module_extension(implementation = _ext_impl)",
        "ext2 = module_extension(implementation = _ext_impl)",
        "ext3 = module_extension(implementation = _ext_impl)");
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(),
        "ext1 = use_extension('//:ext.bzl', 'ext1')",
        "use_repo(ext1, repo1 = 'repo')",
        "ext2 = use_extension('//:ext.bzl', 'ext2')",
        "use_repo(ext2, repo2 = 'repo')",
        "ext3 = use_extension('//:ext.bzl', 'ext3')",
        "use_repo(ext3, repo3 = 'repo')");
    CountDownLatch started = new CountDownLatch(3);
    setDownloader(unused -> awaitOthers(started));

    ImmutableList<SkyKey> keys =
        ImmutableList.of(
            RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("+ext1+repo")),
            RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("+ext2+repo")),
            RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("+ext3+repo")));
    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys);

    assertThat(result.hasError()).isFalse();
    for (SkyKey key : keys) {
      assertThat(
              new String(
                  FileSystemUtils.readContentAsLatin1(
                      ((Success) result.get(key)).root().getRelative("BUILD"))))
          .isEqualTo("# downloaded");
    }
  }

  @Test
  public void download_oneThread_limitsDownloads() throws Exception {
    // Once no more fetch may wait without a thread, the only thread waits for one more download,
    // and so can its spare.
    int limit = DownloadManager.MAX_YIELDED_FETCHES + 1;
    ImmutableList<SkyKey> keys = defineDownloadingRepos(limit + 50);
    CountDownLatch started = new CountDownLatch(limit);
    AtomicInteger running = new AtomicInteger();
    AtomicInteger maxRunning = new AtomicInteger();
    setDownloader(
        unused -> {
          maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
          awaitOthers(started);
          // Gives a download over the limit the time to start.
          Thread.sleep(100);
          running.decrementAndGet();
        });

    EvaluationResult<SkyValue> result = evaluateWithOneThread(keys);

    assertThat(result.hasError()).isFalse();
    assertThat(maxRunning.get()).isIn(Range.closed(limit, limit + 1));
  }

  /** What a program does that a repo rule executes. */
  @FunctionalInterface
  private interface Program {
    void run(String repoName) throws IOException, InterruptedException;
  }

  /** Makes {@code repository_ctx.execute} run the given program, and counts the running ones. */
  private void setProgram(AtomicInteger running, Program program) {
    RepositoryRemoteExecutor executor =
        (arguments, inputFiles, executionProperties, environment, workingDirectory, timeout) -> {
          running.incrementAndGet();
          try {
            program.run(arguments.getFirst());
          } finally {
            running.decrementAndGet();
          }
          return new ExecutionResult(/* exitCode= */ 0, new byte[0], new byte[0]);
        };
    delegatorFunction.setRepositoryRemoteExecutor(executor);
  }

  /**
   * Defines the repos 'repo0' to 'repoN', whose rule reports the progress 'ready' and then runs the
   * given lines.
   */
  private ImmutableList<SkyKey> defineExecutingRepos(int count, String... implLines)
      throws Exception {
    PrecomputedValue.STARLARK_SEMANTICS.set(
        differencer,
        StarlarkSemantics.builder()
            .setBool(BuildLanguageOptions.EXPERIMENTAL_REPO_REMOTE_EXEC, true)
            .build());
    PrecomputedValue.REMOTE_EXECUTION_ENABLED.set(differencer, true);
    scratch.file(rootPath.getRelative("BUILD").getPathString());
    scratch.file(
        rootPath.getRelative("repo_rule.bzl").getPathString(),
        "def _impl(ctx):",
        "    ctx.report_progress('ready')",
        "    " + String.join("\n    ", implLines),
        "    ctx.file('BUILD')",
        "program_repo = repository_rule(implementation = _impl, remotable = True)");
    StringBuilder moduleFile =
        new StringBuilder("program_repo = use_repo_rule('//:repo_rule.bzl', 'program_repo')\n");
    ImmutableList.Builder<SkyKey> keys = ImmutableList.builder();
    for (int i = 0; i < count; i++) {
      moduleFile.append("program_repo(name = 'repo%d')\n".formatted(i));
      keys.add(
          RepositoryDirectoryValue.key(
              RepositoryName.createUnvalidated("+program_repo+repo" + i)));
    }
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(), moduleFile.toString());
    return keys.build();
  }

  /** Evaluates the keys, and counts down the latch for each repo rule that reports 'ready'. */
  private EvaluationResult<SkyValue> evaluate(
      ImmutableList<SkyKey> keys, int parallelism, boolean keepGoing, CountDownLatch ready)
      throws InterruptedException {
    return evaluate(
        keys, parallelism, keepGoing, ready, UnnecessaryTemporaryStateDropperReceiver.NULL);
  }

  private EvaluationResult<SkyValue> evaluate(
      ImmutableList<SkyKey> keys,
      int parallelism,
      boolean keepGoing,
      CountDownLatch ready,
      UnnecessaryTemporaryStateDropperReceiver dropperReceiver)
      throws InterruptedException {
    ExtendedEventHandler eventHandler =
        new ExtendedEventHandler() {
          @Override
          public void handle(Event event) {}

          @Override
          public void post(Postable post) {
            if (post instanceof FetchProgress progress && progress.getProgress().equals("ready")) {
              ready.countDown();
            }
          }
        };
    return evaluator.evaluate(
        keys,
        EvaluationContext.newBuilder()
            .setKeepGoing(keepGoing)
            .setParallelism(parallelism)
            .setEventHandler(eventHandler)
            .setUnnecessaryTemporaryStateDropperReceiver(dropperReceiver)
            .build());
  }

  /**
   * Waits until the repo rules are ready. If programs held their Skyframe threads, some rules would
   * never start. The timeout only turns that hang into an error, once for all programs.
   */
  private static void awaitReady(CountDownLatch ready) throws IOException, InterruptedException {
    if (!ready.await(30, TimeUnit.SECONDS)) {
      while (ready.getCount() > 0) {
        ready.countDown();
      }
      throw new IOException("the other repo rules did not start");
    }
  }

  @Test
  public void execute_manyRepos_programsHoldNoThreadButStayLimited() throws Exception {
    int parallelism = 2;
    int repos = 9;
    ImmutableList<SkyKey> keys =
        defineExecutingRepos(repos, "ctx.execute([ctx.original_name])");
    CountDownLatch allReady = new CountDownLatch(repos);
    CountDownLatch allowedAtOnce = new CountDownLatch(parallelism);
    AtomicInteger running = new AtomicInteger();
    AtomicInteger maxRunning = new AtomicInteger();
    setProgram(
        running,
        unused -> {
          maxRunning.accumulateAndGet(running.get(), Math::max);
          allowedAtOnce.countDown();
          allowedAtOnce.await();
          awaitReady(allReady);
          maxRunning.accumulateAndGet(running.get(), Math::max);
        });

    EvaluationResult<SkyValue> result =
        evaluate(keys, parallelism, /* keepGoing= */ true, allReady);

    assertThat(result.hasError()).isFalse();
    for (SkyKey key : keys) {
      assertThat(((Success) result.get(key)).root().getRelative("BUILD").exists()).isTrue();
    }
    assertThat(maxRunning.get()).isEqualTo(parallelism);
  }

  @Test
  public void execute_failedProgram_failsOnlyItsRepo() throws Exception {
    ImmutableList<SkyKey> keys = defineExecutingRepos(3, "ctx.execute([ctx.original_name])");
    CountDownLatch allReady = new CountDownLatch(3);
    setProgram(
        new AtomicInteger(),
        repoName -> {
          awaitReady(allReady);
          if (repoName.equals("repo0")) {
            throw new IOException("no such program");
          }
        });

    EvaluationResult<SkyValue> result =
        evaluate(keys, /* parallelism= */ 1, /* keepGoing= */ true, allReady);

    assertThat(result.getError(keys.get(0)).getException())
        .hasMessageThat()
        .contains("no such program");
    assertThat(result.get(keys.get(1))).isInstanceOf(Success.class);
    assertThat(result.get(keys.get(2))).isInstanceOf(Success.class);
  }

  @Test
  public void execute_noKeepGoing_failureStopsOtherPrograms() throws Exception {
    ImmutableList<SkyKey> keys = defineExecutingRepos(5, "ctx.execute([ctx.original_name])");
    CountDownLatch allReady = new CountDownLatch(5);
    CountDownLatch bothRunning = new CountDownLatch(2);
    AtomicReference<String> failedRepo = new AtomicReference<>();
    AtomicInteger running = new AtomicInteger();
    setProgram(
        running,
        repoName -> {
          bothRunning.countDown();
          bothRunning.await();
          awaitReady(allReady);
          if (failedRepo.compareAndSet(null, repoName)) {
            throw new IOException("no such program");
          }
          // Only an interrupt ends the others.
          new CountDownLatch(1).await();
        });

    EvaluationResult<SkyValue> result =
        evaluate(keys, /* parallelism= */ 2, /* keepGoing= */ false, allReady);

    assertThat(result.getError().getException()).hasMessageThat().contains("no such program");
    // No program outlives the evaluation, as it could write to the directory of the next fetch.
    assertThat(running.get()).isEqualTo(0);

    // The stopped fetches didn't fail, so they can be done again.
    setProgram(running, unused -> {});
    ImmutableList<SkyKey> stoppedKeys =
        keys.stream()
            .filter(
                key ->
                    !((RepositoryName) key.argument()).getName().endsWith("+" + failedRepo.get()))
            .collect(toImmutableList());
    assertThat(stoppedKeys).hasSize(4);
    result =
        evaluate(
            stoppedKeys, /* parallelism= */ 2, /* keepGoing= */ false, new CountDownLatch(0));
    assertThat(result.hasError()).isFalse();
  }

  @Test
  public void execute_interrupt_stopsProgramsAndAllowsRefetch() throws Exception {
    ImmutableList<SkyKey> keys = defineExecutingRepos(5, "ctx.execute([ctx.original_name])");
    CountDownLatch allReady = new CountDownLatch(5);
    AtomicInteger running = new AtomicInteger();
    AtomicReference<Thread> threadToInterrupt = new AtomicReference<>(Thread.currentThread());
    setProgram(
        running,
        unused -> {
          awaitReady(allReady);
          // Another program can start before it is stopped too. It must not interrupt the refetch.
          Thread thread = threadToInterrupt.getAndSet(null);
          if (thread != null) {
            thread.interrupt();
          }
          new CountDownLatch(1).await();
        });

    // One program is running and the others wait until they may start.
    assertThrows(
        InterruptedException.class,
        () -> evaluate(keys, /* parallelism= */ 1, /* keepGoing= */ true, allReady));
    assertThat(running.get()).isEqualTo(0);

    setProgram(running, unused -> {});
    EvaluationResult<SkyValue> result =
        evaluate(keys, /* parallelism= */ 1, /* keepGoing= */ true, new CountDownLatch(0));
    assertThat(result.hasError()).isFalse();
  }

  @Test
  public void execute_skyframeRestarts_runsEachProgramOnce() throws Exception {
    // Reading a label needs a Skyframe restart too.
    ImmutableList<SkyKey> keys =
        defineExecutingRepos(
            3,
            "ctx.execute(['first'])",
            "ctx.read(Label('//:' + ctx.original_name + '.txt'))",
            "ctx.execute(['second'])");
    for (int i = 0; i < 3; i++) {
      scratch.file(rootPath.getRelative("repo" + i + ".txt").getPathString());
    }
    CountDownLatch allReady = new CountDownLatch(3);
    AtomicInteger first = new AtomicInteger();
    AtomicInteger second = new AtomicInteger();
    setProgram(
        new AtomicInteger(),
        name -> {
          awaitReady(allReady);
          (name.equals("first") ? first : second).incrementAndGet();
        });

    EvaluationResult<SkyValue> result =
        evaluate(keys, /* parallelism= */ 1, /* keepGoing= */ true, allReady);

    assertThat(result.hasError()).isFalse();
    assertThat(first.get()).isEqualTo(3);
    assertThat(second.get()).isEqualTo(3);
  }

  @Test
  public void execute_stateDroppedUnderMemoryPressure_fetchesAgain() throws Exception {
    ImmutableList<SkyKey> keys = defineExecutingRepos(1, "ctx.execute([ctx.original_name])");
    AtomicReference<UnnecessaryTemporaryStateDropper> dropper = new AtomicReference<>();
    AtomicInteger started = new AtomicInteger();
    AtomicInteger running = new AtomicInteger();
    AtomicInteger maxRunning = new AtomicInteger();
    setProgram(
        running,
        unused -> {
          maxRunning.accumulateAndGet(running.get(), Math::max);
          if (started.incrementAndGet() == 1) {
            // Dropping the state waits for this program to end, so it can't happen here.
            Thread.startVirtualThread(() -> dropper.get().drop());
            new CountDownLatch(1).await();
          }
        });

    EvaluationResult<SkyValue> result =
        evaluate(
            keys,
            /* parallelism= */ 1,
            /* keepGoing= */ true,
            new CountDownLatch(0),
            new UnnecessaryTemporaryStateDropperReceiver() {
              @Override
              public void onEvaluationStarted(UnnecessaryTemporaryStateDropper newDropper) {
                dropper.set(newDropper);
              }

              @Override
              public void onEvaluationFinished() {}
            });

    assertThat(result.hasError()).isFalse();
    assertThat(started.get()).isEqualTo(2);
    assertThat(maxRunning.get()).isEqualTo(1);
  }

  @Test
  public void testFetchReadingManyFiles_previousDepsNotPrefetchedAtEveryRestart()
      throws Exception {
    ImmutableList<SkyKey> fileKeys = setUpRepoReadingFiles(20);
    var prefetchedDeps = ConcurrentHashMultiset.<SkyKey>create();
    evaluator.injectGraphTransformerForTesting(
        NotifyingHelper.makeNotifyingTransformer(
            (key, type, order, context) -> {
              if (type == EventType.GET_BATCH
                  && context == Reason.PREFETCH
                  && fileKeys.contains(key)) {
                prefetchedDeps.add(key);
              }
            }));

    assertThat(fetchRepoReadingFiles()).isEqualTo("0".repeat(20));

    // They are read once more when the fetch is done.
    assertThat(prefetchedDeps).containsNoDuplicates();
  }

  @Test
  public void testFetchReadingManyFiles_refetchedIfAnyFileChanges() throws Exception {
    ImmutableList<SkyKey> fileKeys = setUpRepoReadingFiles(5);
    assertThat(fetchRepoReadingFiles()).isEqualTo("00000");
    assertThat(
            evaluator
                .getExistingEntryAtCurrentlyEvaluatingVersion(READING_REPO_KEY)
                .getDirectDeps())
        .containsAtLeastElementsIn(fileKeys)
        .inOrder();

    var contents = new StringBuilder("00000");
    for (int i = 0; i < fileKeys.size(); i++) {
      var file = (RootedPath) fileKeys.get(i).argument();
      scratch.overwriteFile(file.asPath().getPathString(), "1");
      differencer.invalidate(ImmutableList.of(FileStateValue.key(file)));
      contents.setCharAt(i, '1');
      assertThat(fetchRepoReadingFiles()).isEqualTo(contents.toString());
    }
  }

  /**
   * Sets up a repo that reads the given number of files, one after the other, and returns the keys
   * of these files in that order.
   */
  private ImmutableList<SkyKey> setUpRepoReadingFiles(int count) throws Exception {
    scratch.file(rootPath.getRelative("BUILD").getPathString());
    scratch.file(
        rootPath.getRelative("repo_rule.bzl").getPathString(),
        "def _impl(repo_ctx):",
        "    contents = ''",
        "    for i in range(repo_ctx.attr.count):",
        "        file = repo_ctx.workspace_root.get_child('file%d' % i)",
        "        contents += repo_ctx.read(file).strip()",
        "    repo_ctx.file('BUILD')",
        "    repo_ctx.file('contents', contents)",
        "reading_repo = repository_rule(",
        "    implementation = _impl,",
        "    attrs = {'count': attr.int()},",
        ")");
    scratch.overwriteFile(
        rootPath.getRelative("MODULE.bazel").getPathString(),
        "reading_repo = use_repo_rule('//:repo_rule.bzl', 'reading_repo')",
        "reading_repo(name = 'reading', count = %d)".formatted(count));
    var fileKeys = ImmutableList.<SkyKey>builder();
    for (int i = 0; i < count; i++) {
      Path file = scratch.file(rootPath.getRelative("file" + i).getPathString(), "0");
      fileKeys.add(
          FileValue.key(
              RootedPath.toRootedPath(Root.fromPath(rootPath), file.relativeTo(rootPath))));
    }
    return fileKeys.build();
  }

  /** Fetches the repo of {@link #setUpRepoReadingFiles} and returns what it read. */
  private String fetchRepoReadingFiles() throws Exception {
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(new StoredEventHandler())
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(READING_REPO_KEY), evaluationContext);
    assertThat(result.hasError()).isFalse();
    Path repoRoot = ((Success) result.get(READING_REPO_KEY)).root().asPath();
    return FileSystemUtils.readContent(repoRoot.getRelative("contents"), ISO_8859_1);
  }

  @Test
  public void loadRepositoryNotDefined() throws Exception {
    // WORKSPACE is empty
    scratch.overwriteFile(rootPath.getRelative("MODULE.bazel").getPathString(), "");

    StoredEventHandler eventHandler = new StoredEventHandler();
    SkyKey key = RepositoryDirectoryValue.key(RepositoryName.createUnvalidated("foo"));
    // Make it be evaluated every time, as we are testing evaluation.
    differencer.invalidate(ImmutableSet.of(key));
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(key), evaluationContext);
    assertThat(result.hasError()).isFalse();
    RepositoryDirectoryValue repositoryDirectoryValue = (RepositoryDirectoryValue) result.get(key);
    assertThat(repositoryDirectoryValue).isInstanceOf(Failure.class);
    assertThat(((Failure) repositoryDirectoryValue).errorMsg())
        .contains("Repository '@@foo' is not defined");
  }

  @Test
  public void loadInvisibleRepository() throws Exception {
    StoredEventHandler eventHandler = new StoredEventHandler();
    SkyKey key =
        RepositoryDirectoryValue.key(
            RepositoryName.createUnvalidated("foo")
                .toNonVisible(RepositoryName.createUnvalidated("fake_owner_repo")));
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(key), evaluationContext);

    assertThat(result.hasError()).isFalse();
    RepositoryDirectoryValue repositoryDirectoryValue = (RepositoryDirectoryValue) result.get(key);
    assertThat(repositoryDirectoryValue).isInstanceOf(Failure.class);
    assertThat(((Failure) repositoryDirectoryValue).errorMsg())
        .contains("No repository visible as '@foo' from repository '@@fake_owner_repo'");
  }

  @Test
  public void loadInvisibleRepositoryFromMain() throws Exception {
    // Create the WORKSPACE file to trigger error message for WORKSPACE deprecation.
    scratch.file(rootPath.getRelative("WORKSPACE").getPathString());
    StoredEventHandler eventHandler = new StoredEventHandler();
    SkyKey key =
        RepositoryDirectoryValue.key(
            RepositoryName.createUnvalidated("foo").toNonVisible(RepositoryName.MAIN));
    EvaluationContext evaluationContext =
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(8)
            .setEventHandler(eventHandler)
            .build();
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(key), evaluationContext);

    assertThat(result.hasError()).isFalse();
    RepositoryDirectoryValue repositoryDirectoryValue = (RepositoryDirectoryValue) result.get(key);
    assertThat(repositoryDirectoryValue).isInstanceOf(Failure.class);
    assertThat(((Failure) repositoryDirectoryValue).errorMsg())
        .contains("No repository visible as '@foo' from main repository");
  }
}
