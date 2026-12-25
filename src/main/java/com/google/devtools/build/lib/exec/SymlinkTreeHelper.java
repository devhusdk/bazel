// Copyright 2014 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.exec;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.EnvironmentalExecException;
import com.google.devtools.build.lib.actions.ExecException;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FilesetOutputSymlink;
import com.google.devtools.build.lib.actions.InputMetadataProvider;
import com.google.devtools.build.lib.profiler.Profiler;
import com.google.devtools.build.lib.profiler.SilentCloseable;
import com.google.devtools.build.lib.server.FailureDetails.Execution.Code;
import com.google.devtools.build.lib.vfs.DigestUtils;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Helper class responsible for the symlink tree creation. Used to generate runfiles and fileset
 * symlink farms.
 */
public final class SymlinkTreeHelper {

  private final Path inputManifest;
  private final Path outputManifest;
  private final Path symlinkTreeRoot;
  private final String workspaceName;
  private final SharedRunfilesCopies sharedCopies;

  /**
   * Creates SymlinkTreeHelper instance. Can be used independently of SymlinkTreeAction.
   *
   * @param inputManifest exec path to the input runfiles manifest
   * @param outputManifest path to the output runfiles manifest
   * @param symlinkTreeRoot the root of the symlink tree to be created
   * @param workspaceName the name of the workspace, used to create the workspace subdirectory
   * @param sharedCopies the copies of files in other runfiles trees, used if the file system
   *     emulates symlinks to files with copies
   */
  public SymlinkTreeHelper(
      Path inputManifest,
      Path outputManifest,
      Path symlinkTreeRoot,
      String workspaceName,
      SharedRunfilesCopies sharedCopies) {
    // Do not indirect paths through overlay filesystems (such as the action filesystem or a
    // snapshotting filesystem), for a few reasons:
    // (1) we always want to create the symlinks on disk, even if the overlay filesystem creates
    //     them in memory (at the time of writing, no action filesystem implementations do so, but
    //     this may change in the future).
    // (2) current action filesystem implementations are not a true overlay filesystem, so errors
    //     might occur in an incremental build when the parent directory of a symlink exists on disk
    //     but not in memory (see https://github.com/bazelbuild/bazel/issues/24867).
    // (3) Changes made to a file referenced by a symlink tree should be reflected in the symlink
    //     tree without having to rebuild. Therefore, if a snapshotting file system is used, we must
    //     use the underlying non-snapshotting file system instead to create the symlink tree.
    this.inputManifest = inputManifest.forHostFileSystem();
    this.outputManifest = outputManifest.forHostFileSystem();
    this.symlinkTreeRoot = symlinkTreeRoot.forHostFileSystem();
    this.workspaceName = workspaceName;
    this.sharedCopies = sharedCopies;
  }

  /** The target of a symlink in the tree. */
  record SymlinkTarget(PathFragment path, SymlinkTargetType type) {}

  interface TargetFunction<T> {
    /** Obtains a symlink target from a T. */
    SymlinkTarget get(T value) throws IOException;
  }

  /**
   * Returns whether the file system requires the targets of symlinks to regular files to exist when
   * the symlinks are created.
   *
   * <p>This is the case on Windows unless {@code --windows_enable_symlinks} is set: the file system
   * emulates symlinks to files with copies, which requires the file to be present, and would
   * otherwise fall back to creating a junction, which can't be used to access a file.
   */
  public boolean requiresExistingFileTargets() {
    return !symlinkTreeRoot
        .getFileSystem()
        .supportsSymbolicLinksNatively(symlinkTreeRoot.asFragment());
  }

  /** Creates a symlink tree for a fileset by making VFS calls. */
  public void createFilesetSymlinks(Map<PathFragment, PathFragment> symlinkMap)
      throws ExecException {
    createSymlinks(
        symlinkMap,
        (path) -> new SymlinkTarget(path, SymlinkTargetType.UNSPECIFIED),
        (path) -> path,
        (path) -> false,
        (path) -> false);
  }

  /**
   * Creates a symlink tree for a runfiles by making VFS calls.
   *
   * @param symlinks the runfiles mapping
   * @param inputMetadataProvider provides metadata for the runfiles, which is used to determine the
   *     type of a symlink target on file systems that require it; runfiles without metadata are
   *     linked with an unspecified target type
   * @return whether the tree is complete. It isn't if the file system {@linkplain
   *     #requiresExistingFileTargets requires the targets of symlinks to files to exist} and a file
   *     doesn't exist. The tree then has to be created again to access the file through it once the
   *     file exists.
   */
  @CanIgnoreReturnValue
  public boolean createRunfilesSymlinks(
      Map<PathFragment, Artifact> symlinks, InputMetadataProvider inputMetadataProvider)
      throws ExecException {
    return createSymlinks(
        symlinks,
        (artifact) -> getRunfilesTarget(artifact, inputMetadataProvider),
        Artifact::getExecPath,
        // Junctions to tree artifacts can be created in advance, unresolved symlinks may dangle.
        (artifact) -> !artifact.isDirectory() && !artifact.isSymlink(),
        SymlinkTreeHelper::canShareCopy);
  }

  /**
   * Returns whether the runfiles trees can share one read-only copy of the file.
   *
   * <p>Source files of the main repository are excluded, since tests may edit their test data or a
   * copy of it that has the same attributes. They are usually small. Action outputs are read-only
   * anyway, and nothing should edit an external repository.
   */
  private static boolean canShareCopy(Artifact artifact) {
    return !artifact.isSymlink()
        && !artifact.isDirectory()
        && (!artifact.isSourceArtifact() || artifact.getRoot().isExternal());
  }

  private static SymlinkTarget getRunfilesTarget(
      Artifact artifact, InputMetadataProvider inputMetadataProvider) throws IOException {
    if (artifact.isSymlink()) {
      // Unresolved symlinks are created textually.
      return new SymlinkTarget(
          artifact.getPath().readSymbolicLink(), SymlinkTargetType.UNSPECIFIED);
    }
    return new SymlinkTarget(
        artifact.getPath().asFragment(), getTargetType(artifact, inputMetadataProvider));
  }

  private static SymlinkTargetType getTargetType(
      Artifact artifact, InputMetadataProvider inputMetadataProvider) throws IOException {
    if (artifact.isTreeArtifact()) {
      return SymlinkTargetType.DIRECTORY;
    }
    // A source artifact may be a directory, which can only be told apart from a file by its
    // metadata: the target may not exist on disk yet, e.g. if it lies in a repository restored
    // from the remote repo contents cache or is a remotely cached output.
    FileArtifactValue metadata = inputMetadataProvider.getInputMetadata(artifact);
    if (metadata == null) {
      return SymlinkTargetType.UNSPECIFIED;
    }
    return switch (metadata.getType()) {
      case REGULAR_FILE, SPECIAL_FILE -> SymlinkTargetType.FILE;
      case DIRECTORY -> SymlinkTargetType.DIRECTORY;
      case SYMLINK, NONEXISTENT -> SymlinkTargetType.UNSPECIFIED;
    };
  }

  /**
   * Creates a symlink tree.
   *
   * @param digestCacheKeyFn computes the key under which {@link DigestUtils} caches the digest of
   *     the file at the target path, if the key identifies that path
   * @param mustExistFn returns whether the tree is incomplete if the target doesn't exist, unless
   *     its type is {@link SymlinkTargetType#DIRECTORY}
   * @param canShareCopyFn returns whether a copy of the target can be shared with other trees
   * @return whether the tree is complete, see {@link #createRunfilesSymlinks}
   */
  private <T> boolean createSymlinks(
      Map<PathFragment, T> symlinkMap,
      TargetFunction<T> targetFn,
      Function<T, PathFragment> digestCacheKeyFn,
      Predicate<T> mustExistFn,
      Predicate<T> canShareCopyFn)
      throws ExecException {
    // Our strategy is to minimize mutating file system operations as much as possible. Ideally, if
    // there is an existing symlink tree with the expected contents, we don't make any changes. Our
    // algorithm goes as follows:
    //
    // 1. Create a tree structure that represents the entire set of paths that we want to exist. The
    //    tree structure contains a node for every intermediate directory. For example, this is the
    //    tree structure corresponding to the symlinks {"a/b/c": "foobar", "a/d/e": null}:
    //
    //      / b - c (symlink to "foobar")
    //    a
    //      \ d - e (empty file)
    //
    //    Note that we need to distinguish directories, symlinks, and empty files. In the Directory
    //    class below, we use two maps for that purpose: one for directories, and one for symlinks
    //    and empty files. This avoids having to create additional classes / objects to distinguish
    //    them.
    //
    // 2. Perform a depth-first traversal over the on-disk file system tree and make each directory
    //    match our expected directory layout. To that end, call readdir, and compare the result
    //    with the contents of the corresponding node in the in-memory tree.
    //
    //    For each Dirent entry in the readdir result:
    //    - If the entry is not in the current node, if the entry has an incompatible type, or if it
    //      is a symlink that points to the wrong location, delete the entry on disk (recursively).
    //      Where symlinks to files are emulated by copies, this includes a copy whose contents
    //      differ from its target, as editing the target doesn't change the copy.
    //    - Otherwise:
    //      - If the entry is a directory, recurse into that directory
    //      - In all cases, delete the entry in the current in-memory node.
    //
    // 3. For every remaining entry in the node, create the corresponding file, symlink, or
    //    directory on disk. If it is a directory, recurse into that directory.
    try (SilentCloseable c = Profiler.instance().profile("Create symlink tree")) {
      Directory<T> root = new Directory<>();
      PathFragment previousParent = PathFragment.EMPTY_FRAGMENT;
      Directory<T> parentDir = root;
      for (Map.Entry<PathFragment, T> entry : symlinkMap.entrySet()) {
        PathFragment path = entry.getKey();
        checkArgument(!path.isEmpty() && !path.isAbsolute(), path);
        PathFragment parent = path.getParentDirectory();
        if (!parent.equals(previousParent)) {
          // walk creates intermediate directory nodes as a side effect.
          parentDir = root.walk(parent);
          previousParent = parent;
        }
        parentDir.addSymlink(path.getBaseName(), entry.getValue());
      }
      CopiedTreeChecker<T> copiedTreeChecker =
          requiresExistingFileTargets()
              ? new CopiedTreeChecker<>(targetFn, digestCacheKeyFn, mustExistFn, canShareCopyFn)
              : null;
      root.syncTreeRecursively(symlinkTreeRoot, targetFn, copiedTreeChecker);
      createWorkspaceSubdirectory();
      return copiedTreeChecker == null || !copiedTreeChecker.hasMissingFiles;
    } catch (IOException e) {
      throw new EnvironmentalExecException(e, Code.SYMLINK_TREE_CREATION_IO_EXCEPTION);
    }
  }

  /**
   * Creates a minimal runfiles directory containing only the output manifest and the workspace
   * subdirectory. This is the expected state with --noenable_runfiles or --nobuild_runfile_links.
   */
  public void createMinimalRunfilesDirectory() throws ExecException {
    clearRunfilesDirectory();
    linkManifest();
    createWorkspaceSubdirectory();
  }

  /** Deletes the contents of the runfiles directory. */
  private void clearRunfilesDirectory() throws ExecException {
    try (SilentCloseable c = Profiler.instance().profile("Clear symlink tree")) {
      symlinkTreeRoot.deleteTreesBelow();
    } catch (IOException e) {
      throw new EnvironmentalExecException(e, Code.SYMLINK_TREE_DELETION_IO_EXCEPTION);
    }
  }

  /** Links the output manifest to the input manifest. */
  public void linkManifest() throws ExecException {
    // TODO(b/443703909): This should probably be a copy, not a symlink.
    try {
      if (requiresExistingFileTargets()
          && isUpToDateCopy(outputManifest, inputManifest, inputManifest.asFragment())) {
        return;
      }
      outputManifest.delete();
      outputManifest.createSymbolicLink(inputManifest);
    } catch (IOException e) {
      throw new EnvironmentalExecException(e, Code.SYMLINK_TREE_MANIFEST_LINK_IO_EXCEPTION);
    }
  }

  public void createWorkspaceSubdirectory() throws ExecException {
    // Always create the subdirectory corresponding to the workspace (i.e., the main repository).
    // This is required by tests as their working directory, even with --noenable_runfiles. But if
    // the test action creates the directory and then proceeds to execute the test spawn, this logic
    // would remove it. For the sake of consistency, always create the directory instead.
    try {
      symlinkTreeRoot.getRelative(workspaceName).createDirectory();
    } catch (IOException e) {
      throw new EnvironmentalExecException(e, Code.SYMLINK_TREE_CREATION_IO_EXCEPTION);
    }
  }

  /**
   * Processes a list of fileset symlinks into a map that can be passed to {@link
   * com.google.devtools.build.lib.vfs.OutputService#createSymlinkTree}.
   *
   * <p>By convention, all symlinks are placed under a directory with the given workspace name.
   */
  static ImmutableMap<PathFragment, PathFragment> processFilesetLinks(
      ImmutableList<FilesetOutputSymlink> links, String workspaceName) {
    PathFragment root = PathFragment.create(workspaceName);
    var symlinks = ImmutableMap.<PathFragment, PathFragment>builderWithExpectedSize(links.size());
    for (FilesetOutputSymlink symlink : links) {
      symlinks.put(root.getRelative(symlink.name()), symlink.target().getPath().asFragment());
    }
    // Fileset links are already deduplicated by name in SkyframeFilesetManifestAction.
    return symlinks.buildOrThrow();
  }

  /**
   * Returns whether {@code copy} is a regular file with the same contents as {@code target}.
   *
   * <p>The contents have to be compared since the metadata of the two files doesn't tell whether
   * the target has changed since it was copied: an edit can keep the size, and a copy has the
   * modification time of its target, which is the same for all files from a reproducible archive.
   * The digests are cached by {@link DigestUtils}, which notices changes by the change time of a
   * file, so that unchanged files aren't read again.
   *
   * @param targetDigestCacheKey the key under which the digest of the target is cached
   */
  private static boolean isUpToDateCopy(Path copy, Path target, PathFragment targetDigestCacheKey)
      throws IOException {
    FileStatus copyStat = copy.statIfFound(Symlinks.NOFOLLOW);
    if (copyStat == null || !copyStat.isFile()) {
      return false;
    }
    FileStatus targetStat = target.statIfFound();
    // Fast digests aren't used as they come from extended attributes, which Windows doesn't have.
    if (targetStat == null
        || !targetStat.isFile()
        || copyStat.getSize() != targetStat.getSize()) {
      return false;
    }
    byte[] targetDigest =
        DigestUtils.manuallyComputeDigest(targetDigestCacheKey, target, targetStat);
    byte[] copyDigest;
    try {
      copyDigest = DigestUtils.manuallyComputeDigest(copy, copyStat);
    } catch (IOException e) {
      // It is unknown what the copy contains, so it has to be replaced.
      return false;
    }
    return Arrays.equals(copyDigest, targetDigest);
  }

  /**
   * Creates the entries of a tree, and determines which existing ones can be kept, on a file system
   * that emulates symlinks to regular files with copies (see {@link #requiresExistingFileTargets}).
   */
  private final class CopiedTreeChecker<T> {
    private final TargetFunction<T> targetFn;
    private final Function<T, PathFragment> digestCacheKeyFn;
    private final Predicate<T> mustExistFn;
    private final Predicate<T> canShareCopyFn;

    /**
     * Whether the links in the tree are known to be junctions. The output manifest is linked in the
     * same way as the files in the tree and thus only a regular file if the tree was last updated
     * by copying files. Otherwise the tree may contain symlinks to files, which can't be told apart
     * from junctions but don't work if their target has become a directory.
     */
    private final boolean linksAreJunctions;

    /** Whether there is a junction in place of a file that doesn't exist. */
    private boolean hasMissingFiles = false;

    CopiedTreeChecker(
        TargetFunction<T> targetFn,
        Function<T, PathFragment> digestCacheKeyFn,
        Predicate<T> mustExistFn,
        Predicate<T> canShareCopyFn)
        throws IOException {
      this.targetFn = targetFn;
      this.digestCacheKeyFn = digestCacheKeyFn;
      this.mustExistFn = mustExistFn;
      this.canShareCopyFn = canShareCopyFn;
      this.linksAreJunctions = outputManifest.isFile(Symlinks.NOFOLLOW);
    }

    /** Returns whether an entry is what would be created for the given value. */
    boolean isUpToDate(Path entry, Dirent.Type type, @Nullable T value) throws IOException {
      if (value == null) {
        // The file may be a copy from when there was a target.
        return type == Dirent.Type.FILE && entry.getFileSize(Symlinks.NOFOLLOW) == 0;
      }
      if (type != Dirent.Type.FILE && !(type == Dirent.Type.SYMLINK && linksAreJunctions)) {
        return false;
      }
      SymlinkTarget symlinkTarget = targetFn.get(value);
      Path target = entry.getParentDirectory().getRelative(symlinkTarget.path());
      if (type == Dirent.Type.FILE) {
        PathFragment key = getDigestCacheKey(value, target.asFragment());
        return (canShareCopyFn.test(value) && sharedCopies.isLinkToCopy(entry, target, key))
            || isUpToDateCopy(entry, target, key);
      }
      // A junction to a file was created while the file didn't exist yet and can't be used to
      // access it.
      if (!entry.readSymbolicLink().equals(target.asFragment()) || target.isFile()) {
        return false;
      }
      checkLinked(entry, value, symlinkTarget);
      return true;
    }

    /** Returns the key under which the digest of the file at the target path is cached. */
    private PathFragment getDigestCacheKey(T value, PathFragment targetPath) {
      PathFragment execPath = digestCacheKeyFn.apply(value);
      // The exec path of an unresolved symlink doesn't identify the file it points to, and that of
      // a file in an external repository isn't part of its path with
      // --experimental_sibling_repository_layout.
      return targetPath.endsWith(execPath) ? execPath : targetPath;
    }

    /** Creates the entry for the given value. */
    void create(Path entry, T value) throws IOException {
      SymlinkTarget target = targetFn.get(value);
      if (canShareCopyFn.test(value)) {
        sharedCopies.create(
            entry, target.path(), target.type(), getDigestCacheKey(value, target.path()));
      } else {
        entry.createSymbolicLink(target.path(), target.type());
      }
      checkLinked(entry, value, target);
    }

    /** Checks whether an entry that was created or kept can be used to access its target. */
    void checkLinked(Path entry, T value, SymlinkTarget target) throws IOException {
      // A junction to a source directory can be created in advance, like one to a tree artifact.
      if (target.type() != SymlinkTargetType.DIRECTORY
          && mustExistFn.test(value)
          && entry.isSymbolicLink()
          && !entry.isDirectory()) {
        hasMissingFiles = true;
      }
    }

    /** Returns whether an entry is a copied output manifest, which is up to linkManifest. */
    boolean isCopiedManifest(Path entry, Dirent.Type type) {
      return type == Dirent.Type.FILE && entry.equals(outputManifest);
    }
  }

  private static final class Directory<T> {
    private final Map<String, T> symlinks = new HashMap<>();
    private final Map<String, Directory<T>> directories = new HashMap<>();

    void addSymlink(String basename, @Nullable T target) {
      // Fileset children take precedence over a symlink or empty file at their parent.
      if (!directories.containsKey(basename)) {
        symlinks.put(basename, target);
      }
    }

    Directory<T> walk(PathFragment dir) {
      Directory<T> result = this;
      for (String segment : dir.segments()) {
        result.symlinks.remove(segment);
        result = result.directories.computeIfAbsent(segment, unused -> new Directory<>());
      }
      return result;
    }

    /**
     * Makes the directory at the given path match this node.
     *
     * @param targetFn computes the target of a symlink from its value
     * @param copiedTreeChecker checks and creates the entries if the file system emulates
     *     symlinks to regular files with copies, null if it supports symlinks
     */
    void syncTreeRecursively(
        Path at, TargetFunction<T> targetFn, @Nullable CopiedTreeChecker<T> copiedTreeChecker)
        throws IOException {
      FileStatus stat = at.statIfFound(Symlinks.NOFOLLOW);
      if (stat == null || !stat.isDirectory()) {
        if (stat != null) {
          at.deleteTree();
        }
        at.createDirectoryAndParents();
        createMissingEntries(at, targetFn, copiedTreeChecker);
        return;
      }
      // If the directory already exists, ensure it has appropriate permissions.
      int perms = stat.getPermissions();
      if (perms == -1) {
        at.chmod(0755);
      } else if ((perms & 0700) != 0700) {
        at.chmod(perms | 0700);
      }
      for (Dirent dirent : at.readdir(Symlinks.NOFOLLOW)) {
        String basename = dirent.getName();
        Path next = at.getChild(basename);
        if (symlinks.containsKey(basename)) {
          T value = symlinks.get(basename);
          if (copiedTreeChecker != null) {
            if (copiedTreeChecker.isUpToDate(next, dirent.getType(), value)) {
              symlinks.remove(basename);
            } else {
              // Leave deleted entries in the map for createMissingEntries.
              next.deleteTree();
            }
          } else if (value == null && dirent.getType() == Dirent.Type.FILE) {
            // For historical reasons, we don't truncate the file if one exists.
            // TODO(tjgq): Ponder whether this is still necessary to preserve the intentional
            // non-hermeticity of symlink trees under source edits.
            symlinks.remove(basename);
          } else if (value != null && dirent.getType() == Dirent.Type.SYMLINK) {
            SymlinkTarget target = targetFn.get(value);
            FileSystemUtils.ensureSymbolicLink(next, target.path(), target.type());
            symlinks.remove(basename);
          } else {
            // Leave deleted entries in the map for createMissingEntries.
            next.deleteTree();
          }
        } else if (directories.containsKey(basename) && dirent.getType() == Dirent.Type.DIRECTORY) {
          directories.remove(basename).syncTreeRecursively(next, targetFn, copiedTreeChecker);
        } else if (copiedTreeChecker == null
            || !copiedTreeChecker.isCopiedManifest(next, dirent.getType())) {
          next.deleteTree();
        }
      }

      createMissingEntries(at, targetFn, copiedTreeChecker);
    }

    void createMissingEntries(
        Path at, TargetFunction<T> targetFn, @Nullable CopiedTreeChecker<T> copiedTreeChecker)
        throws IOException {
      for (Map.Entry<String, T> entry : symlinks.entrySet()) {
        Path next = at.getChild(entry.getKey());
        T value = entry.getValue();
        if (value == null) {
          FileSystemUtils.createEmptyFile(next);
        } else if (copiedTreeChecker != null) {
          copiedTreeChecker.create(next, value);
        } else {
          SymlinkTarget target = targetFn.get(value);
          next.createSymbolicLink(target.path(), target.type());
        }
      }
      for (Map.Entry<String, Directory<T>> entry : directories.entrySet()) {
        Path next = at.getChild(entry.getKey());
        next.createDirectory();
        entry.getValue().createMissingEntries(next, targetFn, copiedTreeChecker);
      }
    }
  }
}
