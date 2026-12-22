// Copyright 2024 The Bazel Authors. All rights reserved.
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

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.io.FileSymlinkInfiniteExpansionException;
import com.google.devtools.build.lib.packages.Globber;
import com.google.devtools.build.lib.packages.Globber.Operation;
import com.google.devtools.build.lib.skyframe.GlobsValue.GlobRequest;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.skyframe.ErrorInfo;
import com.google.devtools.build.skyframe.EvaluationResult;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionName;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.util.Arrays;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class GlobsFunctionTest extends GlobTestBase {
  @Override
  protected void createGlobSkyFunction(Map<SkyFunctionName, SkyFunction> skyFunctions) {
    skyFunctions.put(SkyFunctions.GLOBS, new GlobsFunction());
  }

  @Override
  protected void assertSingleGlobMatches(
      String pattern, Globber.Operation globberOperation, String... expecteds) throws Exception {
    assertThat(runSingleGlob(pattern, globberOperation)).isEqualTo(valueOf(expecteds));
  }

  private static GlobsValue valueOf(String... matches) {
    return new GlobsValue(
        Arrays.stream(matches).map(PathFragment::create).collect(toImmutableSet()));
  }

  @Override
  protected GlobsValue runSingleGlob(String pattern, Globber.Operation globberOperation)
      throws Exception {
    GlobRequest globRequest = GlobRequest.create(pattern, globberOperation);
    return queryGlobsValue(
        GlobsValue.key(PKG_ID, Root.fromPath(root), ImmutableSet.of(globRequest)));
  }

  private GlobsValue queryGlobsValue(GlobsValue.Key globsKey) throws Exception {
    EvaluationResult<SkyValue> result =
        evaluator.evaluate(ImmutableList.of(globsKey), EVALUATION_OPTIONS);
    if (result.hasError()) {
      throw result.getError().getException();
    }

    SkyValue skyValue = result.get(globsKey);
    assertThat(skyValue).isInstanceOf(GlobsValue.class);
    return (GlobsValue) skyValue;
  }

  @Override
  protected void assertIllegalPattern(String pattern) {
    assertThrows(
        "invalid pattern not detected: " + pattern,
        InvalidGlobPatternException.class,
        () -> GlobsValue.GlobRequest.create(pattern, Globber.Operation.FILES_AND_DIRS));
  }

  @Override
  protected GlobsValue.Key createdGlobRelatedSkyKey(
      String pattern, Globber.Operation globberOperation) throws InvalidGlobPatternException {
    return GlobsValue.key(
        PKG_ID,
        Root.fromPath(root),
        ImmutableSet.of(GlobRequest.create(pattern, globberOperation)));
  }

  @Override
  protected void assertSubpackageMatches(String pattern, String... expecteds) throws Exception {
    assertSingleGlobMatches(pattern, Globber.Operation.SUBPACKAGES, expecteds);
  }

  // The test cases below cover scenario when there are multiple GlobRequests defined.
  @Test
  public void testGlobs_allGlobRequestsAllSucceeds() throws Exception {
    GlobRequest globRequest1 = GlobRequest.create("foo/barnacle/**", Operation.FILES_AND_DIRS);
    GlobRequest globRequest2 = GlobRequest.create("foo/bar/**", Operation.FILES);
    GlobRequest globRequest3 = GlobRequest.create("a2/**", Operation.SUBPACKAGES);

    GlobsValue globsValue =
        queryGlobsValue(
            GlobsValue.key(
                PKG_ID,
                Root.fromPath(root),
                ImmutableSet.of(globRequest1, globRequest2, globRequest3)));
    assertThat(globsValue)
        .isEqualTo(valueOf("a2/b2", "foo/barnacle", "foo/barnacle/wiz", "foo/bar/wiz/file"));
  }

  @Test
  public void testGlobs_oneGoodAndOneGlobUnboundedSymlink() throws Exception {
    pkgPath.getRelative("parent/sub").createDirectoryAndParents();
    FileSystemUtils.ensureSymbolicLink(
        pkgPath.getRelative("parent/sub/symlink"), pkgPath.getRelative("parent"));

    GlobRequest unboundedSymlinksGlobRequest =
        GlobRequest.create("parent/sub/*", Operation.FILES_AND_DIRS);
    GlobRequest goodGlobRequest = GlobRequest.create("foo/bar/**", Operation.FILES);

    GlobsValue.Key globsKey =
        GlobsValue.key(
            PKG_ID,
            Root.fromPath(root),
            ImmutableSet.of(unboundedSymlinksGlobRequest, goodGlobRequest));
    EvaluationResult<GlobValue> result =
        evaluator.evaluate(ImmutableList.of(globsKey), EVALUATION_OPTIONS);

    assertThat(result.hasError()).isTrue();
    ErrorInfo errorInfo = result.getError(globsKey);
    assertThat(errorInfo.getException()).isInstanceOf(FileSymlinkInfiniteExpansionException.class);
    assertThat(errorInfo.getException()).hasMessageThat().contains("Infinite symlink expansion");
  }

  @Test
  public void testGlobs_externalRepoSkipsPackageLookupOfDirectoryWithoutBuildFile()
      throws Exception {
    RepositoryName repo = RepositoryName.createUnvalidated("ext+");
    Root repoRoot = Root.fromPath(externalRepoRoot(repo));
    PackageIdentifier extPkg = PackageIdentifier.create(repo, PathFragment.create("pkg"));
    Path extPkgPath = repoRoot.getRelative(extPkg.getPackageFragment());
    extPkgPath.getRelative("src/deep").createDirectoryAndParents();
    extPkgPath.getRelative("sub").createDirectoryAndParents();
    extPkgPath.getRelative("notpkg/BUILD").createDirectoryAndParents();
    for (String file :
        ImmutableList.of(
            "BUILD",
            "src/a.h",
            "src/deep/b.h",
            "sub/BUILD.bazel",
            "sub/c.h",
            "notpkg/BUILD/d.h")) {
      FileSystemUtils.createEmptyFile(extPkgPath.getRelative(file));
    }

    assertThat(queryGlobsValue(globsKey(extPkg, repoRoot, "**", Operation.FILES)))
        .isEqualTo(globsValue("BUILD", "src/a.h", "src/deep/b.h", "notpkg/BUILD/d.h"));
    assertThat(queryGlobsValue(globsKey(extPkg, repoRoot, "**", Operation.SUBPACKAGES)))
        .isEqualTo(globsValue("sub"));

    for (String dir : ImmutableList.of("src", "src/deep")) {
      PathFragment dirFragment = extPkg.getPackageFragment().getRelative(dir);
      assertThat(
              evaluator.getExistingEntryAtCurrentlyEvaluatingVersion(
                  PackageLookupValue.key(PackageIdentifier.create(repo, dirFragment))))
          .isNull();
      for (String buildFile : ImmutableList.of("BUILD", "BUILD.bazel")) {
        RootedPath buildFilePath =
            RootedPath.toRootedPath(repoRoot, dirFragment.getRelative(buildFile));
        assertThat(
                evaluator.getExistingEntryAtCurrentlyEvaluatingVersion(
                    FileValue.key(buildFilePath)))
            .isNull();
      }
    }
  }

  @Test
  public void testGlobs_externalRepoBuildFileAddedLater(
      @TestParameter({"BUILD", "BUILD.bazel"}) String buildFile,
      @TestParameter boolean throughSymlink)
      throws Exception {
    RepositoryName repo = RepositoryName.createUnvalidated("ext+");
    Root repoRoot = Root.fromPath(externalRepoRoot(repo));
    PackageIdentifier extPkg = PackageIdentifier.create(repo, PathFragment.create("pkg"));
    Path extPkgPath = repoRoot.getRelative(extPkg.getPackageFragment());
    extPkgPath.getRelative("src").createDirectoryAndParents();
    FileSystemUtils.createEmptyFile(extPkgPath.getRelative("src/a.h"));
    Path deep = extPkgPath.getRelative("src/deep");
    if (throughSymlink) {
      Path target = repoRoot.getRelative("target");
      target.createDirectoryAndParents();
      FileSystemUtils.ensureSymbolicLink(deep, target);
      deep = target;
    } else {
      deep.createDirectory();
    }
    FileSystemUtils.createEmptyFile(deep.getRelative("b.h"));
    // The pattern does not match the BUILD file, so only the package boundary changes the result.
    GlobsValue.Key key = globsKey(extPkg, repoRoot, "**/*.h", Operation.FILES);
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/a.h", "src/deep/b.h"));

    // The missing file needs a file state, because Bazel compares these with the file system to
    // find out that a fetched repository was modified and has to be fetched again.
    RootedPath buildFilePath =
        RootedPath.toRootedPathMaybeUnderRoot(
            deep.getRelative(buildFile),
            // FileFunction only knows the roots of the main repository when it resolves a symlink.
            throughSymlink ? ImmutableList.of() : ImmutableList.of(repoRoot));
    assertThat(
            evaluator.getExistingEntryAtCurrentlyEvaluatingVersion(
                FileStateValue.key(buildFilePath)))
        .isNotNull();

    FileSystemUtils.createEmptyFile(deep.getRelative(buildFile));
    invalidateFileState(buildFilePath);
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/a.h"));

    deep.getRelative(buildFile).delete();
    invalidateFileState(buildFilePath);
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/a.h", "src/deep/b.h"));
  }

  @Test
  public void testGlobs_externalRepoIncrementalChanges() throws Exception {
    RepositoryName repo = RepositoryName.createUnvalidated("ext+");
    Root repoRoot = Root.fromPath(externalRepoRoot(repo));
    PackageIdentifier extPkg = PackageIdentifier.create(repo, PathFragment.create("pkg"));
    Path src = repoRoot.getRelative("pkg/src");
    Path dir = src.getRelative("dir");
    dir.createDirectoryAndParents();
    FileSystemUtils.createEmptyFile(src.getRelative("kept.h"));
    FileSystemUtils.createEmptyFile(dir.getRelative("a.h"));
    Path otherPackage = repoRoot.getRelative("other");
    otherPackage.createDirectoryAndParents();
    FileSystemUtils.createEmptyFile(otherPackage.getRelative("BUILD"));
    FileSystemUtils.createEmptyFile(otherPackage.getRelative("linked.h"));
    GlobsValue.Key key = globsKey(extPkg, repoRoot, "**/*.h", Operation.FILES);
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/kept.h", "src/dir/a.h"));

    FileSystemUtils.createEmptyFile(dir.getRelative("b.h"));
    invalidateFileSystem();
    assertThat(queryGlobsValue(key))
        .isEqualTo(globsValue("src/kept.h", "src/dir/a.h", "src/dir/b.h"));

    dir.getRelative("a.h").delete();
    invalidateFileSystem();
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/kept.h", "src/dir/b.h"));

    // A file becomes a directory that the glob descends into.
    dir.getRelative("b.h").delete();
    dir.getRelative("b.h").createDirectory();
    FileSystemUtils.createEmptyFile(dir.getRelative("b.h/inner.h"));
    invalidateFileSystem();
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/kept.h", "src/dir/b.h/inner.h"));

    // A directory without a BUILD file becomes a symlink to one that has a BUILD file, so the glob
    // must no longer descend into it.
    dir.deleteTree();
    FileSystemUtils.ensureSymbolicLink(dir, otherPackage);
    invalidateFileSystem();
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/kept.h"));

    otherPackage.getRelative("BUILD").delete();
    invalidateFileSystem();
    assertThat(queryGlobsValue(key)).isEqualTo(globsValue("src/kept.h", "src/dir/linked.h"));
  }

  @Test
  public void testGlobs_externalRepoUnreadableSubpackage() throws Exception {
    RepositoryName repo = RepositoryName.createUnvalidated("ext+");
    Root repoRoot = Root.fromPath(externalRepoRoot(repo));
    PackageIdentifier extPkg = PackageIdentifier.create(repo, PathFragment.create("pkg"));
    Path sub = repoRoot.getRelative("pkg/src/sub");
    sub.createDirectoryAndParents();
    FileSystemUtils.createEmptyFile(repoRoot.getRelative("pkg/src/a.h"));
    FileSystemUtils.createEmptyFile(sub.getRelative("BUILD"));
    FileSystemUtils.createEmptyFile(sub.getRelative("b.h"));
    // The BUILD file can be found, but the directory cannot be listed.
    sub.chmod(0111);

    assertThat(queryGlobsValue(globsKey(extPkg, repoRoot, "**/*.h", Operation.FILES)))
        .isEqualTo(globsValue("src/a.h"));
  }

  private static GlobsValue.Key globsKey(
      PackageIdentifier packageId, Root packageRoot, String pattern, Operation operation)
      throws InvalidGlobPatternException {
    return GlobsValue.key(
        packageId, packageRoot, ImmutableSet.of(GlobRequest.create(pattern, operation)));
  }

  private static GlobsValue globsValue(String... matches) {
    return new GlobsValue(
        ImmutableList.copyOf(matches).stream().map(PathFragment::create).collect(toImmutableSet()));
  }

  @Test
  public void testGlobs_bothTwoGlobBothAreSymlinkCycles() throws Exception {
    pkgPath.getRelative("parent/sub1").createDirectoryAndParents();
    FileSystemUtils.ensureSymbolicLink(
        pkgPath.getRelative("parent/sub1/self1"), pkgPath.getRelative("parent"));
    GlobRequest symlinkGlobRequest1 = GlobRequest.create("parent/sub1/*", Operation.FILES_AND_DIRS);

    pkgPath.getRelative("parent/sub2").createDirectoryAndParents();
    FileSystemUtils.ensureSymbolicLink(
        pkgPath.getRelative("parent/sub2/self2"), pkgPath.getRelative("parent"));
    GlobRequest symlinkGlobRequest2 = GlobRequest.create("parent/sub2/*", Operation.FILES_AND_DIRS);

    GlobsValue.Key globsKey =
        GlobsValue.key(
            PKG_ID, Root.fromPath(root), ImmutableSet.of(symlinkGlobRequest1, symlinkGlobRequest2));
    EvaluationResult<GlobValue> result =
        evaluator.evaluate(ImmutableList.of(globsKey), EVALUATION_OPTIONS);

    assertThat(result.hasError()).isTrue();
    ErrorInfo errorInfo = result.getError(globsKey);
    assertThat(errorInfo.getException()).isInstanceOf(FileSymlinkInfiniteExpansionException.class);
    assertThat(errorInfo.getException()).hasMessageThat().contains("Infinite symlink expansion");

    // The two globs are evaluated in parallel inside GlobsFunction, so it is non-deterministic
    // which SymlinkInfiniteExpansionException is thrown and caught first. So this test only needs
    // to verify the output error is from either one of the SymlinkInfiniteExpansion errors.
    assertThat(((FileSymlinkInfiniteExpansionException) errorInfo.getException()).getChain())
        .containsAnyOf(
            RootedPath.toRootedPath(Root.fromPath(root), pkgPath.getRelative("parent/sub1/self1")),
            RootedPath.toRootedPath(Root.fromPath(root), pkgPath.getRelative("parent/sub2/self2")));
  }

  @Test
  public void testGlobs_changePruning() throws Exception {
    GlobsValue.Key key =
        GlobsValue.key(
            PKG_ID,
            Root.fromPath(root),
            ImmutableSet.of(
                GlobRequest.create("food/*.txt", Operation.FILES),
                GlobRequest.create("fool/*.txt", Operation.FILES)));
    Path food = pkgPath.getRelative("food");
    FileSystemUtils.createEmptyFile(food.getRelative("a.txt"));
    GlobsValue original = queryGlobsValue(key);

    // A new file that no glob matches gives an equal value. Skyframe then keeps the old one, so the
    // package is not loaded again.
    FileSystemUtils.createEmptyFile(food.getRelative("b.other"));
    invalidateDirectoryListing(food, Root.fromPath(root));
    assertThat(queryGlobsValue(key)).isSameInstanceAs(original);

    FileSystemUtils.createEmptyFile(food.getRelative("b.txt"));
    invalidateDirectoryListing(food, Root.fromPath(root));
    GlobsValue withNewMatch = queryGlobsValue(key);
    assertThat(withNewMatch).isEqualTo(valueOf("food/a.txt", "food/b.txt"));
    assertThat(withNewMatch).isNotEqualTo(original);

    // The number of matches stays the same, but one of them is another file.
    food.getRelative("b.txt").delete();
    FileSystemUtils.createEmptyFile(food.getRelative("c.txt"));
    invalidateDirectoryListing(food, Root.fromPath(root));
    GlobsValue withReplacedMatch = queryGlobsValue(key);
    assertThat(withReplacedMatch).isEqualTo(valueOf("food/a.txt", "food/c.txt"));
    assertThat(withReplacedMatch).isNotEqualTo(withNewMatch);
  }
}
