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

package com.google.devtools.build.lib.sandbox;

import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.exec.TreeDeleter;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Keeps the hard link trees of finished spawns, so that the next spawn with the same mnemonic only
 * has to change what differs.
 *
 * <p>The contents of each tree are recorded in memory. A link is kept if the digest of the file it
 * was made for is the digest of the new spawn's input. The record isn't written to disk, since a
 * source file that is edited in place between two commands changes behind its links.
 *
 * <p>The spawns aren't isolated and can change their tree. A spawn that writes to an input through
 * its hard link also changes the original, which no sandbox of hard links can prevent. Any other
 * change adds, removes or replaces a directory entry, which updates the change time of that
 * directory. So every directory is checked before reuse, and one that changed is emptied, except
 * for its recorded subdirectories.
 */
final class HardlinkSandboxStash {

  /**
   * The contents of a staged tree.
   *
   * @param files the inputs. The digest is null for an input that must not be reused, because it
   *     isn't a hard link to a file with a known digest.
   * @param directories all directories, including the root as the empty path. Parents come before
   *     their children.
   * @param timestamp the result of {@link SandboxHelpers#takeContentMapTimestamp} after staging
   */
  record Contents(
      Map<PathFragment, byte[]> files, ImmutableList<PathFragment> directories, long timestamp) {
    boolean hasFile(PathFragment path, @Nullable byte[] digest) {
      return digest != null && Arrays.equals(files.get(path), digest);
    }
  }

  /** The parts of a reused tree that are already in place. */
  record Reused(Set<PathFragment> files, Set<PathFragment> directories) {}

  private record Tree(String mnemonic, Path root, Contents contents) {}

  /** A tree that takes {@code changes} removed or staged files to reuse. */
  private record Candidate(Tree tree, int changes) {}

  private final int maxTrees;
  private final TreeDeleter treeDeleter;

  /** The trees that no spawn uses by their roots, starting with the one that was added first. */
  private final LinkedHashMap<Path, Tree> trees = new LinkedHashMap<>();

  HardlinkSandboxStash(int maxTrees, TreeDeleter treeDeleter) {
    this.maxTrees = maxTrees;
    this.treeDeleter = treeDeleter;
  }

  /**
   * Makes the tree at {@code root}, which no process uses anymore, available to other spawns. The
   * parent directory of {@code root} is deleted along with it.
   */
  void add(String mnemonic, Path root, Contents contents) {
    Tree tree = new Tree(mnemonic, root, contents);
    if (hasDirectoryWithTwoNames(tree)) {
      deleteSandbox(tree);
      return;
    }
    Tree evicted = null;
    synchronized (this) {
      trees.put(root, tree);
      if (trees.size() > maxTrees) {
        evicted = trees.pollFirstEntry().getValue();
      }
    }
    if (evicted != null) {
      deleteSandbox(evicted);
    }
  }

  /**
   * Returns whether the inputs may spell a directory in two ways that the file system may not tell
   * apart. Removing what isn't wanted below one name would then also remove it below the other.
   */
  private static boolean hasDirectoryWithTwoNames(Tree tree) {
    if (!tree.root().getFileSystem().mayBeCaseOrNormalizationInsensitive()) {
      return false;
    }
    Set<String> names = new HashSet<>();
    for (PathFragment directory : tree.contents().directories()) {
      String path = directory.getPathString();
      // Which other characters are equal depends on the file system, so don't reuse such a tree.
      if (!CharMatcher.ascii().matchesAllOf(path) || !names.add(Ascii.toLowerCase(path))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Moves the best matching tree to {@code root}, which must not exist, after removing everything
   * that isn't wanted from it.
   *
   * @return what is already in place, or null if {@code root} still doesn't exist, because there is
   *     no tree whose reuse takes fewer changes than a new one
   */
  @Nullable
  Reused take(
      String mnemonic,
      Path root,
      Map<PathFragment, byte[]> wantedFiles,
      Set<PathFragment> wantedDirectories) {
    Tree tree = takeBestMatch(mnemonic, wantedFiles);
    if (tree == null) {
      return null;
    }
    try {
      Reused reused = removeUnwanted(tree, wantedFiles, wantedDirectories);
      // On Windows, this fails if a process that outlived its spawn still has a file open.
      tree.root().renameTo(root);
      return reused;
    } catch (IOException e) {
      return null;
    } finally {
      deleteSandbox(tree);
    }
  }

  @Nullable
  private Tree takeBestMatch(String mnemonic, Map<PathFragment, byte[]> wantedFiles) {
    ImmutableList<Tree> idleTrees;
    synchronized (this) {
      idleTrees = ImmutableList.copyOf(trees.values());
    }
    // There can be hundreds of trees with thousands of files each, so compare them without keeping
    // other spawns from the stash.
    List<Candidate> candidates = new ArrayList<>();
    for (Tree tree : idleTrees) {
      if (!tree.mnemonic().equals(mnemonic)) {
        continue;
      }
      int changes = countChanges(tree.contents(), wantedFiles);
      if (changes < wantedFiles.size()) {
        candidates.add(new Candidate(tree, changes));
      }
    }
    candidates.sort(Comparator.comparingInt(Candidate::changes));
    for (Candidate candidate : candidates) {
      synchronized (this) {
        // Another spawn may have taken the tree in the meantime, or it was evicted.
        if (trees.remove(candidate.tree().root()) != null) {
          return candidate.tree();
        }
      }
    }
    return null;
  }

  /** Returns how many files have to be removed or staged to reuse a tree. */
  private static int countChanges(Contents contents, Map<PathFragment, byte[]> wantedFiles) {
    int kept = 0;
    for (Map.Entry<PathFragment, byte[]> wanted : wantedFiles.entrySet()) {
      if (contents.hasFile(wanted.getKey(), wanted.getValue())) {
        kept++;
      }
    }
    return wantedFiles.size() + contents.files().size() - 2 * kept;
  }

  private Reused removeUnwanted(
      Tree tree, Map<PathFragment, byte[]> wantedFiles, Set<PathFragment> wantedDirectories)
      throws IOException {
    Contents contents = tree.contents();
    Set<PathFragment> recordedDirectories = new HashSet<>(contents.directories());
    int permissions = SandboxHelpers.getSandboxDirPermissions(tree.root());
    Set<PathFragment> keptDirectories = new HashSet<>();
    Set<PathFragment> emptiedDirectories = new HashSet<>();

    // Parents come first, so removing something from a directory, which changes it, happens after
    // that directory was checked.
    for (PathFragment directory : contents.directories()) {
      PathFragment parent = directory.getParentDirectory();
      if (parent != null && !keptDirectories.contains(parent)) {
        continue;
      }
      Path path = tree.root().getRelative(directory);
      if (!wantedDirectories.contains(directory)) {
        if (!emptiedDirectories.contains(parent)) {
          treeDeleter.deleteTree(path);
        }
        continue;
      }
      FileStatus stat = path.statIfFound(Symlinks.NOFOLLOW);
      if (stat == null || !stat.isDirectory()) {
        continue;
      }
      boolean changed = stat.getLastChangeTimeNanos() >= contents.timestamp();
      if (changed && emptiedDirectories.contains(parent)) {
        // The spawn may have moved another directory here. That doesn't update the change times of
        // anything below it, so nothing is known about its contents.
        treeDeleter.deleteTree(path);
        continue;
      }
      SandboxHelpers.restorePermissions(path, stat, permissions);
      keptDirectories.add(directory);
      if (!changed) {
        continue;
      }
      emptiedDirectories.add(directory);
      for (Dirent child : path.readdir(Symlinks.NOFOLLOW)) {
        PathFragment childDirectory = directory.getChild(child.getName());
        if (child.getType() != Dirent.Type.DIRECTORY
            || !recordedDirectories.contains(childDirectory)
            || !wantedDirectories.contains(childDirectory)) {
          path.getChild(child.getName()).deleteTree();
        }
      }
    }

    Set<PathFragment> keptFiles = new HashSet<>();
    for (PathFragment file : contents.files().keySet()) {
      PathFragment parent = file.getParentDirectory();
      if (!keptDirectories.contains(parent) || emptiedDirectories.contains(parent)) {
        continue;
      }
      if (contents.hasFile(file, wantedFiles.get(file))) {
        keptFiles.add(file);
      } else {
        // An input can be a directory.
        tree.root().getRelative(file).deleteTree();
      }
    }
    return new Reused(keptFiles, keptDirectories);
  }

  private void deleteSandbox(Tree tree) {
    try {
      treeDeleter.deleteTree(tree.root().getParentDirectory());
    } catch (IOException e) {
      // A process that outlived its spawn may still have a file open. The sandbox base is cleaned
      // up again at the end of the command.
    }
  }
}
