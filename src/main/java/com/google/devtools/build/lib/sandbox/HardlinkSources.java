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

import com.google.common.flogger.GoogleLogger;
import com.google.common.hash.HashCode;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.Symlinks;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import javax.annotation.Nullable;

/**
 * Copies of input files that the hard link sandbox and the Windows worker sandboxes link to when
 * they can't link to the input itself.
 *
 * <p>A file system limits the number of hard links to one file: NTFS allows 1024. Every tree in
 * the {@code HardlinkSandboxStash}, every tree that waits for the {@link
 * com.google.devtools.build.lib.exec.TreeDeleter}, and every persistent worker's directory holds a
 * link to each of its inputs, so the tools and libraries that all spawns of a language share reach
 * the limit in a large build. A private copy for each spawn or worker would then fill the disk:
 * hundreds of megabytes for each Rust compilation. Instead, the first spawn that can't link an
 * input copies it here once, and the spawns after it link to that copy until it is full too.
 *
 * <p>A copy is only made for an input with a known digest, and only shared by inputs with the same
 * source and digest, so that a source file that changes during the command isn't linked in its
 * old state. The copies are made for one command, in a directory on the same file system as the
 * trees, which the owner deletes after the command.
 */
public final class HardlinkSources {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private record Key(Path source, HashCode digest) {}

  /** The copies of one source file with one digest. */
  private final class Source {
    private final Path source;

    /**
     * Held while a copy is made, so that spawns that need the same file wait for one copy instead
     * of each making their own. Waiting is interruptible, since a copy can take seconds.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /** The copy that new links go to, or null before the first one is made. */
    @Nullable private volatile Path current;

    Source(Path source) {
      this.source = source;
    }

    boolean link(Path target) throws IOException, InterruptedException {
      Path copy = current;
      if (copy != null && tryLink(copy, target)) {
        return true;
      }
      lock.lockInterruptibly();
      try {
        if (current != copy && tryLink(current, target)) {
          return true;
        }
        if (!linksUnsupported) {
          directory.createDirectoryAndParents();
          Path fresh = directory.getChild(Integer.toString(nextCopy.getAndIncrement()));
          copy(source, fresh);
          boolean linked;
          try {
            linked = tryLink(fresh, target);
          } catch (IOException e) {
            // Only the target was the problem, so the copy is still good for the next spawns.
            current = fresh;
            throw e;
          }
          if (linked) {
            current = fresh;
            return true;
          }
          // A new file has a single link, so the file system can't link the copies into the
          // trees at all. The spawn keeps this copy as its own, and later ones copy without
          // waiting for each other.
          stopSharing();
          try {
            fresh.renameTo(target);
          } catch (IOException e) {
            deleteAfterFailure(fresh, e);
            throw e;
          }
          return false;
        }
      } finally {
        lock.unlock();
      }
      copy(source, target);
      return false;
    }
  }

  private final Path directory;
  private final AtomicInteger nextCopy = new AtomicInteger();
  private final ConcurrentHashMap<Key, Source> sources = new ConcurrentHashMap<>();
  private volatile boolean linksUnsupported;
  private final AtomicBoolean loggedStopSharing = new AtomicBoolean();

  /**
   * @param directory where copies are made, which must be on the file system of the sandbox trees.
   *     It must not exist yet; it is created with the first copy.
   */
  public HardlinkSources(Path directory) {
    this.directory = directory;
  }

  public Path directory() {
    return directory;
  }

  /**
   * Creates {@code target} for the input {@code source}, which couldn't be linked there: as a hard
   * link to a copy if {@code digest} is known, else as a copy of its own.
   *
   * @return whether {@code target} is a hard link to a file with {@code digest}
   */
  public boolean linkOrCopy(Path source, @Nullable byte[] digest, Path target)
      throws IOException, InterruptedException {
    if (digest == null || linksUnsupported) {
      copy(source, target);
      return false;
    }
    return sources
        .computeIfAbsent(new Key(source, HashCode.fromBytes(digest)), key -> new Source(source))
        .link(target);
  }

  /** Makes later inputs that can't be linked be copied for each spawn, without waiting. */
  private void stopSharing() {
    linksUnsupported = true;
    if (loggedStopSharing.compareAndSet(false, true)) {
      logger.atWarning().log(
          "Can't hard link copies in %s; inputs that can't be linked are copied for each spawn",
          directory);
    }
  }

  /**
   * Links {@code target} to {@code original}.
   *
   * @return false if that fails because of {@code original}, such as when it has reached the file
   *     system's limit of links or the file system doesn't support them
   * @throws IOException if it fails because of {@code target}: it exists or its parent directory
   *     doesn't. Linking to another copy wouldn't help, and isn't a sign that links don't work.
   */
  private static boolean tryLink(Path original, Path target) throws IOException {
    try {
      original.createHardLink(target);
      return true;
    } catch (IOException e) {
      if (target.exists(Symlinks.NOFOLLOW) || !target.getParentDirectory().isDirectory()) {
        throw e;
      }
      return false;
    }
  }

  /** Copies {@code source} to {@code target}, leaving no partial copy behind if that fails. */
  private static void copy(Path source, Path target) throws IOException {
    try {
      FileSystemUtils.copyFile(source, target);
    } catch (IOException e) {
      deleteAfterFailure(target, e);
      throw e;
    }
  }

  private static void deleteAfterFailure(Path path, IOException failure) {
    try {
      path.delete();
    } catch (IOException e) {
      failure.addSuppressed(e);
    }
  }
}
