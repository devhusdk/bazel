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

package com.google.devtools.build.lib.bazel.repository.cache;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.Comparator.comparingLong;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.GoogleLogger;
import com.google.common.hash.HashCode;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hasher;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.util.FileSystemLock.LockAlreadyHeldException;
import com.google.devtools.build.lib.util.FileSystemLock.LockMode;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.bazel.BazelHashFunctions;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;

/**
 * A cache directory that stores the contents of fetched repos across different workspaces.
 *
 * <p>The repo contents cache is laid out in two layers. The first layer is a lookup by "predeclared
 * inputs hash", which is defined as the hash of all predeclared inputs of a repo (such as
 * transitive bzl digest, repo attrs, starlark semantics, etc). Each distinct predeclared inputs
 * hash is its own entry directory in the first layer.
 *
 * <p>Inside each entry directory are pairs of directories and files {@code <UUID,
 * UUID.recorded_inputs>}. The file {@code UUID.recorded_inputs} contains the recorded inputs and
 * their values of a cached repo, and the directory {@code UUID} contains the cached repo contents.
 *
 * <p>On a cache hit (that is, the predeclared inputs hash matches, and recorded inputs are
 * up-to-date) in a command that analyzes, the recorded inputs file has its mtime updated. Commands
 * that only load packages, such as queries, load those of every {@code select()} branch, so their
 * hits are updated only once a later command of the same server analyzes a target that depends on
 * the repo (see {@link #refreshEntriesUsedBy}). Cached repos whose recorded inputs
 * file is older than {@code --repo_contents_cache_gc_max_age} are garbage collected, and so are
 * those that no analysis ever used once they are older than {@link #QUERY_ONLY_MAX_AGE}, and the
 * least recently used ones while the cache is larger than {@code
 * --repo_contents_cache_gc_max_size}, except those used in the last {@code
 * --repo_contents_cache_gc_keep_recent}, and while the disk has less free space than {@code
 * --repo_contents_cache_gc_min_free_space}. The entries of the old layout (see {@link
 * #LAYOUT_DIR}) count toward that size, since Bazels without the layout may still add to them.
 * Contents directories without a recorded inputs file are garbage collected too, and so are the
 * directories of predeclared inputs hashes that no longer have any entry.
 *
 * <p>While a command runs, a server holds a shared lock on the lock file {@code UUID.lock} of
 * every entry its external directory links. Garbage collection deletes an entry only while holding
 * the exclusive lock, so it skips the entries in use by a running command and collects the others,
 * whatever the other servers are doing. Between commands, the server releases all of its entries
 * (see {@link #releaseEntries}), so that the size limit holds even while many servers stay alive,
 * and locks them again before the next command, which fetches the repos whose entry was collected
 * meanwhile. A command that analyzes updates the mtime of the entries its server's analysis used
 * before releasing them, so that the entries of busy servers are the last to be collected.
 *
 * <p>With {@code --experimental_repo_contents_cache_read_only}, the directories and files of a repo
 * are made read-only when it is moved into the cache. The idle garbage collection then makes
 * entries with identical read-only contents share one copy in {@link #SHARED_CONTENTS_DIR}, which
 * their contents directory becomes a symlink to: a change to a .bzl file that a repo rule loads
 * changes the predeclared inputs hash of its repos, even if it doesn't change what they contain.
 * A shared copy is deleted once no entry links it.
 */
public final class LocalRepoContentsCache {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  public static final String RECORDED_INPUTS_SUFFIX = ".recorded_inputs";

  /**
   * The path to a "lock" file, relative to the root of the repo contents cache. While a shared lock
   * is held, no garbage collection should happen. While an exclusive lock is held, no reads should
   * happen.
   */
  public static final String LOCK_PATH = "gc_lock";

  /**
   * The path to a trash directory relative to the root of the repo contents cache.
   *
   * <p>Since deleting entire directories could take a bit of time, we create a trash directory
   * where we move the garbage directories to (which should be very fast). Then we can delete this
   * trash directory altogether at the end. This makes the GC process safe against being interrupted
   * in the middle (any undeleted trash will get deleted by the next GC). Also be sure to name this
   * trashDir something that couldn't ever be a predeclared inputs hash (starting with an underscore
   * should suffice).
   */
  public static final String TRASH_PATH = "_trash";

  /** The suffix of the lock file of an entry, in place of {@link #RECORDED_INPUTS_SUFFIX}. */
  private static final String ENTRY_LOCK_SUFFIX = ".lock";

  /** The suffix of a stored hit of the remote repo contents cache; see {@link #writeRemoteHit}. */
  private static final String REMOTE_HIT_SUFFIX = ".remote_hit";

  /**
   * The file below {@link #LAYOUT_DIR} whose exclusive lock a server holds while it changes a
   * stored remote hit, so that an update of a hit can't bring back one that was deleted meanwhile.
   */
  static final String REMOTE_HITS_LOCK = "remote_hits.lock";

  /**
   * The suffix of the file, in place of {@link #RECORDED_INPUTS_SUFFIX}, that remembers the digest
   * of an entry's own contents; see {@link #sharedContentsNameOf}.
   */
  private static final String CONTENTS_DIGEST_SUFFIX = ".contents_digest";

  private static final String UNSHARED_CONTENTS_SUFFIX = ".unshared";

  /**
   * The suffix of the empty file, in place of {@link #RECORDED_INPUTS_SUFFIX}, that marks an entry
   * created by a command that only loads packages and not used by an analysis since.
   */
  private static final String QUERY_ONLY_SUFFIX = ".query_only";

  /**
   * How long garbage collection keeps an entry that no analysis ever used. A query over all
   * dependencies fetches the repos of every host and every {@code select()} branch, which no build
   * on this machine may need, and they would otherwise stay for {@code
   * --repo_contents_cache_gc_max_age}. Long enough for a series of such queries to share them.
   */
  static final Duration QUERY_ONLY_MAX_AGE = Duration.ofDays(1);

  /**
   * The prefix of the trash entries that garbage collection created. They hold deleted repos and
   * can be deleted at any time; the other trash entries may be the marker file of a repo that is
   * being moved into the cache.
   */
  private static final String GC_TRASH_PREFIX = "gc-";

  /**
   * The age after which a lock file or a contents directory without a recorded inputs file is
   * garbage. Such a directory is left behind when a server dies while moving a repo into the cache,
   * or when garbage collection fails to move it to the trash after deleting its recorded inputs
   * file.
   */
  @VisibleForTesting static final Duration ORPHAN_MIN_AGE = Duration.ofHours(1);

  /**
   * How often a server moving a repo into the cache tries to create the lock file of the new entry,
   * which fails if garbage collection removes the empty entry directory just before.
   */
  private static final int NEW_ENTRY_LOCK_ATTEMPTS = 3;

  /**
   * The directory below the cache path that holds everything this class manages. A server without
   * entry locks (any Bazel without this layout) does not know that the entries here are held by
   * other servers, so the two must never share entries. Such a server only looks at the directories
   * next to this one, none of which contains a recorded inputs file.
   */
  public static final String LAYOUT_DIR = "v2";

  /**
   * The directory below the cache path that holds the contents that entries share, each named
   * after the digest of what it contains. It is not in {@link #LAYOUT_DIR}, whose collection by
   * Bazels without sharing would delete these directories as contents without a recorded inputs
   * file. Bazels of the old layout look only at recorded inputs files next to it, and there are
   * none in it.
   */
  public static final String SHARED_CONTENTS_DIR = "_shared";

  /**
   * The lock file in {@link #SHARED_CONTENTS_DIR}. Garbage collection holds it shared while it
   * links an entry to shared contents, and exclusively while it deletes shared contents. It is
   * never deleted, so that every server locks the same file.
   */
  private static final String SHARED_CONTENTS_LOCK = "lock";

  /** The hash function that names shared contents: BLAKE3, unless this Bazel was built without. */
  private static final DigestHashFunction CONTENTS_HASH =
      BazelHashFunctions.BLAKE3 != null ? BazelHashFunctions.BLAKE3 : DigestHashFunction.SHA256;

  /** The symlink target of an entry's contents directory that shares {@code name}. */
  private static PathFragment sharedContentsTarget(String name) {
    return PathFragment.create("../..").getRelative(SHARED_CONTENTS_DIR).getRelative(name);
  }

  /** The name of the shared contents that an entry's contents symlink points to, or null. */
  @Nullable
  private static String sharedContentsName(PathFragment symlinkTarget) {
    return symlinkTarget.equals(sharedContentsTarget(symlinkTarget.getBaseName()))
        ? symlinkTarget.getBaseName()
        : null;
  }

  /**
   * The file below {@link #LAYOUT_DIR} whose mtime is the last time a server of any workspace
   * started to enforce {@code --repo_contents_cache_gc_max_size}.
   */
  private static final String SIZE_CHECK_STAMP = "gc_size_check";

  /**
   * How often the size limit is enforced at the end of commands. Measuring the cache walks all of
   * it, which is too slow to do after every command, but takes seconds rather than minutes, while
   * busy servers can add tens of gigabytes to the cache in an hour.
   */
  public static final Duration SIZE_CHECK_INTERVAL = Duration.ofMinutes(10);

  /**
   * The file below {@link #LAYOUT_DIR} whose mtime is the last time a server of any workspace
   * started to look for entries to share, which walks every entry, as measuring the size does. It
   * is done at most once per {@link #SIZE_CHECK_INTERVAL}.
   */
  static final String SHARE_CHECK_STAMP = "gc_share_check";

  /**
   * How often the end of a command frees space while the disk has less free space than {@link
   * #minFreeSpace}. Every server finishing a command would otherwise measure the cache at once.
   */
  public static final Duration LOW_DISK_CHECK_INTERVAL = Duration.ofMinutes(1);

  @Nullable private Path path;

  /** {@link #path} plus {@link #LAYOUT_DIR}; where entries, trash and the global lock live. */
  @Nullable private Path root;

  @Nullable private FileSystemLock sharedLock;

  private boolean readOnly;

  /** Entries used more recently than this are kept while the cache is larger than its limit. */
  private Duration keepRecent = Duration.ZERO;

  /**
   * The free disk space below which least recently used entries are deleted, including the recent
   * ones, whatever the size of the cache. Zero disables this.
   */
  private long minFreeSpace = 0;

  private ToLongFunction<Path> usableSpace =
      path -> new java.io.File(path.getPathString()).getUsableSpace();

  /** A shared lock on an entry, with the number of repos of this process that link the entry. */
  private static final class UsedEntry {
    final FileSystemLock lock;
    int repos = 0;

    UsedEntry(FileSystemLock lock) {
      this.lock = lock;
    }
  }

  /**
   * The entries this process uses, by lock file. The JVM does not allow overlapping locks on a
   * file, so a lock is taken at most once per process, and shared between the repos that link the
   * entry.
   */
  private final Map<Path, UsedEntry> usedEntries = new HashMap<>();

  /** The entry each repo of this process currently links and holds the lock of. */
  private final Map<String, CandidateRepo> entryOfRepo = new HashMap<>();

  /** Whether the current command analyzes, which makes its cache hits update the entry's mtime. */
  private boolean commandAnalyzes = true;

  /**
   * The entries that repos of this process link after a cache hit in a command that doesn't
   * analyze, and whose mtime no command has updated since.
   */
  private final Map<String, CandidateRepo> notRefreshedEntryOfRepo = new HashMap<>();

  /**
   * The entries that {@link #releaseEntries} released after a command, which {@link
   * #reacquireReleasedEntries} locks again before the next one.
   */
  private final Map<String, CandidateRepo> releasedEntryOfRepo = new HashMap<>();

  /**
   * The predeclared input hash of each repo of this process whose remote repo contents cache hit
   * stays in memory and that this cache doesn't have yet, see {@link #recordRemoteHit}.
   */
  private final Map<String, String> remoteHitsInMemory = new HashMap<>();

  /**
   * Held by the garbage collection of this process, which runs on the idle task's thread or, for
   * the size limit at the end of a command, on a thread of its own. The JVM does not allow
   * overlapping locks on a file, so the two must not lock the old layout's {@link #LOCK_PATH} or
   * empty the trash at the same time.
   */
  private final ReentrantLock collecting = new ReentrantLock();

  /**
   * Held by the thread of this process that holds the lock on {@link #REMOTE_HITS_LOCK}, as the JVM
   * does not allow overlapping locks on a file.
   */
  private final ReentrantLock changingRemoteHits = new ReentrantLock();

  /**
   * Held while this process holds the lock file {@link #SHARED_CONTENTS_LOCK}, which the JVM does
   * not allow to lock twice at once, as the idle collection and the size limit enforcement at the
   * end of a command would.
   */
  private final Object sharedContentsLock = new Object();

  public void setPath(@Nullable Path path) {
    this.path = path;
    this.root = path == null ? null : path.getChild(LAYOUT_DIR);
  }

  /** Sets whether repos moved into the cache from now on are made read-only. */
  public void setReadOnly(boolean readOnly) {
    this.readOnly = readOnly;
  }

  /**
   * Sets how long entries stay protected from the size limit after their last use, and the free
   * disk space below which entries are deleted anyway; see {@link #deleteLeastRecentlyUsed}.
   */
  public synchronized void setRetention(Duration keepRecent, long minFreeSpace) {
    this.keepRecent = keepRecent;
    this.minFreeSpace = minFreeSpace;
  }

  /** Replaces how the free space of the disk holding the cache is measured. */
  synchronized void setUsableSpaceForTesting(ToLongFunction<Path> usableSpace) {
    this.usableSpace = usableSpace;
  }

  /** Sets whether the current command analyzes, see {@link #recordHit}. */
  public synchronized void setCommandAnalyzes(boolean commandAnalyzes) {
    this.commandAnalyzes = commandAnalyzes;
  }

  @Nullable
  public Path getPath() {
    return path;
  }

  /**
   * The directory whose subdirectories are the cache entries by predeclared inputs hash, or null
   * if the cache is disabled. This is {@link #getPath} plus {@link #LAYOUT_DIR}.
   */
  @Nullable
  public Path getEntriesPath() {
    return root;
  }

  public boolean isEnabled() {
    return path != null;
  }

  /** A candidate repo in the repo contents cache for one predeclared input hash. */
  public record CandidateRepo(Path recordedInputsFile, Path contentsDir) {
    private static CandidateRepo fromRecordedInputsFile(Path recordedInputsFile) {
      String recordedInputsFileBaseName = recordedInputsFile.getBaseName();
      String contentsDirBaseName =
          recordedInputsFileBaseName.substring(
              0, recordedInputsFileBaseName.length() - RECORDED_INPUTS_SUFFIX.length());
      return new CandidateRepo(
          recordedInputsFile, recordedInputsFile.replaceName(contentsDirBaseName));
    }

    /** Records that an analysis uses this entry, to delay GC for it. */
    private void touch() {
      try {
        recordedInputsFile.setLastModifiedTime(Path.NOW_SENTINEL_TIME);
        // Deleted last: garbage collection that still sees it also sees the new mtime.
        queryOnlyPath(recordedInputsFile).delete();
      } catch (IOException e) {
        // swallow the exception. it's not a huge deal.
      }
    }
  }

  /** Returns the list of candidate repos for the given predeclared input hash. */
  public ImmutableList<CandidateRepo> getCandidateRepos(String predeclaredInputHash) {
    Preconditions.checkState(path != null);
    Path entryDir = root.getRelative(predeclaredInputHash);
    try {
      // Prefer more recently used cache entries over older ones. They're more likely to be
      // up-to-date; plus, if a repo is force-fetched, we want to use the new repo instead of always
      // being stuck with the old one. Since the inputs file is touched on use, we can just sort by
      // mtime. This is slightly more complex than in runGc below as the files may be touched
      // concurrently and we need to ensure that the equality relation is consistent.
      var mtimes = new HashMap<Path, Long>();
      return entryDir.getDirectoryEntries().stream()
          .filter(path -> path.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX))
          .sorted(
              Comparator.comparingLong(
                      (Path path) ->
                          mtimes.computeIfAbsent(
                              path, LocalRepoContentsCache::getLastModifiedTimeOrZero))
                  .reversed())
          .map(CandidateRepo::fromRecordedInputsFile)
          .collect(toImmutableList());
    } catch (IOException e) {
      // This should only happen if `entryDir` doesn't exist yet or is not a directory. Either way,
      // don't outright fail; just treat it as if the cache is empty.
      return ImmutableList.of();
    }
  }

  private static Path entryLockPath(Path recordedInputsFile) {
    String baseName = recordedInputsFile.getBaseName();
    return recordedInputsFile.replaceName(
        baseName.substring(0, baseName.length() - RECORDED_INPUTS_SUFFIX.length())
            + ENTRY_LOCK_SUFFIX);
  }

  /**
   * Marks an entry as in use by the repo {@code repoName} of this process, which keeps garbage
   * collection from deleting it while the repo links it. Must be called before the entry is linked.
   * Releases the entry the repo linked before, if no other repo of this process links it.
   *
   * @return false if the entry is being deleted, has been deleted, or cannot be locked (for example
   *     because the process is out of file descriptors); the caller must treat it as a cache miss
   *     and not use it
   */
  public synchronized boolean useEntry(String repoName, CandidateRepo entry) {
    Preconditions.checkState(path != null);
    return lockAndClaim(repoName, entry);
  }

  private boolean lockAndClaim(String repoName, CandidateRepo entry) {
    Path lockPath = entryLockPath(entry.recordedInputsFile());
    UsedEntry used = usedEntries.get(lockPath);
    if (used == null) {
      FileSystemLock lock;
      try {
        lock = FileSystemLock.tryGet(lockPath, LockMode.SHARED);
      } catch (IOException e) {
        // Includes LockAlreadyHeldException, a garbage collection in progress.
        return false;
      }
      // Garbage collection deletes the recorded inputs file while holding the exclusive lock, so
      // the entry is intact if it still exists now that the shared lock is held.
      if (!entry.recordedInputsFile().exists()) {
        closeQuietly(lock);
        return false;
      }
      if (!entry.contentsDir().exists()) {
        try {
          entry.recordedInputsFile().delete();
        } catch (IOException e) {
          logger.atWarning().withCause(e).log(
              "Could not delete the repo contents cache entry %s without contents",
              entry.recordedInputsFile());
        }
        closeQuietly(lock);
        return false;
      }
      used = new UsedEntry(lock);
      usedEntries.put(lockPath, used);
    }
    claim(repoName, entry, used);
    return true;
  }

  /** Makes {@code repoName} the user of the entry, and releases the entry it used before. */
  private void claim(String repoName, CandidateRepo entry, UsedEntry used) {
    notRefreshedEntryOfRepo.remove(repoName);
    releasedEntryOfRepo.remove(repoName);
    remoteHitsInMemory.remove(repoName);
    Path lockPath = entryLockPath(entry.recordedInputsFile());
    usedEntries.putIfAbsent(lockPath, used);
    CandidateRepo previous = entryOfRepo.put(repoName, entry);
    if (entry.equals(previous)) {
      return;
    }
    used.repos++;
    if (previous != null) {
      release(entryLockPath(previous.recordedInputsFile()));
    }
  }

  /** Drops one repo of this process from the users of the entry, and unlocks it if it was last. */
  private void release(Path lockPath) {
    UsedEntry used = usedEntries.get(lockPath);
    if (--used.repos == 0) {
      usedEntries.remove(lockPath);
      closeQuietly(used.lock);
    }
  }

  /**
   * Releases every entry this process links, which would otherwise keep garbage collection from
   * deleting any of them until the server exits, however long ago a command last read them. Called
   * at the end of a command, after {@link #refreshEntriesUsedBy}. If the command analyzed, the
   * entries that analysis of this server used get their mtime updated first, as the next command
   * is likely to use them again; the others are those that only commands without analysis linked,
   * such as a query, which loads the repos of every {@code select()} branch, including those of
   * other platforms and of versions no target uses.
   */
  public synchronized void releaseEntries() {
    for (var repoAndEntry : entryOfRepo.entrySet()) {
      String repoName = repoAndEntry.getKey();
      CandidateRepo entry = repoAndEntry.getValue();
      if (commandAnalyzes && !notRefreshedEntryOfRepo.containsKey(repoName)) {
        entry.touch();
      }
      release(entryLockPath(entry.recordedInputsFile()));
      releasedEntryOfRepo.put(repoName, entry);
    }
    entryOfRepo.clear();
  }

  /**
   * Locks the entries that {@link #releaseEntries} released again, before the command that starts
   * may read them through the links in the external directory.
   *
   * @return the repos whose entry garbage collection deleted since, or is deleting; their link is
   *     stale, so the caller must have them fetched again
   */
  public synchronized ImmutableSet<String> reacquireReleasedEntries() {
    var lost = ImmutableSet.<String>builder();
    var released = ImmutableMap.copyOf(releasedEntryOfRepo);
    releasedEntryOfRepo.clear();
    released.forEach(
        (repoName, entry) -> {
          // Claiming forgets that only commands without analysis used the entry, which still holds.
          CandidateRepo notRefreshed = notRefreshedEntryOfRepo.get(repoName);
          // Checked before locking, which would create the lock file of a deleted entry again.
          if (entry.recordedInputsFile().exists() && lockAndClaim(repoName, entry)) {
            if (notRefreshed != null) {
              notRefreshedEntryOfRepo.put(repoName, notRefreshed);
            }
          } else {
            notRefreshedEntryOfRepo.remove(repoName);
            lost.add(repoName);
          }
        });
    return lost.build();
  }

  /**
   * Records that the repo {@code repoName} links the entry it got from a cache hit, after {@link
   * #useEntry}. A command that analyzes updates the entry's mtime, which garbage collection goes
   * by. Other commands leave that to {@link #refreshEntriesUsedBy}, since a query loads the repos
   * of every {@code select()} branch, including those of other platforms.
   */
  public synchronized void recordHit(String repoName, CandidateRepo entry) {
    if (commandAnalyzes) {
      entry.touch();
    } else {
      notRefreshedEntryOfRepo.put(repoName, entry);
    }
  }

  /**
   * Updates the mtime of the entries that only commands without analysis got from the cache, whose
   * repo {@code usedByAnalysis} accepts. Called at the end of a command that analyzes, as its
   * targets may depend on a repo that an earlier command of the same server already linked.
   */
  public synchronized void refreshEntriesUsedBy(Predicate<String> usedByAnalysis) {
    notRefreshedEntryOfRepo
        .entrySet()
        .removeIf(
            repoAndEntry -> {
              if (!usedByAnalysis.test(repoAndEntry.getKey())) {
                return false;
              }
              repoAndEntry.getValue().touch();
              return true;
            });
  }

  /**
   * Records that the remote repo contents cache hit of {@code repoName} stays in memory, with its
   * files downloaded only once read, as analysis fetches the repos of every toolchain it considers
   * and every target it configures, including those whose actions never run. {@link
   * #getRemoteHitsReadFromDisk} returns it once a command reads files of the repo from disk.
   */
  public synchronized void recordRemoteHit(String repoName, String predeclaredInputHash) {
    remoteHitsInMemory.put(repoName, predeclaredInputHash);
  }

  /**
   * Returns the predeclared input hash of each repo of {@link #recordRemoteHit} that {@code
   * readFromDisk} accepts. Called at the end of a command, whose caller copies them into this
   * cache, so that other output bases share them, and then calls {@link #forgetRemoteHit} for
   * each one it copied. The others stay for the next command of this server to try again.
   */
  public synchronized ImmutableMap<String, String> getRemoteHitsReadFromDisk(
      Predicate<String> readFromDisk) {
    return remoteHitsInMemory.entrySet().stream()
        .filter(repoAndHash -> readFromDisk.test(repoAndHash.getKey()))
        .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /**
   * Returns the hits of the remote repo contents cache that {@link #writeRemoteHit} stored for
   * {@code predeclaredInputHash} by their key, the most recently stored first. The remote repo
   * contents cache reads them instead of asking the remote cache again in another server or output
   * base.
   */
  public ImmutableMap<String, byte[]> readRemoteHits(String predeclaredInputHash) {
    Preconditions.checkState(path != null);
    Path entryDir = root.getRelative(predeclaredInputHash);
    var mtimes = new HashMap<Path, Long>();
    ImmutableList<Path> files;
    try {
      files =
          entryDir.getDirectoryEntries().stream()
              .filter(file -> file.getBaseName().endsWith(REMOTE_HIT_SUFFIX))
              .sorted(
                  Comparator.comparingLong(
                          (Path file) ->
                              mtimes.computeIfAbsent(
                                  file, LocalRepoContentsCache::getLastModifiedTimeOrZero))
                      .reversed())
              .collect(toImmutableList());
    } catch (IOException e) {
      // As in getCandidateRepos, a missing entry directory has no hits.
      return ImmutableMap.of();
    }
    ImmutableMap.Builder<String, byte[]> hits = ImmutableMap.builder();
    for (Path file : files) {
      String name = file.getBaseName();
      try {
        hits.put(
            name.substring(0, name.length() - REMOTE_HIT_SUFFIX.length()),
            FileSystemUtils.readContent(file));
      } catch (IOException e) {
        // Collected or replaced by another server meanwhile.
      }
    }
    return hits.build();
  }

  /**
   * Stores a hit of the remote repo contents cache for {@code predeclaredInputHash}, replacing the
   * one with the same {@code key}. Readers see either the old or the new hit in full.
   */
  public void writeRemoteHit(String predeclaredInputHash, String key, byte[] hit)
      throws IOException {
    Preconditions.checkState(path != null);
    Path temporaryHit = ensureTrashDir().getChild(UUID.randomUUID().toString());
    FileSystemUtils.writeContent(temporaryHit, hit);
    try {
      changeRemoteHits(() -> moveRemoteHit(temporaryHit, predeclaredInputHash, key));
    } finally {
      var unused = temporaryHit.delete();
    }
  }

  /**
   * Replaces the hit of the remote repo contents cache with {@code key} for {@code
   * predeclaredInputHash} by the result of {@code update} for it, unless there is no such hit (for
   * example, as another server deleted it) or the result is null.
   */
  public void updateRemoteHit(
      String predeclaredInputHash, String key, UnaryOperator<byte[]> update) throws IOException {
    Preconditions.checkState(path != null);
    Path hitFile = root.getRelative(predeclaredInputHash).getChild(key + REMOTE_HIT_SUFFIX);
    Path temporaryHit = ensureTrashDir().getChild(UUID.randomUUID().toString());
    try {
      changeRemoteHits(
          () -> {
            byte[] hit;
            try {
              hit = FileSystemUtils.readContent(hitFile);
            } catch (FileNotFoundException e) {
              return;
            }
            byte[] updated = update.apply(hit);
            if (updated == null) {
              return;
            }
            FileSystemUtils.writeContent(temporaryHit, updated);
            moveRemoteHit(temporaryHit, predeclaredInputHash, key);
          });
    } finally {
      var unused = temporaryHit.delete();
    }
  }

  /**
   * Deletes the hit of the remote repo contents cache with {@code key} for {@code
   * predeclaredInputHash}, if there is one, as the remote cache has lost blobs of the repo.
   */
  public void deleteRemoteHit(String predeclaredInputHash, String key) throws IOException {
    Preconditions.checkState(path != null);
    changeRemoteHits(
        () -> {
          var unused =
              root.getRelative(predeclaredInputHash).getChild(key + REMOTE_HIT_SUFFIX).delete();
        });
  }

  private interface RemoteHitChange {
    void run() throws IOException;
  }

  /** Runs {@code change} while no other thread or server changes a stored remote hit. */
  private void changeRemoteHits(RemoteHitChange change) throws IOException {
    try {
      changingRemoteHits.lockInterruptibly();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted while waiting to change a remote hit");
    }
    try (var lock = FileSystemLock.get(root.getChild(REMOTE_HITS_LOCK), LockMode.EXCLUSIVE)) {
      change.run();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted while waiting to change a remote hit");
    } finally {
      changingRemoteHits.unlock();
    }
  }

  private void moveRemoteHit(Path temporaryHit, String predeclaredInputHash, String key)
      throws IOException {
    Path entryDir = root.getRelative(predeclaredInputHash);
    for (int attempt = 1; ; attempt++) {
      entryDir.createDirectoryAndParents();
      try {
        temporaryHit.renameTo(entryDir.getChild(key + REMOTE_HIT_SUFFIX));
        return;
      } catch (FileNotFoundException e) {
        // Garbage collection removed the entry directory as empty before the rename, as in
        // lockNewEntry.
        if (attempt == NEW_ENTRY_LOCK_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  /** Forgets the remote hit of {@code repoName}, which is about to be fetched or was shared. */
  public synchronized void forgetRemoteHit(String repoName) {
    remoteHitsInMemory.remove(repoName);
  }

  private static void closeQuietly(FileSystemLock lock) {
    try {
      lock.close();
    } catch (IOException e) {
      // Nothing to do: the lock is released when the process exits.
    }
  }

  private Path ensureTrashDir() throws IOException {
    Preconditions.checkState(path != null);
    Path trashDir = root.getChild(TRASH_PATH);
    trashDir.createDirectoryAndParents();
    return trashDir;
  }

  /**
   * Moves the freshly fetched repo {@code repoName} into the contents cache, where this process
   * uses it from then on.
   *
   * @param eventHandler receives a warning if the repo should be made read-only but can't be
   * @return the new cache entry
   */
  public CandidateRepo moveToCache(
      String repoName,
      Path fetchedRepoDir,
      Path fetchedRepoMarkerFile,
      String predeclaredInputHash,
      EventHandler eventHandler)
      throws IOException {
    Preconditions.checkState(path != null);

    Path entryDir = root.getRelative(predeclaredInputHash);
    String uniqueEntryName = UUID.randomUUID().toString();
    Path cacheRecordedInputsFile = entryDir.getChild(uniqueEntryName + RECORDED_INPUTS_SUFFIX);
    Path cacheRepoDir = entryDir.getChild(uniqueEntryName);

    cacheRepoDir.deleteTree();
    cacheRepoDir.getParentDirectory().createDirectoryAndParents();
    var entry = new CandidateRepo(cacheRecordedInputsFile, cacheRepoDir);
    // The entry is used by this process from the moment it becomes visible. From then on, its lock
    // file also keeps garbage collection from removing the entry directory as empty.
    useNewEntry(repoName, entry);
    // Move the fetched marker file to a temp location, so that if following operations fail, both
    // the fetched repo and the cache locations are considered out-of-date.
    Path temporaryMarker = ensureTrashDir().getChild(UUID.randomUUID().toString());
    FileSystemUtils.moveFile(fetchedRepoMarkerFile, temporaryMarker);
    // Now perform the move, and afterwards, restore the marker file.
    try {
      fetchedRepoDir.renameTo(cacheRepoDir);
    } catch (IOException e) {
      cacheRepoDir.createDirectoryAndParents();
      FileSystemUtils.moveTreesBelow(fetchedRepoDir, cacheRepoDir);
    }
    if (readOnly) {
      // Before the marker file makes the entry visible to other servers.
      makeReadOnly(cacheRepoDir, repoName, eventHandler);
    }
    if (!commandAnalyzes()) {
      // Before another server can use the entry in an analysis, which deletes this file.
      FileSystemUtils.createEmptyFile(queryOnlyPath(cacheRecordedInputsFile));
    }
    temporaryMarker.renameTo(cacheRecordedInputsFile);
    // Set up a symlink at the original fetched repo dir path.
    fetchedRepoDir.deleteTree();
    FileSystemUtils.ensureSymbolicLink(fetchedRepoDir, cacheRepoDir);
    recordNewEntry(repoName, entry);
    return entry;
  }

  /**
   * Adds a new entry with the contents of the complete repo at {@code repoDir}, hard linked where
   * possible, and its marker file as the recorded inputs, leaving the repo as it is. Unlike {@link
   * #moveToCache}, this process doesn't use the entry.
   *
   * @param eventHandler receives a warning if the entry should be made read-only but can't be
   */
  public void copyToCache(
      String repoName,
      Path repoDir,
      Path markerFile,
      String predeclaredInputHash,
      EventHandler eventHandler)
      throws IOException {
    Preconditions.checkState(path != null);

    Path entryDir = root.getRelative(predeclaredInputHash);
    String uniqueEntryName = UUID.randomUUID().toString();
    Path cacheRecordedInputsFile = entryDir.getChild(uniqueEntryName + RECORDED_INPUTS_SUFFIX);
    Path cacheRepoDir = entryDir.getChild(uniqueEntryName);

    entryDir.createDirectoryAndParents();
    // Keeps garbage collection from deleting the contents before the recorded inputs file exists.
    FileSystemLock lock = lockNewEntry(new CandidateRepo(cacheRecordedInputsFile, cacheRepoDir));
    try {
      Path temporaryMarker = ensureTrashDir().getChild(UUID.randomUUID().toString());
      FileSystemUtils.copyFile(markerFile, temporaryMarker);
      cacheRepoDir.createDirectory();
      linkOrCopyTreesBelow(repoDir, cacheRepoDir);
      if (readOnly) {
        makeReadOnly(cacheRepoDir, repoName, eventHandler);
      }
      temporaryMarker.renameTo(cacheRecordedInputsFile);
    } finally {
      closeQuietly(lock);
    }
  }

  private static void linkOrCopyTreesBelow(Path from, Path to) throws IOException {
    for (Dirent dirent : from.readdir(Symlinks.NOFOLLOW)) {
      Path fromChild = from.getChild(dirent.getName());
      Path toChild = to.getChild(dirent.getName());
      switch (dirent.getType()) {
        case FILE -> {
          try {
            fromChild.createHardLink(toChild);
          } catch (IOException e) {
            // For example, the cache is on another file system.
            FileSystemUtils.copyFile(fromChild, toChild);
          }
        }
        case SYMLINK -> toChild.createSymbolicLink(fromChild.readSymbolicLink());
        case DIRECTORY -> {
          toChild.createDirectory();
          linkOrCopyTreesBelow(fromChild, toChild);
        }
        case UNKNOWN -> throw new IOException("Don't know how to copy " + fromChild);
      }
    }
  }

  /** Like {@link #recordHit}, for an entry that a fetch just created. Its mtime is already new. */
  private synchronized void recordNewEntry(String repoName, CandidateRepo entry) {
    if (!commandAnalyzes) {
      notRefreshedEntryOfRepo.put(repoName, entry);
    }
  }

  private static Path queryOnlyPath(Path recordedInputsFile) {
    String baseName = recordedInputsFile.getBaseName();
    return recordedInputsFile.replaceName(
        baseName.substring(0, baseName.length() - RECORDED_INPUTS_SUFFIX.length())
            + QUERY_ONLY_SUFFIX);
  }

  /** Whether no analysis ever used the entry, which a query created before {@code cutoff}. */
  private static boolean isQueryOnlyAndOlder(Path recordedInputsFile, Instant cutoff) {
    return queryOnlyPath(recordedInputsFile).exists()
        && Instant.ofEpochMilli(getLastModifiedTimeOrZero(recordedInputsFile)).isBefore(cutoff);
  }

  private synchronized boolean commandAnalyzes() {
    return commandAnalyzes;
  }

  /**
   * Removes every write permission from the directories and files of a new cache entry, so that
   * writes through the symlink to it fail instead of changing it for every workspace. If that
   * fails, restores the permissions it changed and reports a warning: the entry is still correct,
   * just not protected.
   */
  private static void makeReadOnly(Path contentsDir, String repoName, EventHandler eventHandler) {
    if (!hasUnixAttributes(contentsDir)) {
      // Link counts aren't available, as on Windows.
      return;
    }
    var changed = new LinkedHashMap<Path, Integer>();
    try {
      makeTreeReadOnly(contentsDir, changed);
    } catch (IOException e) {
      int stillReadOnly = 0;
      for (var pathAndMode : changed.entrySet()) {
        try {
          setUnixMode(pathAndMode.getKey(), pathAndMode.getValue());
        } catch (IOException restoreError) {
          stillReadOnly++;
        }
      }
      String problem =
          "Could not make the repo contents cache entry %s of %s read-only: %s"
              .formatted(contentsDir, repoName, e.getMessage());
      eventHandler.handle(
          Event.warn(
              stillReadOnly == 0
                  ? problem + ". It stays writable."
                  : problem
                      + ". %d of the paths made read-only so far could not be made writable again."
                          .formatted(stillReadOnly)));
    }
  }

  /**
   * Renames a read-only directory, which on Unix needs write permission on it to update its ".."
   * entry, and leaves it read-only wherever it is afterwards.
   *
   * @return whether it was renamed, which fails if another server created the target first
   */
  private static boolean moveReadOnlyDirectory(Path dir, Path target) throws IOException {
    dir.setWritable(true);
    boolean moved = false;
    try {
      dir.renameTo(target);
      moved = true;
    } catch (IOException e) {
      // The target is a non-empty directory now.
    } finally {
      (moved ? target : dir).setWritable(false);
    }
    return moved;
  }

  /**
   * Returns the name of the shared contents that are identical to the read-only contents {@code
   * dir} of the entry of {@code recordedInputsFile}: the digest of the names, types, permissions
   * other than write permissions, file contents and symlink targets below and including {@code
   * dir}. Returns null if a write to the tree could change it, through a write permission of
   * anyone, which {@link #makeReadOnly} removes, or a file with other links, as from {@code
   * --experimental_repository_cache_hardlinks}, or if it holds anything but directories, files and
   * symlinks, such as a named pipe. All of that is checked before any file is read.
   *
   * <p>The digest is remembered in a file of the entry, along with the newest ctime below {@code
   * dir}, and the files are only read again once that changed: any change to the tree sets the
   * ctime of what changed to the current time, which a process can't set back.
   */
  @Nullable
  private static String sharedContentsNameOf(Path recordedInputsFile, Path dir)
      throws InterruptedException, IOException {
    var tree = new DigestedTree(CONTENTS_HASH.getHashFunction().newHasher());
    if (!addTreeToDigest(dir, tree)) {
      return null;
    }
    Path digestFile = contentsDigestPath(recordedInputsFile);
    String key = tree.files.size() + " " + tree.newestChangeNanos;
    try {
      List<String> lines =
          Splitter.on('\n')
              .splitToList(new String(FileSystemUtils.readContentAsLatin1(digestFile)));
      // A file that another collection is writing can be incomplete.
      if (lines.size() == 2
          && lines.get(0).equals(key)
          && lines.get(1).length() == CONTENTS_HASH.getHashFunction().bits() / 4) {
        return lines.get(1);
      }
    } catch (FileNotFoundException e) {
      // Not hashed yet.
    }
    byte[] buffer = new byte[1 << 16];
    for (Path file : tree.files) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try (InputStream in = file.getInputStream()) {
        for (int read; (read = in.read(buffer)) != -1; ) {
          if (Thread.interrupted()) {
            throw new InterruptedException();
          }
          tree.hasher.putBytes(buffer, 0, read);
        }
      }
    }
    String name = tree.hasher.hash().toString();
    FileSystemUtils.writeContentAsLatin1(digestFile, key + "\n" + name);
    return name;
  }

  private static Path contentsDigestPath(Path recordedInputsFile) {
    String baseName = recordedInputsFile.getBaseName();
    return recordedInputsFile.replaceName(
        baseName.substring(0, baseName.length() - RECORDED_INPUTS_SUFFIX.length())
            + CONTENTS_DIGEST_SUFFIX);
  }

  /** What {@link #addTreeToDigest} found below a tree so far. */
  private static final class DigestedTree {
    final Hasher hasher;

    /** The files whose contents follow the metadata in the digest, in that order. */
    final List<Path> files = new ArrayList<>();

    long newestChangeNanos = 0;

    DigestedTree(Hasher hasher) {
      this.hasher = hasher;
    }
  }

  /**
   * Adds the names, types, permissions, file sizes and symlink targets below and including {@code
   * dir} to the digest, and the files whose contents follow to {@link DigestedTree#files}.
   *
   * @return false if the tree can't be shared; see {@link #sharedContentsNameOf}
   */
  private static boolean addTreeToDigest(Path dir, DigestedTree tree)
      throws InterruptedException, IOException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
    Map<String, Object> dirAttributes = unixAttributes(dir);
    int dirMode = (int) dirAttributes.get("mode");
    if ((dirMode & 0222) != 0) {
      return false;
    }
    tree.newestChangeNanos = Math.max(tree.newestChangeNanos, changeTimeNanos(dirAttributes));
    var metadata = ByteStreams.newDataOutput();
    metadata.writeShort(dirMode & 07555);
    var dirents = new ArrayList<>(dir.readdir(Symlinks.NOFOLLOW));
    dirents.sort(null);
    metadata.writeInt(dirents.size());
    var subdirs = new ArrayList<Path>();
    for (Dirent dirent : dirents) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path child = dir.getChild(dirent.getName());
      writeString(metadata, dirent.getName());
      switch (dirent.getType()) {
        case DIRECTORY -> {
          metadata.writeByte('d');
          subdirs.add(child);
        }
        case FILE -> {
          Map<String, Object> attributes = unixAttributes(child);
          int mode = (int) attributes.get("mode");
          if ((mode & 0222) != 0 || (int) attributes.get("nlink") > 1) {
            return false;
          }
          tree.newestChangeNanos = Math.max(tree.newestChangeNanos, changeTimeNanos(attributes));
          metadata.writeByte('f');
          metadata.writeShort(mode & 07555);
          metadata.writeLong((long) attributes.get("size"));
          tree.files.add(child);
        }
        // Replacing a symlink changes the directory, and so its ctime.
        case SYMLINK -> {
          metadata.writeByte('l');
          writeString(metadata, child.readSymbolicLink().getPathString());
        }
        case UNKNOWN -> {
          return false;
        }
      }
    }
    tree.hasher.putBytes(metadata.toByteArray());
    for (Path subdir : subdirs) {
      if (!addTreeToDigest(subdir, tree)) {
        return false;
      }
    }
    return true;
  }

  private static long changeTimeNanos(Map<String, Object> attributes) {
    return ((FileTime) attributes.get("ctime")).to(TimeUnit.NANOSECONDS);
  }

  private static Map<String, Object> unixAttributes(Path path) throws IOException {
    return Files.readAttributes(
        path.getFileSystem().getNioPath(path.asFragment()),
        "unix:mode,nlink,size,ctime",
        LinkOption.NOFOLLOW_LINKS);
  }

  /** Writes a string of Bazel's internal encoding, whose chars are the bytes of a name on disk. */
  private static void writeString(ByteArrayDataOutput out, String string) {
    out.writeInt(string.length());
    out.write(string.getBytes(ISO_8859_1));
  }

  private static boolean hasUnixAttributes(Path path) {
    java.nio.file.Path nioPath = path.getFileSystem().getNioPath(path.asFragment());
    return nioPath != null
        && nioPath.getFileSystem().supportedFileAttributeViews().contains("unix");
  }

  private static void makeTreeReadOnly(Path dir, Map<Path, Integer> changed) throws IOException {
    for (Dirent dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      Path child = dir.getChild(dirent.getName());
      switch (dirent.getType()) {
        case DIRECTORY -> makeTreeReadOnly(child, changed);
        case FILE -> clearWritable(child, /* isFile= */ true, changed);
        // A symlink has the permissions of its target.
        case SYMLINK, UNKNOWN -> {}
      }
    }
    clearWritable(dir, /* isFile= */ false, changed);
  }

  private static void clearWritable(Path path, boolean isFile, Map<Path, Integer> changed)
      throws IOException {
    Map<String, Object> attributes =
        Files.readAttributes(
            path.getFileSystem().getNioPath(path.asFragment()),
            "unix:mode,nlink",
            LinkOption.NOFOLLOW_LINKS);
    int mode = (int) attributes.get("mode") & 07777;
    // A file with other links, such as one that --experimental_repository_cache_hardlinks linked
    // from the repository cache, shares its permissions with them.
    if ((mode & 0222) == 0 || (isFile && (int) attributes.get("nlink") > 1)) {
      return;
    }
    setUnixMode(path, mode & ~0222);
    changed.put(path, mode);
  }

  private static void setUnixMode(Path path, int mode) throws IOException {
    Files.setAttribute(
        path.getFileSystem().getNioPath(path.asFragment()),
        "unix:mode",
        mode,
        LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * Adds the owner's write permission to the directories and files below and including {@code dir}.
   */
  public static void makeTreeWritable(Path dir) throws IOException {
    for (Dirent dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      Path child = dir.getChild(dirent.getName());
      switch (dirent.getType()) {
        case DIRECTORY -> makeTreeWritable(child);
        case FILE -> child.setWritable(true);
        case SYMLINK, UNKNOWN -> {}
      }
    }
    dir.setWritable(true);
  }

  private synchronized void useNewEntry(String repoName, CandidateRepo entry) throws IOException {
    claim(repoName, entry, new UsedEntry(lockNewEntry(entry)));
  }

  private static FileSystemLock lockNewEntry(CandidateRepo entry) throws IOException {
    Path lockPath = entryLockPath(entry.recordedInputsFile());
    for (int attempt = 1; ; attempt++) {
      try {
        // Creates the entry directory again if it is missing.
        return FileSystemLock.tryGet(lockPath, LockMode.SHARED);
      } catch (LockAlreadyHeldException e) {
        // The name is a fresh UUID, so nobody else can hold this lock.
        throw new IOException(e);
      } catch (NoSuchFileException e) {
        // Garbage collection removed the entry directory, which is empty until the lock file is
        // created, between creating it and creating the lock file. Losing that race again needs
        // another collection to reach the directory in the same short window.
        if (attempt == NEW_ENTRY_LOCK_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  public void acquireSharedLock() throws IOException, InterruptedException {
    Preconditions.checkState(path != null);
    Preconditions.checkState(sharedLock == null, "this process already has the shared lock");
    root.createDirectoryAndParents();
    sharedLock = FileSystemLock.get(root.getRelative(LOCK_PATH), LockMode.SHARED);
  }

  public boolean holdsSharedLock() {
    return sharedLock != null;
  }

  public void releaseSharedLock() throws IOException {
    Preconditions.checkState(sharedLock != null);
    sharedLock.close();
    sharedLock = null;
  }

  /**
   * Creates a garbage collection {@link IdleTask} that deletes cached repos who are last accessed
   * more than {@code maxAge} ago as well as duplicated repos, with an idle delay of {@code
   * idleDelay}.
   *
   * @param maxAge the maximum age of cached repos to keep in the cache. If zero, no repo will be
   *     garbage collected due to age.
   * @param maxSize the maximum size in bytes of the cache after garbage collection, which then
   *     deletes the least recently used repos. If zero, the size of the cache is not limited.
   */
  public IdleTask createGcIdleTask(Duration maxAge, long maxSize, Duration idleDelay) {
    Preconditions.checkState(path != null);
    SizeLimit limit = sizeLimit(maxSize);
    return new IdleTask() {
      @Override
      public String displayName() {
        return "Repo contents cache garbage collection";
      }

      @Override
      public Duration delay() {
        return idleDelay;
      }

      @Override
      public void run() throws InterruptedException, IdleTaskException {
        collecting.lockInterruptibly();
        try {
          Preconditions.checkState(path != null);
          runGc(maxAge, limit);
          emptyTrash();
        } catch (IOException e) {
          throw new IdleTaskException(e);
        } finally {
          collecting.unlock();
        }
      }
    };
  }

  private void runGc(Duration maxAge, SizeLimit limit) throws InterruptedException, IOException {
    root.createDirectoryAndParents();
    root.setLastModifiedTime(Path.NOW_SENTINEL_TIME);
    Instant now = Instant.ofEpochMilli(root.getLastModifiedTime());
    Instant cutoff = maxAge.isZero() ? Instant.MIN : now.minus(maxAge);
    Instant queryOnlyCutoff = maxAge.isZero() ? Instant.MIN : now.minus(QUERY_ONLY_MAX_AGE);
    Path trashDir = ensureTrashDir();
    HashFunction sha256 = DigestHashFunction.SHA256.getHashFunction();

    for (Dirent dirent : root.readdir(Symlinks.NOFOLLOW)) {
      if (dirent.getType() != Dirent.Type.DIRECTORY || dirent.getName().equals(TRASH_PATH)) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path entryDir = root.getChild(dirent.getName());
      try {
        // Sort all recorded input files by descending mtime, so that deduplication keeps around the
        // most recent entry.
        var recordedInputsFiles =
            entryDir.getDirectoryEntries().stream()
                .filter(file -> file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX))
                .sorted(comparingLong(LocalRepoContentsCache::getLastModifiedTimeOrZero).reversed())
                .collect(toImmutableList());
        var seen = new HashSet<HashCode>();
        for (Path recordedInputsFile : recordedInputsFiles) {
          if (Thread.interrupted()) {
            throw new InterruptedException();
          }

          // In addition to deleting old entries, also remove identical entries. These may be
          // created when multiple Bazel servers fetch the same repo at the same time. The servers
          // that have their referenced entry deleted will roll over to the next entry on the next
          // build.
          //
          // Another server may collect garbage at the same time and delete the entry from under us,
          // in which case there is nothing left to do for it.
          try {
            Path contentsDir = CandidateRepo.fromRecordedInputsFile(recordedInputsFile).contentsDir;
            // As left by a server that died while it made the entry share its contents.
            if (!contentsDir.exists()) {
              deleteEntry(
                  recordedInputsFile, trashDir, file -> !contentsDir.exists(), new ArrayList<>());
            } else if (isQueryOnlyAndOlder(recordedInputsFile, queryOnlyCutoff)) {
              // Before the check for identical entries, which would delete one that analysis used
              // in favor of this one.
              deleteEntry(
                  recordedInputsFile,
                  trashDir,
                  file -> isQueryOnlyAndOlder(file, queryOnlyCutoff),
                  new ArrayList<>());
            } else if (Instant.ofEpochMilli(recordedInputsFile.getLastModifiedTime())
                    .isBefore(cutoff)
                || !seen.add(sha256.hashBytes(FileSystemUtils.readContent(recordedInputsFile)))) {
              deleteEntry(recordedInputsFile, trashDir, file -> true, new ArrayList<>());
            }
          } catch (FileNotFoundException e) {
            // Deleted by another server.
          }
        }
        deleteOrphanedContents(entryDir, now.minus(ORPHAN_MIN_AGE), trashDir);
        deleteOrphanFiles(entryDir, now.minus(ORPHAN_MIN_AGE));
        deleteOldRemoteHits(entryDir, cutoff);
      } catch (FileNotFoundException e) {
        // Removed as empty by this or another collection after deleting its last entry.
        continue;
      }
      // Also removes the directories that collections without this step left behind.
      deleteIfEmpty(entryDir);
    }
    if (readOnly && hasUnixAttributes(root) && claimSharingIfDue(now)) {
      shareIdenticalContents(trashDir);
    }
    if (!maxAge.isZero()) {
      collectOldLayout(cutoff, trashDir);
    }
    if (limit.enabled()) {
      // So that the free space counts the contents that sharing replaced.
      deleteCollectedTrash(trashDir);
      FileSystemUtils.touchFile(root.getChild(SIZE_CHECK_STAMP));
      deleteLeastRecentlyUsed(path, root, limit, now, trashDir);
    }
    deleteUnusedSharedContents(now, trashDir);
  }

  /**
   * Claims the search for entries to share, unless a server of any workspace started one in the
   * last {@link #SIZE_CHECK_INTERVAL}.
   */
  private boolean claimSharingIfDue(Instant now) throws IOException {
    Path stamp = root.getChild(SHARE_CHECK_STAMP);
    if (Instant.ofEpochMilli(getLastModifiedTimeOrZero(stamp))
        .isAfter(now.minus(SIZE_CHECK_INTERVAL))) {
      return false;
    }
    // Touched first, so that the servers that become idle meanwhile don't search as well.
    FileSystemUtils.touchFile(stamp);
    return true;
  }

  /**
   * Makes the read-only entries whose contents are identical to those of other entries or to shared
   * contents share them. Only the entries whose contents have the size and number of paths of
   * others are hashed, and their files read only once while they are unchanged, and an entry is
   * changed only while no server uses it. The fetch that creates an entry doesn't hash it, since it
   * is the first of its kind more often than not. The contents that an entry no longer needs are
   * left in the trash.
   */
  private void shareIdenticalContents(Path trashDir) throws InterruptedException, IOException {
    var unshared = new HashMap<TreeShape, List<Path>>();
    for (Dirent dirent : root.readdir(Symlinks.NOFOLLOW)) {
      if (dirent.getType() != Dirent.Type.DIRECTORY || dirent.getName().equals(TRASH_PATH)) {
        continue;
      }
      Collection<Path> files;
      try {
        files = root.getChild(dirent.getName()).getDirectoryEntries();
      } catch (FileNotFoundException e) {
        // Removed as empty by another collection.
        continue;
      }
      for (Path file : files) {
        if (!file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)) {
          continue;
        }
        Path contentsDir = CandidateRepo.fromRecordedInputsFile(file).contentsDir;
        try {
          if (contentsDir.isDirectory(Symlinks.NOFOLLOW)) {
            unshared.computeIfAbsent(treeShape(contentsDir), shape -> new ArrayList<>()).add(file);
          }
        } catch (IOException e) {
          // Deleted by another server's GC while walking it.
        }
      }
    }
    Path sharedDir = path.getChild(SHARED_CONTENTS_DIR);
    var sharedShapes = new HashSet<TreeShape>();
    if (!unshared.isEmpty() && sharedDir.isDirectory(Symlinks.NOFOLLOW)) {
      for (Dirent dirent : sharedDir.readdir(Symlinks.NOFOLLOW)) {
        if (dirent.getType() == Dirent.Type.DIRECTORY) {
          try {
            sharedShapes.add(treeShape(sharedDir.getChild(dirent.getName())));
          } catch (IOException e) {
            // Deleted by another server's GC while walking it.
          }
        }
      }
    }
    var entriesOfSharedContents = new HashMap<String, List<Path>>();
    for (var sameShape : unshared.entrySet()) {
      if (sameShape.getValue().size() < 2 && !sharedShapes.contains(sameShape.getKey())) {
        continue;
      }
      for (Path file : sameShape.getValue()) {
        Path contentsDir = CandidateRepo.fromRecordedInputsFile(file).contentsDir;
        try {
          String name = sharedContentsNameOf(file, contentsDir);
          if (name != null) {
            entriesOfSharedContents.computeIfAbsent(name, n -> new ArrayList<>()).add(file);
          }
        } catch (FileNotFoundException e) {
          // Deleted by another server's GC while hashing it.
        } catch (IOException e) {
          logger.atWarning().withCause(e).log(
              "Could not hash the repo contents cache entry %s; it keeps its own contents",
              contentsDir);
        }
      }
    }
    for (var identical : entriesOfSharedContents.entrySet()) {
      String name = identical.getKey();
      if (identical.getValue().size() < 2
          && !sharedDir.getChild(name).isDirectory(Symlinks.NOFOLLOW)) {
        continue;
      }
      for (Path file : identical.getValue()) {
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        shareContentsOfEntry(file, name, trashDir);
      }
    }
  }

  /**
   * Makes the contents directory of an entry that no server uses a symlink to the shared contents
   * {@code name}, after moving the directory there if they aren't there yet, or else to the trash.
   * If that fails, as when the shared contents belong to another user, the entry keeps its own
   * contents. A server that dies after moving the directory and before creating the symlink leaves
   * an entry without contents, which lookups skip and {@link #runGc} deletes, and shared contents
   * that no entry links, which {@link #deleteUnusedSharedContents} deletes.
   */
  private synchronized void shareContentsOfEntry(
      Path recordedInputsFile, String name, Path trashDir) throws InterruptedException {
    Path lockPath = entryLockPath(recordedInputsFile);
    if (usedEntries.containsKey(lockPath)) {
      return;
    }
    Path contentsDir = CandidateRepo.fromRecordedInputsFile(recordedInputsFile).contentsDir;
    Path sharedDir = path.getChild(SHARED_CONTENTS_DIR);
    try (var lock = FileSystemLock.tryGet(lockPath, LockMode.EXCLUSIVE)) {
      // Another server may have deleted the entry or shared its contents since it was hashed.
      if (!recordedInputsFile.exists() || !contentsDir.isDirectory(Symlinks.NOFOLLOW)) {
        return;
      }
      sharedDir.createDirectoryAndParents();
      boolean linked;
      synchronized (sharedContentsLock) {
        linked = linkSharedContents(contentsDir, sharedDir.getChild(name), trashDir);
      }
      if (linked) {
        contentsDigestPath(recordedInputsFile).delete();
      }
    } catch (LockAlreadyHeldException e) {
      // A server uses the entry, or a collection deletes it or shared contents.
    } catch (IOException e) {
      logger.atWarning().withCause(e).log(
          "Could not share the contents of the repo contents cache entry %s; it keeps its own",
          contentsDir);
    }
  }

  /**
   * Replaces {@code contentsDir} with a symlink to {@code shared}, moving it there if it isn't
   * there yet, or else to the trash. This holds the shared {@link #SHARED_CONTENTS_LOCK} meanwhile,
   * and the mtime this sets on the shared contents keeps a collection that listed the links before
   * the new one from deleting them; see {@link #deleteSharedContents}. If it fails, see {@link
   * #restoreMovedContents}.
   *
   * @return whether the entry links {@code shared} now, which fails if it is not a directory
   */
  private boolean linkSharedContents(Path contentsDir, Path shared, Path trashDir)
      throws InterruptedException, IOException {
    Path lockFile = shared.getParentDirectory().getChild(SHARED_CONTENTS_LOCK);
    IOException failure;
    try (var linking = FileSystemLock.tryGet(lockFile, LockMode.SHARED)) {
      boolean moved =
          !shared.exists(Symlinks.NOFOLLOW) && moveReadOnlyDirectory(contentsDir, shared);
      if (!moved && !shared.isDirectory(Symlinks.NOFOLLOW)) {
        return false;
      }
      Path ownContents =
          moved
              ? shared
              : contentsDir.replaceName(contentsDir.getBaseName() + UNSHARED_CONTENTS_SUFFIX);
      if (!moved && !moveReadOnlyDirectory(contentsDir, ownContents)) {
        return false;
      }
      try {
        contentsDir.createSymbolicLink(sharedContentsTarget(shared.getBaseName()));
        shared.setLastModifiedTime(Path.NOW_SENTINEL_TIME);
        if (!moved) {
          moveToTrash(ownContents, trashDir);
        }
        return true;
      } catch (IOException e) {
        if (contentsDir.isSymbolicLink()) {
          contentsDir.delete();
        }
        if (!moved) {
          moveReadOnlyDirectory(ownContents, contentsDir);
          throw e;
        }
        failure = e;
      }
    }
    restoreMovedContents(contentsDir, shared, lockFile);
    throw failure;
  }

  /**
   * Moves the contents that {@link #linkSharedContents} moved to {@code shared} back to the entry,
   * unless other entries link them by now: other servers may have linked their entries to them
   * while this one held the shared {@link #SHARED_CONTENTS_LOCK}. Under the exclusive lock, no
   * server is linking, and the entries that link them can be counted. If they are linked or that
   * lock is busy, the entry is left without contents, which lookups skip and {@link #runGc} deletes
   * so that the repo is fetched again.
   */
  private void restoreMovedContents(Path contentsDir, Path shared, Path lockFile)
      throws InterruptedException, IOException {
    try (var lock = FileSystemLock.tryGet(lockFile, LockMode.EXCLUSIVE)) {
      var links = new HashMap<String, Integer>();
      countSharedContentsLinks(root, links);
      if (!links.containsKey(shared.getBaseName())) {
        moveReadOnlyDirectory(shared, contentsDir);
      }
    } catch (LockAlreadyHeldException e) {
      // Another server is linking an entry to shared contents, maybe these.
    }
  }

  /**
   * Moves the shared contents that no entry links to the trash. Only those older than {@code
   * scanStart} are deleted, which is before this lists the entries: a server that links an entry
   * to shared contents sets their mtime after creating the symlink.
   */
  private void deleteUnusedSharedContents(Instant scanStart, Path trashDir)
      throws InterruptedException, IOException {
    Path sharedDir = path.getChild(SHARED_CONTENTS_DIR);
    if (!sharedDir.isDirectory()) {
      return;
    }
    var used = new HashMap<String, Integer>();
    countSharedContentsLinks(root, used);
    var trashed = new ArrayList<Path>();
    for (Dirent dirent : sharedDir.readdir(Symlinks.NOFOLLOW)) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      if (dirent.getType() == Dirent.Type.DIRECTORY && !used.containsKey(dirent.getName())) {
        deleteSharedContents(path, dirent.getName(), scanStart, trashDir, trashed);
      }
    }
  }

  /**
   * Counts the entries below {@code cacheRoot} that link each shared contents, including those
   * whose recorded inputs file a server has yet to create.
   */
  private static void countSharedContentsLinks(Path cacheRoot, Map<String, Integer> links)
      throws InterruptedException, IOException {
    for (Dirent dirent : cacheRoot.readdir(Symlinks.NOFOLLOW)) {
      if (dirent.getType() != Dirent.Type.DIRECTORY || dirent.getName().equals(TRASH_PATH)) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path entryDir = cacheRoot.getChild(dirent.getName());
      try {
        for (Dirent entry : entryDir.readdir(Symlinks.NOFOLLOW)) {
          if (Thread.interrupted()) {
            throw new InterruptedException();
          }
          if (entry.getType() == Dirent.Type.SYMLINK) {
            String shared =
                sharedContentsName(entryDir.getChild(entry.getName()).readSymbolicLink());
            if (shared != null) {
              links.merge(shared, 1, Integer::sum);
            }
          }
        }
      } catch (FileNotFoundException e) {
        // Deleted by another collection, which only deletes entries that no server uses.
      }
    }
  }

  /**
   * Moves shared contents to the trash, unless a server is linking an entry to shared contents or
   * did so since {@code scanStart}. The caller has seen no entry link them since then.
   *
   * @return whether they were deleted
   */
  private boolean deleteSharedContents(
      Path cachePath, String name, Instant scanStart, Path trashDir, Collection<Path> trashed)
      throws IOException {
    Path sharedDir = cachePath.getChild(SHARED_CONTENTS_DIR);
    Path shared = sharedDir.getChild(name);
    synchronized (sharedContentsLock) {
      try (var lock =
          FileSystemLock.tryGet(sharedDir.getChild(SHARED_CONTENTS_LOCK), LockMode.EXCLUSIVE)) {
        FileStatus status = shared.statIfFound(Symlinks.NOFOLLOW);
        if (status == null
            || !Instant.ofEpochMilli(status.getLastModifiedTime()).isBefore(scanStart)) {
          return false;
        }
        trashed.add(moveToTrash(shared, trashDir));
        return true;
      } catch (LockAlreadyHeldException e) {
        return false;
      }
    }
  }

  /** The limits of a collection, as they were when it was created or claimed. */
  private record SizeLimit(
      long maxSize, Duration keepRecent, long minFreeSpace, ToLongFunction<Path> usableSpace) {
    boolean enabled() {
      return maxSize > 0 || minFreeSpace > 0;
    }

    boolean diskLow(Path dir) {
      return minFreeSpace > 0 && usableSpace.applyAsLong(dir) < minFreeSpace;
    }
  }

  private synchronized SizeLimit sizeLimit(long maxSize) {
    return new SizeLimit(maxSize, keepRecent, minFreeSpace, usableSpace);
  }

  /** Deletes least recently used entries; see {@link #claimMaxSizeEnforcementIfDue}. */
  @FunctionalInterface
  public interface MaxSizeEnforcement {
    void run() throws InterruptedException, IOException;
  }

  /**
   * Claims the enforcement of {@code maxSize} at the end of a command, unless a server already did
   * so in the last {@link #SIZE_CHECK_INTERVAL}, or in the last {@link #LOW_DISK_CHECK_INTERVAL}
   * while the disk has less free space than set by {@link #setRetention}. A server that is never
   * idle long enough to run {@link #createGcIdleTask}, such as one running commands back to back
   * or shut down after a command, would otherwise never limit the size. This only looks at one
   * file and the free space of the disk.
   *
   * <p>The returned enforcement measures the whole cache, which can take many seconds, so the
   * caller runs it off the command thread rather than delay the command's result. It may run while
   * this process runs further commands: it works on the cache of the current {@link #getPath} even
   * if a later command changes it, keeps the entries this process uses, and doesn't take {@link
   * #LOCK_PATH}, which this process holds during a command.
   *
   * @param maxSize the maximum size in bytes of the cache, or zero for no limit
   * @return the enforcement to run, or null if it isn't due
   */
  @Nullable
  public MaxSizeEnforcement claimMaxSizeEnforcementIfDue(long maxSize, Instant now)
      throws IOException {
    Preconditions.checkState(path != null);
    SizeLimit limit = sizeLimit(maxSize);
    if (!limit.enabled()) {
      return null;
    }
    Path cachePath = path;
    Path cacheRoot = root;
    cacheRoot.createDirectoryAndParents();
    boolean diskLow = limit.diskLow(cacheRoot);
    if (maxSize <= 0 && !diskLow) {
      return null;
    }
    Path stamp = cacheRoot.getChild(SIZE_CHECK_STAMP);
    if (Instant.ofEpochMilli(getLastModifiedTimeOrZero(stamp))
        .isAfter(now.minus(diskLow ? LOW_DISK_CHECK_INTERVAL : SIZE_CHECK_INTERVAL))) {
      return null;
    }
    // Touched first, so that the servers finishing a command meanwhile don't measure as well.
    FileSystemUtils.touchFile(stamp);
    Path trashDir = ensureTrashDir();
    return () -> {
      collecting.lockInterruptibly();
      try {
        deleteLeastRecentlyUsed(cachePath, cacheRoot, limit, now, trashDir);
        // What else is in the trash needs the exclusive LOCK_PATH; the idle task deletes it.
        deleteCollectedTrash(trashDir);
      } finally {
        collecting.unlock();
      }
    };
  }

  /**
   * Deletes the entries that a Bazel without {@link #LAYOUT_DIR} left directly below the cache
   * path, which nothing reads any more, once they are older than the cutoff. Such a server keeps
   * using an entry between commands without holding a lock, so this follows its rules: an entry is
   * only touched while holding the exclusive global lock {@link #LOCK_PATH} of that layout, which
   * no such server holds while it runs a command.
   */
  private void collectOldLayout(Instant cutoff, Path trashDir)
      throws InterruptedException, IOException {
    Path oldLock = path.getChild(LOCK_PATH);
    for (Dirent dirent : path.readdir(Symlinks.NOFOLLOW)) {
      String name = dirent.getName();
      if (dirent.getType() != Dirent.Type.DIRECTORY
          || name.equals(TRASH_PATH)
          || name.equals(LAYOUT_DIR)) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try (var lock = FileSystemLock.tryGet(oldLock, LockMode.EXCLUSIVE)) {
        for (Path recordedInputsFile : path.getChild(name).getDirectoryEntries()) {
          if (recordedInputsFile.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)
              && Instant.ofEpochMilli(getLastModifiedTimeOrZero(recordedInputsFile))
                  .isBefore(cutoff)) {
            deleteOldLayoutEntry(recordedInputsFile, trashDir, new ArrayList<>());
          }
        }
      } catch (LockAlreadyHeldException e) {
        // A server of the old layout is running a command; try again at the next collection.
        return;
      }
    }
    // The trash of the old layout, which only servers that held the lock put things into.
    Path oldTrash = path.getChild(TRASH_PATH);
    try (var lock = FileSystemLock.tryGet(oldLock, LockMode.EXCLUSIVE)) {
      if (oldTrash.isDirectory()) {
        for (Path trashEntry : oldTrash.getDirectoryEntries()) {
          moveToTrash(trashEntry, trashDir);
        }
      }
    } catch (LockAlreadyHeldException e) {
      // Same as above.
    }
  }

  /**
   * Moves an entry of the old layout to the trash. The caller must hold the exclusive lock of the
   * old layout.
   *
   * @param trashed where the contents of the entry are added once in the trash
   * @return whether the entry was deleted, rather than already gone
   */
  private static boolean deleteOldLayoutEntry(
      Path recordedInputsFile, Path trashDir, Collection<Path> trashed) throws IOException {
    boolean existed = recordedInputsFile.delete();
    try {
      trashed.add(
          moveToTrash(
              CandidateRepo.fromRecordedInputsFile(recordedInputsFile).contentsDir, trashDir));
    } catch (FileNotFoundException e) {
      // The entry had no contents.
    }
    return existed;
  }

  /**
   * Moves an entry to the trash, unless a live server uses it or {@code stillGarbage}, which is
   * checked while the entry is locked, rejects it.
   *
   * @param trashed where the contents of the entry are added once in the trash
   * @return whether the entry was deleted
   */
  private synchronized boolean deleteEntry(
      Path recordedInputsFile,
      Path trashDir,
      Predicate<Path> stillGarbage,
      Collection<Path> trashed)
      throws IOException {
    Path lockPath = entryLockPath(recordedInputsFile);
    if (usedEntries.containsKey(lockPath)) {
      return false;
    }
    boolean existed;
    try (var lock = FileSystemLock.tryGet(lockPath, LockMode.EXCLUSIVE)) {
      // Another server may have deleted the entry between listing it and getting the lock.
      if (!recordedInputsFile.exists() || !stillGarbage.test(recordedInputsFile)) {
        return false;
      }
      existed = recordedInputsFile.delete();
      try {
        trashed.add(
            moveToTrash(
                CandidateRepo.fromRecordedInputsFile(recordedInputsFile).contentsDir, trashDir));
      } catch (FileNotFoundException e) {
        existed = false;
      }
      contentsDigestPath(recordedInputsFile).delete();
      queryOnlyPath(recordedInputsFile).delete();
      // Deleted while the lock is held: a server that opened the old file and gets the lock later
      // finds the recorded inputs file gone.
      lockPath.delete();
    } catch (LockAlreadyHeldException e) {
      return false;
    }
    // After the lock is closed: on Windows the open lock file keeps the directory non-empty.
    deleteIfEmpty(recordedInputsFile.getParentDirectory());
    return existed;
  }

  /**
   * Moves the contents directories below {@code entryDir} that have no recorded inputs file to the
   * trash, once they haven't changed for {@link #ORPHAN_MIN_AGE}, so that a symlink among them no
   * longer keeps shared contents from being deleted. Such a directory is only touched
   * while holding the exclusive lock of its entry, which a server moving a repo into the cache
   * holds from before the directory appears.
   *
   * <p>A directory that can't be moved is logged and left behind, so that it doesn't stop the rest
   * of the garbage collection.
   */
  private synchronized void deleteOrphanedContents(Path entryDir, Instant cutoff, Path trashDir)
      throws InterruptedException, IOException {
    for (Dirent dirent : entryDir.readdir(Symlinks.NOFOLLOW)) {
      Path recordedInputsFile = entryDir.getChild(dirent.getName() + RECORDED_INPUTS_SUFFIX);
      // A symlink is the contents directory of an entry that links shared contents.
      if ((dirent.getType() != Dirent.Type.DIRECTORY && dirent.getType() != Dirent.Type.SYMLINK)
          || recordedInputsFile.exists()) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path contentsDir = entryDir.getChild(dirent.getName());
      try {
        FileStatus status = contentsDir.statIfFound(Symlinks.NOFOLLOW);
        // Moving a repo into the cache renames its directory, which updates the ctime but not the
        // mtime. Checked before locking, so that no lock file is created for a recent directory.
        if (status == null
            || Instant.ofEpochMilli(
                    Math.max(status.getLastModifiedTime(), status.getLastChangeTime()))
                .isAfter(cutoff)) {
          continue;
        }
        Path lockPath = entryLockPath(recordedInputsFile);
        if (usedEntries.containsKey(lockPath)) {
          continue;
        }
        try (var lock = FileSystemLock.tryGet(lockPath, LockMode.EXCLUSIVE)) {
          // The entry may have been completed or deleted between listing it and getting the lock.
          if (recordedInputsFile.exists() || !contentsDir.exists(Symlinks.NOFOLLOW)) {
            continue;
          }
          moveToTrash(contentsDir, trashDir);
          lockPath.delete();
        } catch (LockAlreadyHeldException e) {
          // A server is moving the repo into the cache.
        }
      } catch (IOException e) {
        logger.atWarning().withCause(e).log(
            "Could not delete orphaned repo contents cache directory %s", contentsDir);
      }
    }
  }

  /**
   * Removes the directory of a predeclared inputs hash if it is empty, as it is once its last entry
   * is deleted. Left behind, such directories pile up, one per predeclared inputs hash ever
   * cached, and every later collection lists and walks them all.
   *
   * <p>Removing a directory fails if it isn't empty, so this never removes an entry. A server
   * moving a repo into the cache creates the directory and then the entry's lock file in it, and
   * creates both again if the directory was removed in between; see {@link #useNewEntry}. A server
   * using an existing entry treats a missing directory as a cache miss.
   */
  private static void deleteIfEmpty(Path entryDir) {
    try {
      entryDir.delete();
    } catch (IOException e) {
      // Not empty, which is what to expect for most directories.
    }
  }

  /**
   * Moves a contents directory, or an entry of the old layout's trash, to the trash. Deleting the
   * trash handles read-only directories below it.
   *
   * @return where in the trash the path is now
   */
  private static Path moveToTrash(Path path, Path trashDir) throws IOException {
    // Moving a directory to another parent directory updates its ".." entry, which requires write
    // permission on it on Unix, and a repo rule can leave the root of its repo read-only.
    if (path.isDirectory(Symlinks.NOFOLLOW) && !path.isWritable()) {
      path.setWritable(true);
    }
    // Use a UUID to avoid clashes.
    Path trashed = trashDir.getChild(GC_TRASH_PREFIX + UUID.randomUUID());
    path.renameTo(trashed);
    return trashed;
  }

  /** Deletes the stored remote hits that were stored before {@code cutoff}. */
  private void deleteOldRemoteHits(Path entryDir, Instant cutoff)
      throws IOException, InterruptedException {
    var oldHits =
        entryDir.getDirectoryEntries().stream()
            .filter(file -> isRemoteHitStoredBefore(file, cutoff))
            .collect(toImmutableList());
    if (oldHits.isEmpty()) {
      return;
    }
    try {
      changeRemoteHits(
          () -> {
            for (Path hit : oldHits) {
              if (isRemoteHitStoredBefore(hit, cutoff)) {
                var unused = hit.delete();
              }
            }
          });
    } catch (InterruptedIOException e) {
      Thread.interrupted();
      throw new InterruptedException(e.getMessage());
    }
  }

  private static boolean isRemoteHitStoredBefore(Path file, Instant cutoff) {
    return file.getBaseName().endsWith(REMOTE_HIT_SUFFIX)
        && Instant.ofEpochMilli(getLastModifiedTimeOrZero(file)).isBefore(cutoff);
  }

  /**
   * Deletes the lock files of entries that no longer exist, left by servers that found their entry
   * deleted, and their {@link #CONTENTS_DIGEST_SUFFIX} files, left by collections that hashed them
   * while another one deleted them, or {@link #QUERY_ONLY_SUFFIX} files. A lock or query-only file
   * is also there before its entry is, so only old ones are deleted.
   */
  private synchronized void deleteOrphanFiles(Path entryDir, Instant cutoff) throws IOException {
    for (Path file : entryDir.getDirectoryEntries()) {
      String name = file.getBaseName();
      if (name.endsWith(CONTENTS_DIGEST_SUFFIX)
          && !entryDir
              .getChild(
                  name.substring(0, name.length() - CONTENTS_DIGEST_SUFFIX.length())
                      + RECORDED_INPUTS_SUFFIX)
              .exists()) {
        file.delete();
        continue;
      }
      if (name.endsWith(QUERY_ONLY_SUFFIX)
          && !entryDir
              .getChild(
                  name.substring(0, name.length() - QUERY_ONLY_SUFFIX.length())
                      + RECORDED_INPUTS_SUFFIX)
              .exists()
          && Instant.ofEpochMilli(getLastModifiedTimeOrZero(file)).isBefore(cutoff)) {
        file.delete();
        continue;
      }
      if (!name.endsWith(ENTRY_LOCK_SUFFIX)
          || usedEntries.containsKey(file)
          || entryDir
              .getChild(
                  name.substring(0, name.length() - ENTRY_LOCK_SUFFIX.length())
                      + RECORDED_INPUTS_SUFFIX)
              .exists()
          || Instant.ofEpochMilli(getLastModifiedTimeOrZero(file)).isAfter(cutoff)) {
        continue;
      }
      try (var lock = FileSystemLock.tryGet(file, LockMode.EXCLUSIVE)) {
        file.delete();
      } catch (LockAlreadyHeldException e) {
        // Someone is about to create the entry.
      }
    }
  }

  /**
   * An entry measured for {@link #deleteLeastRecentlyUsed}, whose size leaves out the shared
   * contents it links, if any.
   */
  private record SizedEntry(
      Path recordedInputsFile,
      long mtimeNanos,
      long size,
      boolean oldLayout,
      @Nullable String sharedContents) {
    /** Whether the entry is still there and was not used since it was measured. */
    boolean unchanged() {
      return getLastModifiedTimeOrZero(recordedInputsFile) == mtimeNanos;
    }
  }

  /**
   * Deletes the least recently used entries of both layouts until the cache is at most {@code
   * maxSize} bytes, keeping those used in the last {@code keepRecent}, and further until the disk
   * has {@code minFreeSpace} free, recent ones included. Without the second limit, the cache
   * could fill the disk while it holds the repos that many workspaces fetch, and without the
   * first, it would delete repos that those workspaces fetch again right away. An entry that a
   * server uses, or that was used since it was measured, is kept, and so is one that another GC
   * deleted meanwhile. Entries of the old layout are only deleted while no server of that layout
   * runs a command, as in {@link #collectOldLayout}. Shared contents count once, and are deleted
   * with the last entry that links them. Deleted entries leave the trash right away, so that the
   * free space counts them.
   *
   * @param cachePath the cache path, which holds the entries of the old layout
   * @param cacheRoot {@code cachePath} plus {@link #LAYOUT_DIR}
   */
  private void deleteLeastRecentlyUsed(
      Path cachePath, Path cacheRoot, SizeLimit limit, Instant now, Path trashDir)
      throws InterruptedException, IOException {
    cacheRoot.setLastModifiedTime(Path.NOW_SENTINEL_TIME);
    Instant scanStart = Instant.ofEpochMilli(cacheRoot.getLastModifiedTime());
    var sharedLinks = new HashMap<String, Integer>();
    countSharedContentsLinks(cacheRoot, sharedLinks);
    var sharedSizes = new HashMap<String, Long>();
    for (String shared : sharedLinks.keySet()) {
      try {
        sharedSizes.put(
            shared, treeShape(cachePath.getChild(SHARED_CONTENTS_DIR).getChild(shared)).size());
      } catch (IOException e) {
        // Deleted by another server's GC while walking it.
      }
    }
    var entries = new ArrayList<SizedEntry>();
    long oldLayoutLeft = measureEntries(cachePath, true, entries);
    long total =
        measureEntries(cacheRoot, false, entries)
            + oldLayoutLeft
            + sharedSizes.values().stream().mapToLong(Long::longValue).sum();
    entries.sort(comparingLong(SizedEntry::mtimeNanos));
    long recentAfter = now.minus(limit.keepRecent()).toEpochMilli();
    boolean oldLayoutBusy = false;
    int deletedEntries = 0;
    long deletedBytes = 0;
    var trashed = new ArrayList<Path>();
    for (SizedEntry entry : entries) {
      if (!limit.diskLow(cacheRoot)
          && (limit.maxSize() <= 0
              || total <= limit.maxSize()
              || entry.mtimeNanos() > recentAfter)) {
        break;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      boolean deleted = false;
      if (!entry.oldLayout()) {
        deleted =
            deleteEntry(
                entry.recordedInputsFile(), trashDir, file -> entry.unchanged(), trashed);
      } else if (!oldLayoutBusy) {
        try (var lock =
            FileSystemLock.tryGet(cachePath.getChild(LOCK_PATH), LockMode.EXCLUSIVE)) {
          deleted =
              entry.unchanged()
                  && deleteOldLayoutEntry(entry.recordedInputsFile(), trashDir, trashed);
        } catch (LockAlreadyHeldException e) {
          // A server of the old layout is running a command, so its entries stay until the next
          // collection. Leave them out of the size rather than delete newer entries in their place.
          oldLayoutBusy = true;
          total -= oldLayoutLeft;
        }
        oldLayoutLeft -= entry.size();
      }
      if (deleted) {
        total -= entry.size();
        deletedEntries++;
        deletedBytes += entry.size();
        String shared = entry.sharedContents();
        if (shared != null
            && sharedLinks.merge(shared, -1, Integer::sum) == 0
            && sharedSizes.containsKey(shared)
            && deleteSharedContents(cachePath, shared, scanStart, trashDir, trashed)) {
          total -= sharedSizes.get(shared);
          deletedBytes += sharedSizes.get(shared);
        }
      }
      for (Path trashEntry : trashed) {
        deleteTrashEntry(trashEntry);
      }
      trashed.clear();
    }
    if (deletedEntries > 0) {
      logger.atInfo().log(
          "Deleted %d least recently used repo contents cache entries of %d bytes, %d bytes left",
          deletedEntries, deletedBytes, total);
    }
  }

  /**
   * Adds the entries below {@code dir}, the root of one of the layouts, to {@code entries}.
   *
   * @return their total size
   */
  private static long measureEntries(Path dir, boolean oldLayout, Collection<SizedEntry> entries)
      throws InterruptedException, IOException {
    long total = 0;
    for (Dirent dirent : dir.readdir(Symlinks.NOFOLLOW)) {
      if (dirent.getType() != Dirent.Type.DIRECTORY
          || dirent.getName().equals(TRASH_PATH)
          || dirent.getName().equals(LAYOUT_DIR)) {
        continue;
      }
      Collection<Path> files;
      try {
        files = dir.getChild(dirent.getName()).getDirectoryEntries();
      } catch (FileNotFoundException e) {
        // Removed as empty by another collection.
        continue;
      }
      for (Path file : files) {
        if (!file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)) {
          continue;
        }
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        long size;
        String shared = null;
        try {
          Path contentsDir = CandidateRepo.fromRecordedInputsFile(file).contentsDir;
          size = treeShape(contentsDir).size();
          if (contentsDir.isSymbolicLink()) {
            shared = sharedContentsName(contentsDir.readSymbolicLink());
          }
        } catch (IOException e) {
          // Deleted by another server's GC while walking it.
          continue;
        }
        total += size;
        entries.add(
            new SizedEntry(file, getLastModifiedTimeOrZero(file), size, oldLayout, shared));
      }
    }
    return total;
  }

  /** The total size of the files below a directory and the number of paths below it. */
  private record TreeShape(long size, long paths) {}

  /**
   * Measures the tree below {@code dir}, without following symlinks. The idle collection walks
   * every entry like this, so it checks for an interrupt at every path: the next command waits for
   * the idle task to stop.
   */
  private static TreeShape treeShape(Path dir) throws InterruptedException, IOException {
    long size = 0;
    long paths = 0;
    var pending = new ArrayDeque<Path>();
    pending.add(dir);
    while (!pending.isEmpty()) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path current = pending.remove();
      FileStatus status = current.statIfFound(Symlinks.NOFOLLOW);
      if (status == null) {
        continue;
      }
      paths++;
      if (status.isDirectory()) {
        pending.addAll(current.getDirectoryEntries());
      } else {
        size += status.getSize();
      }
    }
    return new TreeShape(size, paths);
  }

  private void emptyTrash() throws InterruptedException, IOException {
    Path trashDir = root.getChild(TRASH_PATH);
    deleteCollectedTrash(trashDir);
    // Another server may stage the marker file of a repo in the trash dir while moving the repo
    // into the cache, which only requires the shared lock. Trash entries have unique names, so
    // deleting only those listed under the exclusive lock leaves such a marker file alone. The
    // remaining entries are markers abandoned by a failed move, which are rare, so they wait for
    // a time when no command runs.
    Collection<Path> trashEntries;
    try (var lock = FileSystemLock.tryGet(root.getRelative(LOCK_PATH), LockMode.EXCLUSIVE)) {
      trashEntries = trashDir.getDirectoryEntries();
    } catch (LockAlreadyHeldException e) {
      return;
    }
    for (Path trashEntry : trashEntries) {
      deleteTrashEntry(trashEntry);
    }
  }

  /** Deletes what garbage collection put in the trash, which can go without a lock. */
  private static void deleteCollectedTrash(Path trashDir) throws InterruptedException, IOException {
    for (Path trashEntry : trashDir.getDirectoryEntries()) {
      if (trashEntry.getBaseName().startsWith(GC_TRASH_PREFIX)) {
        deleteTrashEntry(trashEntry);
      }
    }
  }

  /**
   * Deletes a tree in the trash, read-only directories included, checking for an interrupt at every
   * path: a repo can have hundreds of thousands of files, and the next command waits for the idle
   * task to stop. What an interrupt leaves is deleted by the next collection. Another server may
   * delete the same tree at the same time, so a path that is gone counts as deleted.
   */
  private static void deleteTrashEntry(Path path) throws InterruptedException, IOException {
    try {
      if (path.isDirectory(Symlinks.NOFOLLOW)) {
        // A repo rule may have left the directory unreadable, and the cache leaves it read-only.
        if (!path.isReadable() || !path.isExecutable()) {
          path.setReadable(true);
          path.setExecutable(true);
        }
        if (!path.isWritable()) {
          path.setWritable(true);
        }
        for (Dirent child : path.readdir(Symlinks.NOFOLLOW)) {
          deleteTrashEntry(path.getChild(child.getName()));
        }
      }
    } catch (FileNotFoundException e) {
      return;
    }
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
    path.delete();
  }

  private static long getLastModifiedTimeOrZero(Path path) {
    try {
      return path.getLastModifiedTime();
    } catch (IOException e) {
      // If we can't read the mtime from the entry, it's broken and treated as outdated.
      return 0L;
    }
  }
}
