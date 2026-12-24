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
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.Comparator.comparing;
import static java.util.Comparator.comparingLong;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.MINUTES;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.GoogleLogger;
import com.google.common.hash.HashCode;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hasher;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.google.devtools.build.lib.clock.BlazeClock;
import com.google.devtools.build.lib.clock.Clock;
import com.google.devtools.build.lib.events.Event;
import com.google.devtools.build.lib.events.EventHandler;
import com.google.devtools.build.lib.server.ExecLock;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.util.FileSystemLock;
import com.google.devtools.build.lib.util.FileSystemLock.LockAlreadyHeldException;
import com.google.devtools.build.lib.util.FileSystemLock.LockMode;
import com.google.devtools.build.lib.util.StringUtilities;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.FileSystem.NotASymlinkException;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Symlinks;
import com.google.devtools.build.lib.vfs.bazel.BazelHashFunctions;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/**
 * A cache directory that stores the contents of fetched repos across different workspaces.
 *
 * <p>The repo contents cache is laid out in two layers below {@link #LAYOUT_DIR}. The first layer
 * is a lookup by "predeclared inputs hash", which is defined as the hash of all predeclared inputs
 * of a repo (such as transitive bzl digest, repo attrs, starlark semantics, etc). Each distinct
 * predeclared inputs hash is its own entry directory in the first layer.
 *
 * <p>Inside each entry directory are pairs of directories and files {@code <UUID,
 * UUID.recorded_inputs>}. The file {@code UUID.recorded_inputs} contains the recorded inputs and
 * their values of a cached repo, and the directory {@code UUID} contains the cached repo contents.
 *
 * <p>On a cache hit (that is, the predeclared inputs hash matches, and recorded inputs are
 * up-to-date) in a command that analyzes, the recorded inputs file has its mtime updated. Commands
 * that only load packages, such as queries, load those of every {@code select()} branch, so their
 * hits are updated only once a later command of the same server analyzes a target that depends on
 * the repo (see {@link #refreshEntriesUsedBy}). Cached repos whose recorded inputs file is older
 * than {@code --repo_contents_cache_gc_max_age} are garbage collected, and so are the least
 * recently used ones while the cache is larger than {@code --repo_contents_cache_gc_max_size} or
 * its file system has less free space than {@code --repo_contents_cache_gc_min_free_space}, and
 * contents directories that have no recorded inputs file. For free space, the last use in a command
 * that doesn't analyze counts too (see {@link #LOADED_SUFFIX}). It
 * also counts for the repos that no command that analyzes ever used (see {@link
 * #QUERY_ONLY_SUFFIX}). They are garbage collected once no server that links them has run a command
 * for {@link #QUERY_ONLY_MAX_AGE}.
 *
 * <p>While a command runs, its server lists the entries it uses in a lease file in {@link
 * #LEASES_PATH} and holds a shared lock on the lease's lock file. For {@code bazel run}, the lock
 * is then handed over to the client and the program it executes, so the lease lives as long as the
 * program. Garbage collection skips the entries listed in the leases whose lock file is locked.
 * Commands hold the cache-wide lock {@link #LOCK_PATH} shared only while they add to their lease or
 * publish a new entry, and garbage collection holds it shared while it writes a size file. Garbage
 * collection holds it exclusively for as many predeclared inputs hashes, or in the size pass
 * deletions, as fit in {@link #gcLockHoldTime}.
 *
 * <p>With {@code --experimental_repo_contents_cache_read_only}, the directories and files of a repo
 * are made read-only when it is moved into the cache. Such entries are kept in their own entry
 * directories, whose names start with {@link #READ_ONLY_PREFIX}. Garbage collection then makes
 * entries with identical read-only contents share one copy in {@link #SHARED_CONTENTS_DIR}, which
 * their contents directory becomes a symlink to: a change to a .bzl file that a repo rule loads
 * changes the predeclared inputs hash of its repos, even if it doesn't change what they contain.
 * Leased entries keep their own contents. A shared copy is deleted once no entry links it. It counts
 * once for the limit on the size and for free space, which only delete it together with all entries
 * that link it, once none of them is in use.
 */
public final class LocalRepoContentsCache {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  public static final String RECORDED_INPUTS_SUFFIX = ".recorded_inputs";

  /**
   * The suffix of the file next to a cache entry that holds the total size in bytes of the files in
   * its contents directory. Entries never change once they are in the cache, so garbage collection
   * reads their size from this file instead of walking their contents every time.
   */
  public static final String SIZE_SUFFIX = ".size";

  /**
   * The suffix of the empty file next to a cache entry whose mtime is when a command that doesn't
   * analyze last used the entry. Only the check for free disk space and {@link #QUERY_ONLY_MAX_AGE}
   * go by it. The limits on the age and the size go by the mtime of the recorded inputs file, which
   * such a command doesn't update.
   */
  private static final String LOADED_SUFFIX = ".loaded";

  /**
   * The suffix of the empty file next to a cache entry that a command that doesn't analyze added.
   * It never changes. The first command that analyzes and uses the entry makes the recorded inputs
   * file newer than this one, which tells that not only queries use the entry (see {@link
   * #isQueryOnly}). Bazel versions that don't know this file do that too.
   */
  @VisibleForTesting static final String QUERY_ONLY_SUFFIX = ".query_only";

  /**
   * The path to a "lock" file, relative to {@link #LAYOUT_DIR}. Commands hold it shared while they
   * add an entry to their lease or publish a new entry. Garbage collection holds it shared while it
   * writes a size file, and exclusively while it reads the leases and deletes entries.
   */
  public static final String LOCK_PATH = "gc_lock";

  /**
   * The path to a trash directory relative to {@link #LAYOUT_DIR}.
   *
   * <p>Since deleting entire directories could take a bit of time, we create a trash directory
   * where we move the garbage directories to (which should be very fast). Then we can delete this
   * trash directory altogether at the end. This makes the GC process safe against being interrupted
   * in the middle (any undeleted trash is the first thing the next GC deletes). Also be sure to
   * name this trashDir something that couldn't ever be a predeclared inputs hash (starting with an
   * underscore should suffice).
   */
  public static final String TRASH_PATH = "_trash";

  /**
   * The directory of the leases of running commands, relative to {@link #LAYOUT_DIR}. A lease
   * {@code <ID>} consists of the lock file {@code <ID>.lock}, which everyone who needs the entries
   * holds shared, and the file {@code <ID>.entries}, which lists the entries the command uses as
   * {@code <entry directory>/<UUID>}, one per line.
   *
   * <p>A lease whose lock file isn't locked is taken for one that nobody uses any more. So if
   * servers share the cache but don't see each other's file locks, which can happen between a host
   * and a container, nothing protects the entries of their running commands.
   */
  public static final String LEASES_PATH = "_leases";

  /**
   * The directory below the cache path that holds the entries, the trash, the leases and the lock.
   * A Bazel version without leases would delete entries leased by running commands, so it must not
   * see these entries. It only looks at the directories next to this one, which none of its entries
   * are.
   *
   * <p>Builds that mark the entries in use differently must never share this directory, since each
   * one's garbage collection deletes the entries the other uses. So it is named anew whenever that
   * protocol changes. {@code v2} is taken by builds of an earlier revision of this layout, which
   * hold a shared lock on {@code <UUID>.lock} next to each entry they use instead of leasing it.
   *
   * <p>The garbage collection of every release that uses {@code v3} skips the directories in it
   * whose names start with an underscore, unless it knows them. So what older releases must not
   * touch gets such a name, like {@link #READ_ONLY_PREFIX}, and all still share the other entries.
   */
  public static final String LAYOUT_DIR = "v3";

  /**
   * The prefix of the names of the entry directories of read-only entries, which the predeclared
   * inputs hash follows.
   *
   * <p>Releases without {@code --experimental_repo_contents_cache_read_only} skip these because of
   * the underscore. To move an entry to the trash, they make its contents directory writable, and
   * if that is a symlink, the contents that other entries share.
   */
  @VisibleForTesting static final String READ_ONLY_PREFIX = "_read_only_";

  /**
   * The path to a "lock" file, relative to {@link #LAYOUT_DIR}, that a server holds exclusively
   * while it deletes entries to free disk space. Servers that found the disk low at the same time
   * would otherwise each delete as much as is missing.
   */
  @VisibleForTesting static final String FREE_SPACE_LOCK_PATH = "free_space_lock";

  /**
   * The directory, relative to {@link #LAYOUT_DIR}, of the contents that entries share, each named
   * after the digest of what it contains, and the size and digest files of each.
   */
  public static final String SHARED_CONTENTS_DIR = "_shared";

  /**
   * The suffix of the file next to a cache entry or shared contents that remembers how much of the
   * read-only contents was hashed and the digest of that; see {@link #hashContents}.
   */
  private static final String CONTENTS_DIGEST_SUFFIX = ".contents_digest";

  /**
   * The suffixes of the files next to a cache entry or shared contents that only garbage collection
   * reads.
   */
  private static final ImmutableList<String> SIDE_FILE_SUFFIXES =
      ImmutableList.of(SIZE_SUFFIX, LOADED_SUFFIX, QUERY_ONLY_SUFFIX, CONTENTS_DIGEST_SUFFIX);

  /**
   * The suffix of the name that garbage collection gives to the contents directory of an entry
   * while it replaces it with a symlink to identical shared contents.
   */
  private static final String UNSHARED_CONTENTS_SUFFIX = ".unshared";

  /** The hash function that names shared contents: BLAKE3, unless this Bazel was built without. */
  private static final HashFunction CONTENTS_HASH =
      (BazelHashFunctions.BLAKE3 != null ? BazelHashFunctions.BLAKE3 : DigestHashFunction.SHA256)
          .getHashFunction();

  private static final String LEASE_LOCK_SUFFIX = ".lock";
  private static final String LEASE_ENTRIES_SUFFIX = ".entries";

  /**
   * The prefix of the trash entries that garbage collection creates. The other trash entries are
   * marker files that commands stage while they move a repo into the cache.
   */
  private static final String GC_TRASH_PREFIX = "gc-";

  /** The age after which a staged marker file in the trash is left over from a dead server. */
  private static final Duration STAGED_MARKER_MAX_AGE = Duration.ofDays(1);

  /**
   * The age after which an unleased contents directory without a recorded inputs file is garbage.
   * Such a directory is left behind by a move into the cache that failed or whose server died, or
   * by a garbage collection that couldn't move it to the trash. Since moving a repo into the cache
   * leases the entry first, the lease alone protects a move in progress; the age is a second guard.
   */
  private static final Duration ORPHAN_MIN_AGE = Duration.ofHours(1);

  /**
   * Matches the names of entry directories, which are hex-encoded SHA-256 predeclared inputs
   * hashes, after {@link #READ_ONLY_PREFIX} for read-only entries.
   */
  private static final Pattern ENTRY_DIR_NAME =
      Pattern.compile("(" + READ_ONLY_PREFIX + ")?[0-9a-f]{64}");

  /** Like {@link #ENTRY_DIR_NAME}, but for the layout of older Bazel versions. */
  private static final Pattern OLD_LAYOUT_ENTRY_DIR_NAME = Pattern.compile("[0-9a-f]{64}");

  /**
   * How often a server updates the mtime of the recorded inputs file of an entry that its repos
   * keep linking to. Garbage collection by size deletes the entries with the oldest mtime first, so
   * the mtime must follow use, but a server may link thousands of entries in every command.
   */
  private static final Duration TOUCH_INTERVAL = Duration.ofHours(1);

  /**
   * How long ago the {@link #lastUseNanos} of an entry that no command that analyzes ever used must
   * be for it to be deleted. A query over all dependencies fetches the repos of every host and
   * every {@code select()} branch, although builds on this machine need only a few of them. A day
   * is long enough for repeated queries to share them. The recorded last use can be up to {@link
   * #TOUCH_INTERVAL} older than the actual one, so an entry can go after 23 hours without use.
   */
  private static final Duration QUERY_ONLY_MAX_AGE = Duration.ofDays(1);

  private final Clock clock;

  @Nullable private Path path;

  /** {@link #path} plus {@link #LAYOUT_DIR}. */
  @Nullable private Path root;

  /**
   * The leases of the running command by the {@link #LAYOUT_DIR} of the cache they are in, or null
   * if no command is running. While {@link #root} is set, one of them is there. The others are for
   * repos that still link into the cache of an earlier path.
   */
  @GuardedBy("this")
  @Nullable
  private Map<Path, Lease> commandLeases;

  /**
   * The entries of each lease that {@link #handOverLeases} returned and that this server still
   * holds the lock of, by the ID of the lease. They can be in the caches of earlier paths, which
   * may be the current one under another name.
   */
  @GuardedBy("this")
  private final Map<String, ImmutableSet<String>> handedOverLeases = new HashMap<>();

  /**
   * The contents directory of the entry that each repo of this server linked the last time it was
   * set up from the cache. This survives changes of the cache path, since Skyframe keeps repos that
   * link into the cache of an earlier path, and a command may set the path more than once.
   */
  private final Map<String, Path> entryOfRepo = new ConcurrentHashMap<>();

  /**
   * Like {@link #entryOfRepo}, but for repos that link to an entry in the layout of older Bazel
   * versions, which has no leases.
   */
  private final Map<String, Path> oldLayoutEntryOfRepo = new ConcurrentHashMap<>();

  /**
   * The cache-wide locks of older Bazel versions that the running command holds shared, as commands
   * of these versions do, by the {@link #directoryKey} of the cache. Their garbage collection and
   * that of this version only delete entries in the old layout while no command holds the lock.
   */
  @GuardedBy("this")
  private final Map<Object, FileSystemLock> oldLayoutLocks = new HashMap<>();

  /** The paths, as repos link to them, of the caches that {@link #oldLayoutLocks} covers. */
  @GuardedBy("this")
  private final Set<Path> lockedOldLayouts = new HashSet<>();

  private boolean readOnlyRequested;

  /**
   * Whether read-only entries are used: they were requested and the cache's file system can make
   * them read-only. Otherwise a change of the flag would only refetch repos into a second, equally
   * writable entry.
   */
  private boolean readOnly;

  /**
   * The contents directories this server failed to move to the trash, so that a failure that
   * repeats in every garbage collection is logged as a warning only once.
   */
  private final Set<Path> unmovableDirs = ConcurrentHashMap.newKeySet();

  /**
   * How long garbage collection holds the cache-wide lock exclusively before it releases it for
   * waiting commands. Within that time it handles as many predeclared inputs hashes as it can.
   */
  private Duration gcLockHoldTime = Duration.ofMillis(50);

  /**
   * After how many bytes garbage collection remembers the digest of the contents it hashes, so that
   * a new command, which interrupts it, costs it at most the work on that many. The digest and thus
   * the names of shared contents depend on this.
   */
  private long hashChunkSize = 64 << 20;

  /**
   * The {@link Clock#currentTimeMillis} at which this server last updated the mtime of the recorded
   * inputs file of each entry, by its contents directory. {@link Clock#nanoTime} may stand still
   * while the machine is suspended, but the mtime gets older.
   */
  private final Map<Path, Long> lastTouchMillis = new ConcurrentHashMap<>();

  /** Like {@link #lastTouchMillis}, but for the {@link #LOADED_SUFFIX} file of each entry. */
  private final Map<Path, Long> lastLoadedMillis = new ConcurrentHashMap<>();

  /**
   * The contents directories of the entries whose last use this server couldn't record, for example
   * because the disk is full. They may look old although a repo of this server links them, so it
   * deletes them neither for free disk space nor because of {@link #QUERY_ONLY_MAX_AGE}, and
   * doesn't make them share contents. Every command tries again when it starts and ends.
   */
  private final Set<Path> unrecordedUses = ConcurrentHashMap.newKeySet();

  /** Whether {@link #moveToCache} measures new entries. */
  private volatile boolean measureNewEntries;

  /**
   * The {@linkplain #root roots} of the caches this server added an entry to since {@link
   * #createSizeLimitIdleTask} last limited their size. Only adding an entry makes a cache grow, so
   * the size of the others needs no check.
   */
  private final Set<Path> grownCaches = ConcurrentHashMap.newKeySet();

  /** Returns how many bytes this process can still write to the file system of a path. */
  @FunctionalInterface
  @VisibleForTesting
  interface UsableSpace {
    long of(Path path) throws IOException;
  }

  private UsableSpace usableSpace = path -> usableSpaceOf(path.getPathFile());

  /** How many bytes were missing after a check for free disk space deleted all it may delete. */
  private record SpaceShortage(Path path, long minFreeSpace, long missing) {}

  /** What the last complete check for free disk space found, or null if enough was free. */
  @Nullable private volatile SpaceShortage spaceShortage;

  private record SpaceWarning(Path path, long minFreeSpace) {}

  /**
   * What {@link #freeSpaceWarning} last warned about, or null if a check found enough free space
   * since. A disk can stay low for many commands, which shouldn't all repeat the warning.
   *
   * <p>This and {@link #spaceShortage} contain the path of the cache because {@link #setPath} can't
   * tell whether the cache has changed: every command first sets the default path, and then that of
   * {@code --repo_contents_cache}.
   */
  @Nullable private volatile SpaceWarning lastSpaceWarning;

  /** The lease files of one command in one cache, and the entries listed in them. */
  private record Lease(
      String id, Path lockFile, Path entriesFile, FileSystemLock lock, Set<String> entries) {}

  public LocalRepoContentsCache() {
    this(BlazeClock.instance());
  }

  @VisibleForTesting
  LocalRepoContentsCache(Clock clock) {
    this.clock = clock;
  }

  @VisibleForTesting
  void setGcLockHoldTime(Duration gcLockHoldTime) {
    this.gcLockHoldTime = gcLockHoldTime;
  }

  @VisibleForTesting
  void setHashChunkSize(long hashChunkSize) {
    this.hashChunkSize = hashChunkSize;
  }

  @VisibleForTesting
  void setUsableSpace(UsableSpace usableSpace) {
    this.usableSpace = usableSpace;
  }

  /** Whether the current command analyzes, which makes its cache hits update the entry's mtime. */
  private volatile boolean commandAnalyzes = true;

  /**
   * The entries that repos of this server link after a cache hit in a command that doesn't
   * analyze, and whose mtime no command has updated since. Neither the lease of a later command nor
   * a reuse of the repo updates their mtime, only {@link #refreshEntriesUsedBy}. Until then, their
   * use is recorded in their {@link #LOADED_SUFFIX} file.
   */
  private final Map<String, CandidateRepo> notRefreshedEntryOfRepo = new ConcurrentHashMap<>();

  public void setPath(@Nullable Path path) {
    this.path = path;
    this.root = path == null ? null : path.getChild(LAYOUT_DIR);
    updateReadOnly();
  }

  /**
   * Sets whether repos moved into the cache from now on are made read-only, and whether to look up
   * read-only or writable entries. Has no effect if the cache's filesystem has no Unix file
   * permissions and link counts, as on Windows.
   */
  public void setReadOnly(boolean readOnly) {
    this.readOnlyRequested = readOnly;
    updateReadOnly();
  }

  private void updateReadOnly() {
    readOnly = readOnlyRequested && path != null && supportsReadOnlyEntries(path);
  }

  private static boolean supportsReadOnlyEntries(Path path) {
    java.nio.file.Path nioPath = path.getFileSystem().getNioPath(path.asFragment());
    // makeReadOnly needs link counts, which aren't available on Windows.
    return nioPath != null
        && nioPath.getFileSystem().supportedFileAttributeViews().contains("unix");
  }

  /**
   * Returns the entry directory for a predeclared inputs hash.
   *
   * <p>Read-only entries are kept in a different entry directory than writable ones, so that a
   * workspace that doesn't ask for read-only entries never gets one from a workspace that does.
   */
  private Path getEntryDir(String predeclaredInputHash) {
    return getEntryDir(predeclaredInputHash, readOnly);
  }

  private Path getEntryDir(String predeclaredInputHash, boolean readOnly) {
    return root.getChild((readOnly ? READ_ONLY_PREFIX : "") + predeclaredInputHash);
  }

  /**
   * Returns whether {@code repoDir} is a symlink to a cached repo for the given predeclared inputs
   * hash that was made read-only if this cache isn't set to make repos read-only, or vice versa.
   * Such a repo must be looked up again to honor a change of {@code
   * --experimental_repo_contents_cache_read_only}.
   */
  public boolean isLinkedToEntryWithOtherReadOnlySetting(
      Path repoDir, String predeclaredInputHash) {
    Preconditions.checkState(root != null);
    PathFragment target;
    try {
      target = repoDir.readSymbolicLink();
    } catch (IOException e) {
      // Not a symlink, so not a cached repo.
      return false;
    }
    return repoDir
        .getParentDirectory()
        .getRelative(target)
        .getParentDirectory()
        .equals(getEntryDir(predeclaredInputHash, !readOnly));
  }

  @Nullable
  public Path getPath() {
    return path;
  }

  /**
   * Sets whether {@link #moveToCache} measures the size of new entries. Garbage collection measures
   * entries without a stored size when it needs it, so this only saves that work when a limit on
   * the cache size or the free disk space is set.
   */
  public void setMeasureNewEntries(boolean measureNewEntries) {
    this.measureNewEntries = measureNewEntries;
  }

  /** Returns the directory that contains the entries, or null if the cache is disabled. */
  @Nullable
  public Path getEntriesPath() {
    return root;
  }

  public boolean isEnabled() {
    return path != null;
  }

  /** Sets whether the current command analyzes, see {@link #recordHit}. */
  public void setCommandAnalyzes(boolean commandAnalyzes) {
    this.commandAnalyzes = commandAnalyzes;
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

    /** Returns the entry as {@code <predeclared inputs hash>/<UUID>}. */
    private String id() {
      return contentsDir.getParentDirectory().getBaseName() + "/" + contentsDir.getBaseName();
    }
  }

  /** Returns the list of candidate repos for the given predeclared input hash. */
  public ImmutableList<CandidateRepo> getCandidateRepos(String predeclaredInputHash) {
    Preconditions.checkState(root != null);
    Path entryDir = getEntryDir(predeclaredInputHash);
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

  private Path ensureTrashDir() throws IOException {
    Preconditions.checkState(root != null);
    Path trashDir = root.getChild(TRASH_PATH);
    trashDir.createDirectoryAndParents();
    return trashDir;
  }

  /**
   * Starts the leases of a command. They list the entries that the repos of this server linked in
   * earlier commands, so that garbage collection keeps them while the command runs, and marks them
   * as used, since Skyframe may reuse those repos without looking them up again. This includes
   * entries in the cache of an earlier path, also if the cache is disabled now. For entries that
   * only commands without analysis used, this only updates the {@link #LOADED_SUFFIX} file and
   * leaves the rest to {@link #refreshEntriesUsedBy}.
   *
   * <p>Entries in the layout of older Bazel versions are kept by the lock of these versions
   * instead.
   */
  public synchronized void startCommand() throws IOException, InterruptedException {
    Preconditions.checkState(commandLeases == null, "a command is already running");
    var linkedEntries = new HashMap<Path, Set<String>>();
    for (Path contentsDir : entryOfRepo.values()) {
      linkedEntries
          .computeIfAbsent(entriesPathOf(contentsDir), unused -> new HashSet<>())
          .add(entryOf(contentsDir).id());
    }
    var leases = new HashMap<Path, Lease>();
    if (root != null) {
      var entries = linkedEntries.remove(root);
      leases.put(root, startLease(root, entries == null ? new HashSet<>() : entries));
    }
    commandLeases = leases;
    for (var entriesPathAndEntries : linkedEntries.entrySet()) {
      Path entriesPath = entriesPathAndEntries.getKey();
      try {
        if (!entriesPath.exists()) {
          // Don't create a cache that was deleted since again.
          continue;
        }
        leases.put(entriesPath, startLease(entriesPath, entriesPathAndEntries.getValue()));
      } catch (IOException e) {
        // The command may not need these repos.
        logger.atWarning().withCause(e).log(
            "Could not lease the entries in use in the repo contents cache %s", entriesPath);
      }
    }
    for (Path contentsDir : oldLayoutEntryOfRepo.values()) {
      Path cachePath = entriesPathOf(contentsDir);
      try {
        if (cachePath.exists()) {
          lockOldLayout(cachePath);
        }
      } catch (IOException e) {
        logger.atWarning().withCause(e).log(
            "Could not lock the old layout of the repo contents cache %s", cachePath);
      }
    }
    touchLinkedEntries();
  }

  /** Keeps the entries in the layout of older Bazel versions until the running command ends. */
  @GuardedBy("this")
  private void lockOldLayout(Path cachePath) throws IOException, InterruptedException {
    if (commandLeases == null || lockedOldLayouts.contains(cachePath)) {
      return;
    }
    // Repos can link to the same cache through different paths. The JVM throws if a process locks a
    // file twice, and on POSIX, closing the second channel would release the first lock.
    Object key = directoryKey(cachePath);
    if (!oldLayoutLocks.containsKey(key)) {
      oldLayoutLocks.put(key, FileSystemLock.get(cachePath.getChild(LOCK_PATH), LockMode.SHARED));
    }
    lockedOldLayouts.add(cachePath);
  }

  /** Returns a key that is the same for all paths of an existing directory. */
  private static Object directoryKey(Path dir) throws IOException {
    java.nio.file.Path nioPath = dir.getPathFile().toPath();
    Object fileKey = Files.readAttributes(nioPath, BasicFileAttributes.class).fileKey();
    // Windows has no file keys, but there the real path also has the letter case on disk.
    return fileKey != null ? fileKey : nioPath.toRealPath();
  }

  private static Lease startLease(Path entriesPath, Set<String> entries)
      throws IOException, InterruptedException {
    try (var gcLock = FileSystemLock.get(entriesPath.getChild(LOCK_PATH), LockMode.SHARED)) {
      return createLease(entriesPath, entries);
    }
  }

  /** Creates a lease in the given cache. The caller must hold its cache-wide lock shared. */
  private static Lease createLease(Path entriesPath, Set<String> entries) throws IOException {
    String id = UUID.randomUUID().toString();
    Path leasesDir = entriesPath.getChild(LEASES_PATH);
    Path lockFile = leasesDir.getChild(id + LEASE_LOCK_SUFFIX);
    Path entriesFile = leasesDir.getChild(id + LEASE_ENTRIES_SUFFIX);
    // No other process knows the new lock file yet.
    var lock = FileSystemLock.tryGet(lockFile, LockMode.SHARED);
    try {
      appendLines(entriesFile, entries);
    } catch (IOException e) {
      try {
        lock.close();
        lockFile.delete();
      } catch (IOException cleanupFailure) {
        e.addSuppressed(cleanupFailure);
      }
      throw e;
    }
    return new Lease(id, lockFile, entriesFile, lock, entries);
  }

  /**
   * Hands over the leases of the running command, if any, to the program that the client executes
   * after the command. {@link #endCommand}, which must run before the locks are released, then
   * leaves them alone.
   *
   * <p>The returned locks only keep the leases alive until the client has locked the files. The
   * lease files stay when they are released, since the client and the program don't know about
   * them. Garbage collection deletes them once nobody holds the lock.
   */
  public synchronized ImmutableList<ExecLock> handOverLeases() {
    if (commandLeases == null) {
      return ImmutableList.of();
    }
    var locks = ImmutableList.<ExecLock>builder();
    for (Lease lease : commandLeases.values()) {
      handedOverLeases.put(lease.id(), ImmutableSet.copyOf(lease.entries()));
      locks.add(
          new ExecLock() {
            @Override
            public Path file() {
              return lease.lockFile();
            }

            @Override
            public void release() {
              // Garbage collection must not open the lock file while this process holds the lock,
              // see LeaseReader, so forget the lease only after the lock is released.
              synchronized (LocalRepoContentsCache.this) {
                closeLeaseLock(lease);
                handedOverLeases.remove(lease.id());
              }
            }
          });
    }
    return locks.build();
  }

  private static void closeLeaseLock(Lease lease) {
    try {
      lease.lock().close();
    } catch (IOException e) {
      logger.atWarning().withCause(e).log("Could not release the lease %s", lease.lockFile());
    }
  }

  /**
   * Ends the leases of the running command, if any. Marks the entries that the repos of this server
   * link as used again first, since a long command may have marked them hours ago, and garbage
   * collection only goes by that once the leases have ended.
   *
   * <p>Failing to delete the lease files doesn't fail the command: once the lease lock is released,
   * garbage collection deletes the lease as one of a dead server.
   */
  public synchronized void endCommand() {
    if (commandLeases == null) {
      return;
    }
    touchLinkedEntries();
    Map<Path, Lease> ending = commandLeases;
    commandLeases = null;
    ending.forEach(
        (entriesPath, lease) -> {
          if (!handedOverLeases.containsKey(lease.id())) {
            endLease(entriesPath, lease);
          }
        });
    oldLayoutLocks.forEach(
        (key, lock) -> {
          try {
            lock.close();
          } catch (IOException e) {
            logger.atWarning().withCause(e).log(
                "Could not unlock the old layout of the repo contents cache %s", key);
          }
        });
    oldLayoutLocks.clear();
    lockedOldLayouts.clear();
  }

  private static void endLease(Path entriesPath, Lease ending) {
    // Garbage collection reads the entries file while it holds the cache-wide lock exclusively. On
    // Windows, a file another process has open can't be deleted, so delete it under the shared
    // lock.
    try (var gcLock = FileSystemLock.get(entriesPath.getChild(LOCK_PATH), LockMode.SHARED)) {
      deleteLeaseFile(ending.entriesFile());
    } catch (IOException e) {
      logger.atInfo().withCause(e).log("Could not lock the repo contents cache to end the lease");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    closeLeaseLock(ending);
    // A garbage collection that checks whether the lease is live may have the lock file open.
    deleteLeaseFile(ending.lockFile());
  }

  private static void deleteLeaseFile(Path file) {
    try {
      file.delete();
    } catch (IOException e) {
      logger.atInfo().withCause(e).log("Could not delete %s", file);
    }
  }

  /**
   * Adds a cache entry to the lease of the running command, so that garbage collection keeps it
   * until the command ends.
   *
   * @return false if the entry is gone or can't be leased; the caller must then treat it as a miss
   */
  public synchronized boolean useEntry(CandidateRepo candidate) throws InterruptedException {
    Preconditions.checkState(root != null);
    try (var gcLock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.SHARED)) {
      // An entry without contents, or whose contents link shared contents that are gone, is left
      // by a garbage collection that died while it made the entry share its contents. Garbage
      // collection deletes it.
      if (!isComplete(candidate)) {
        return false;
      }
      addToLease(candidate);
      return true;
    } catch (IOException e) {
      logger.atWarning().withCause(e).log(
          "Could not lease repo contents cache entry %s", candidate.contentsDir());
      return false;
    }
  }

  /**
   * Records that a repo of this server links the given cache entry, which the caller leased and
   * just created.
   */
  private void recordLink(String repoName, CandidateRepo candidate) {
    entryOfRepo.put(repoName, candidate.contentsDir());
    notRefreshedEntryOfRepo.remove(repoName);
    lastTouchMillis.put(candidate.contentsDir(), clock.currentTimeMillis());
  }

  /**
   * Records that the repo {@code repoName} links the entry it got from a cache hit, which the
   * caller leased. A command that analyzes updates the entry's mtime, which garbage collection goes
   * by. Other commands leave that to {@link #refreshEntriesUsedBy}, since a query loads the repos of
   * every {@code select()} branch, including those of other platforms.
   */
  public void recordHit(String repoName, CandidateRepo candidate) {
    entryOfRepo.put(repoName, candidate.contentsDir());
    if (commandAnalyzes) {
      notRefreshedEntryOfRepo.remove(repoName);
      touch(candidate);
    } else {
      notRefreshedEntryOfRepo.put(repoName, candidate);
    }
  }

  /**
   * Updates the mtime of the entries that only commands without analysis got from the cache, whose
   * repo {@code usedByAnalysis} accepts. Called at the end of a command that analyzes, while its
   * lease still keeps the entries, as its targets may depend on a repo that an earlier command of
   * the same server already linked.
   */
  public void refreshEntriesUsedBy(Predicate<String> usedByAnalysis) {
    notRefreshedEntryOfRepo
        .entrySet()
        .removeIf(
            repoAndEntry -> {
              if (!usedByAnalysis.test(repoAndEntry.getKey())) {
                return false;
              }
              touch(repoAndEntry.getValue());
              return true;
            });
  }

  /**
   * Forgets the entry a repo of this server linked, before the repo is set up again, so that later
   * commands don't lease an entry the repo no longer links.
   */
  public void forgetLink(String repoName) {
    notRefreshedEntryOfRepo.remove(repoName);
    for (var entries : ImmutableList.of(entryOfRepo, oldLayoutEntryOfRepo)) {
      Path contentsDir = entries.remove(repoName);
      if (contentsDir != null) {
        lastTouchMillis.remove(contentsDir);
        lastLoadedMillis.remove(contentsDir);
        unrecordedUses.remove(contentsDir);
      }
    }
  }

  /** Returns the entry with the given contents directory. */
  private static CandidateRepo entryOf(Path contentsDir) {
    return new CandidateRepo(sideFile(contentsDir, RECORDED_INPUTS_SUFFIX), contentsDir);
  }

  /** Returns the {@link #LAYOUT_DIR} of the cache that the entry with these contents is in. */
  private static Path entriesPathOf(Path contentsDir) {
    return contentsDir.getParentDirectory().getParentDirectory();
  }

  /**
   * Marks the leased entries that the repos of this server link as used. For those that are left to
   * {@link #refreshEntriesUsedBy}, only the check for free disk space and {@link
   * #QUERY_ONLY_MAX_AGE} count this.
   */
  @GuardedBy("this")
  private void touchLinkedEntries() {
    for (var repoAndEntry : entryOfRepo.entrySet()) {
      Path contentsDir = repoAndEntry.getValue();
      if (!commandLeases.containsKey(entriesPathOf(contentsDir))) {
        continue;
      }
      if (notRefreshedEntryOfRepo.containsKey(repoAndEntry.getKey())) {
        markLoadedAtMostHourly(contentsDir);
      } else {
        touchAtMostHourly(entryOf(contentsDir));
      }
    }
    for (Path contentsDir : oldLayoutEntryOfRepo.values()) {
      if (lockedOldLayouts.contains(entriesPathOf(contentsDir))) {
        touchAtMostHourly(entryOf(contentsDir));
      }
    }
  }

  /**
   * Updates the mtime of the recorded inputs file of an entry this server uses, unless it did so
   * within {@link #TOUCH_INTERVAL}.
   */
  private void touchAtMostHourly(CandidateRepo candidate) {
    if (isTouchDue(lastTouchMillis, candidate.contentsDir())) {
      touch(candidate);
    }
  }

  /** Updates the mtime of the recorded inputs file, to delay GC for this entry. */
  private void touch(CandidateRepo candidate) {
    try {
      candidate.recordedInputsFile().setLastModifiedTimeNanos(Path.NOW_SENTINEL_TIME);
      useRecorded(lastTouchMillis, candidate.contentsDir());
    } catch (IOException e) {
      useNotRecorded(lastTouchMillis, candidate.contentsDir(), e);
    }
  }

  /** Like {@link #touchAtMostHourly}, but for the {@link #LOADED_SUFFIX} file of an entry. */
  private void markLoadedAtMostHourly(Path contentsDir) {
    if (isTouchDue(lastLoadedMillis, contentsDir)) {
      try {
        FileSystemUtils.touchFile(sideFile(contentsDir, LOADED_SUFFIX));
        useRecorded(lastLoadedMillis, contentsDir);
      } catch (IOException e) {
        useNotRecorded(lastLoadedMillis, contentsDir, e);
      }
    }
  }

  private void useRecorded(Map<Path, Long> lastMillis, Path contentsDir) {
    lastMillis.put(contentsDir, clock.currentTimeMillis());
    unrecordedUses.remove(contentsDir);
  }

  private void useNotRecorded(Map<Path, Long> lastMillis, Path contentsDir, IOException e) {
    lastMillis.remove(contentsDir);
    unrecordedUses.add(contentsDir);
    // In a cache of another user, this fails for every entry.
    logger.atInfo().atMostEvery(1, MINUTES).withCause(e).log(
        "Could not record the use of %s", contentsDir);
  }

  private boolean isTouchDue(Map<Path, Long> lastMillis, Path contentsDir) {
    long now = clock.currentTimeMillis();
    Long last = lastMillis.get(contentsDir);
    // The clock may have been set back since.
    return last == null || now < last || now - last >= TOUCH_INTERVAL.toMillis();
  }

  /** Whether a repo can use what it links to in the cache. */
  public enum LinkedEntry {
    /**
     * The repo links to an entry that is now leased, or to one in another cache, which is only
     * leased if possible, or doesn't link into a cache.
     */
    USABLE,
    /**
     * The repo links to an entry of the current cache in the layout of older Bazel versions. It
     * isn't kept from garbage collection, so the repo should be set up again. If that isn't
     * possible, see {@link #useLinkedEntryWithoutFetching}.
     */
    OLD_LAYOUT,
    /**
     * The repo links to an entry that garbage collection deleted or, in the current cache, that
     * can't be leased, so it must be set up again.
     */
    UNUSABLE,
  }

  /**
   * Adds the cache entry that {@code repoRoot} links to, if any, to the lease of the running
   * command. This keeps an entry that an earlier server linked and that this server reuses without
   * looking it up. With {@code --nofetch}, the entry can be in the cache of an earlier path.
   */
  public LinkedEntry useLinkedEntry(String repoName, Path repoRoot) throws InterruptedException {
    Path contentsDir;
    try {
      contentsDir = repoRoot.getParentDirectory().getRelative(repoRoot.readSymbolicLink());
    } catch (IOException e) {
      // Not a symlink, so not a cache entry.
      return LinkedEntry.USABLE;
    }
    boolean inCurrentCache = path != null && contentsDir.startsWith(path);
    if (inCurrentCache) {
      if (!contentsDir.startsWith(root)) {
        return LinkedEntry.OLD_LAYOUT;
      }
      if (contentsDir.relativeTo(root).segmentCount() != 2) {
        return LinkedEntry.UNUSABLE;
      }
    } else if (isOldLayoutContentsDir(contentsDir)) {
      return useOldLayoutEntry(repoName, contentsDir)
          ? LinkedEntry.USABLE
          : LinkedEntry.UNUSABLE;
    } else if (!isContentsDir(contentsDir)) {
      return LinkedEntry.USABLE;
    }
    var candidate = entryOf(contentsDir);
    synchronized (this) {
      try (var gcLock =
          FileSystemLock.get(entriesPathOf(contentsDir).getChild(LOCK_PATH), LockMode.SHARED)) {
        // Garbage collection deletes entries while it holds the lock exclusively, so an entry
        // that exists now stays until the lease ends. Its contents may be a symlink to shared
        // contents, which are kept while an entry links them.
        if (!isComplete(candidate)) {
          return LinkedEntry.UNUSABLE;
        }
        addToLease(candidate);
      } catch (IOException e) {
        boolean usable = false;
        if (!inCurrentCache) {
          // The other cache may be read-only, for example one of another user. With --nofetch, the
          // repo couldn't be set up again.
          try {
            usable = isComplete(candidate);
          } catch (IOException unreadable) {
            e.addSuppressed(unreadable);
          }
        }
        logger.atWarning().withCause(e).log(
            "Could not lease repo contents cache entry %s", contentsDir);
        if (!usable) {
          return LinkedEntry.UNUSABLE;
        }
      }
    }
    Path previous = entryOfRepo.put(repoName, contentsDir);
    if (notRefreshedEntryOfRepo.containsKey(repoName)) {
      // Left to refreshEntriesUsedBy.
    } else if (commandAnalyzes || contentsDir.equals(previous)) {
      touchAtMostHourly(candidate);
    } else {
      notRefreshedEntryOfRepo.put(repoName, candidate);
    }
    return LinkedEntry.USABLE;
  }

  /**
   * Like {@link #useLinkedEntry}, but for a repo that can't be set up again because fetching is
   * disabled, so that it also uses an entry in the layout of older Bazel versions.
   *
   * @return whether the repo can use what it links to
   */
  public boolean useLinkedEntryWithoutFetching(String repoName, Path repoRoot)
      throws InterruptedException {
    return switch (useLinkedEntry(repoName, repoRoot)) {
      case USABLE -> true;
      case UNUSABLE -> false;
      case OLD_LAYOUT -> {
        try {
          yield useOldLayoutEntry(
              repoName, repoRoot.getParentDirectory().getRelative(repoRoot.readSymbolicLink()));
        } catch (IOException e) {
          logger.atWarning().withCause(e).log("Could not read the link of repo %s", repoName);
          yield false;
        }
      }
    };
  }

  /**
   * Keeps an entry in the layout of older Bazel versions until the running command ends, and for
   * later commands of this server until {@link #forgetLink}.
   *
   * @return false if the entry is gone
   */
  private synchronized boolean useOldLayoutEntry(String repoName, Path contentsDir)
      throws InterruptedException {
    var candidate = entryOf(contentsDir);
    try {
      // Don't create a cache that was deleted.
      if (!contentsDir.exists()) {
        return false;
      }
      try {
        lockOldLayout(entriesPathOf(contentsDir));
      } catch (IOException e) {
        // For example, the cache is read-only. The repo can't be set up again, so use it anyway.
        logger.atWarning().withCause(e).log(
            "Could not lock the old layout for repo contents cache entry %s", contentsDir);
      }
      // Garbage collection may have deleted the entry before the lock was taken.
      if (!isComplete(candidate)) {
        return false;
      }
    } catch (IOException e) {
      logger.atWarning().withCause(e).log(
          "Could not read repo contents cache entry %s", contentsDir);
      return false;
    }
    oldLayoutEntryOfRepo.put(repoName, contentsDir);
    touchAtMostHourly(candidate);
    return true;
  }

  /**
   * Returns whether both the contents, which may be a symlink to shared contents, and the recorded
   * inputs file of an entry exist.
   */
  private static boolean isComplete(CandidateRepo candidate) throws IOException {
    return candidate.recordedInputsFile().exists() && candidate.contentsDir().isDirectory();
  }

  /**
   * Adds an entry to the lease in its cache, which this creates if it is the cache of an earlier
   * path. The caller must hold the cache-wide lock of that cache shared.
   */
  @GuardedBy("this")
  private void addToLease(CandidateRepo candidate) throws IOException {
    if (commandLeases == null) {
      return;
    }
    Path entriesPath = entriesPathOf(candidate.contentsDir());
    Lease lease = commandLeases.get(entriesPath);
    if (lease == null) {
      lease = createLease(entriesPath, new HashSet<>());
      commandLeases.put(entriesPath, lease);
    }
    if (!lease.entries().contains(candidate.id())) {
      appendLines(lease.entriesFile(), ImmutableList.of(candidate.id()));
      lease.entries().add(candidate.id());
    }
  }

  private static void appendLines(Path file, Collection<String> lines) throws IOException {
    // Start with a line break, so that a line that a failed append left incomplete never joins
    // the first line of this one. Readers skip empty and incomplete lines.
    var content = new StringBuilder("\n");
    for (String line : lines) {
      content.append(line).append('\n');
    }
    try (OutputStream out = file.getOutputStream(/* append= */ true)) {
      out.write(content.toString().getBytes(ISO_8859_1));
    }
  }

  /**
   * Links a freshly fetched repo to an existing entry with the same recorded inputs and deletes the
   * fetched contents. There is such an entry if another server fetched the repo at the same time
   * and finished first. If one finishes between this method and {@link #moveToCache}, both entries
   * stay until garbage collection deletes the duplicate.
   *
   * @return the existing entry, now leased by the running command, or null if there is none, in
   *     which case the fetched repo is unchanged. As for any other hit, the caller must pass the
   *     entry to {@link #recordHit}.
   */
  @Nullable
  public CandidateRepo useIdenticalEntry(
      Path fetchedRepoDir, Path fetchedRepoMarkerFile, String predeclaredInputHash)
      throws IOException, InterruptedException {
    byte[] recordedInputs = FileSystemUtils.readContent(fetchedRepoMarkerFile);
    for (CandidateRepo candidate : getCandidateRepos(predeclaredInputHash)) {
      // Until the entry is leased, garbage collection can delete it.
      if (!hasRecordedInputs(candidate, recordedInputs) || !useEntry(candidate)) {
        continue;
      }
      // Delete the marker file first: if a following operation fails, the repo is out-of-date.
      fetchedRepoMarkerFile.delete();
      fetchedRepoDir.deleteTree();
      FileSystemUtils.ensureSymbolicLink(fetchedRepoDir, candidate.contentsDir());
      return candidate;
    }
    return null;
  }

  private static boolean hasRecordedInputs(CandidateRepo candidate, byte[] recordedInputs) {
    try {
      return Arrays.equals(
          FileSystemUtils.readContent(candidate.recordedInputsFile()), recordedInputs);
    } catch (IOException e) {
      // Garbage collection deleted the entry.
      return false;
    }
  }

  /**
   * Moves a freshly fetched repo into the contents cache and adds it to the lease of the running
   * command.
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
      throws IOException, InterruptedException {
    Preconditions.checkState(root != null);

    Path entryDir = getEntryDir(predeclaredInputHash);
    String uniqueEntryName = UUID.randomUUID().toString();
    Path cacheRecordedInputsFile = entryDir.getChild(uniqueEntryName + RECORDED_INPUTS_SUFFIX);
    Path cacheRepoDir = entryDir.getChild(uniqueEntryName);
    var newEntry = new CandidateRepo(cacheRecordedInputsFile, cacheRepoDir);
    // Measure the repo before changing anything, since this can be interrupted. Without a limit on
    // the cache size or the free disk space, garbage collection doesn't need the size, and measures
    // the entry if a later command sets one.
    long size = -1;
    if (measureNewEntries) {
      try {
        size = treeSize(fetchedRepoDir);
      } catch (IOException e) {
        // Garbage collection measures it.
      }
    }

    // Lease the entry before its contents appear, so that garbage collection neither deletes the
    // entry directory nor collects the contents as left over before the recorded inputs file is in
    // place. Garbage collection deletes empty entry directories only while it holds the lock
    // exclusively.
    synchronized (this) {
      try (var gcLock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.SHARED)) {
        entryDir.createDirectoryAndParents();
        addToLease(newEntry);
      }
    }
    Path trashDir = ensureTrashDir();
    // Move the fetched marker file to a temp location, so that if following operations fail, both
    // the fetched repo and the cache locations are considered out-of-date.
    Path temporaryMarker = trashDir.getChild(UUID.randomUUID().toString());
    FileSystemUtils.moveFile(fetchedRepoMarkerFile, temporaryMarker);
    grownCaches.add(root);
    try {
      // Now perform the move, and afterwards, restore the marker file.
      try {
        fetchedRepoDir.renameTo(cacheRepoDir);
      } catch (IOException e) {
        cacheRepoDir.createDirectoryAndParents();
        FileSystemUtils.moveTreesBelow(fetchedRepoDir, cacheRepoDir);
      }
      if (readOnly) {
        // Before the marker file makes the entry visible to other servers.
        makeReadOnly(cacheRepoDir, fetchedRepoDir.getBaseName(), eventHandler);
      }
      if (size >= 0) {
        try {
          writeSideFile(sizeFile(newEntry), Long.toString(size), trashDir);
        } catch (IOException e) {
          // Garbage collection measures it.
          logger.atInfo().withCause(e).log("Could not write %s", sizeFile(newEntry));
        }
      }
      if (!commandAnalyzes) {
        Path queryOnlyFile = sideFile(cacheRepoDir, QUERY_ONLY_SUFFIX);
        try {
          // Before other servers can find the entry, so that this file is older than the first use
          // in a command that analyzes.
          FileSystemUtils.createEmptyFile(queryOnlyFile);
        } catch (IOException e) {
          // The entry is kept as if a command that analyzes had added it.
          logger.atInfo().withCause(e).log("Could not write %s", queryOnlyFile);
        }
      }
      temporaryMarker.renameTo(cacheRecordedInputsFile);
    } catch (IOException e) {
      // Don't keep contents without recorded inputs. If this fails too, garbage collection collects
      // them once the lease has ended.
      try {
        if (cacheRepoDir.exists(Symlinks.NOFOLLOW)) {
          moveToTrash(cacheRepoDir, trashDir);
        }
        deleteSideFiles(cacheRepoDir);
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
    // Set up a symlink at the original fetched repo dir path.
    fetchedRepoDir.deleteTree();
    FileSystemUtils.ensureSymbolicLink(fetchedRepoDir, cacheRepoDir);
    recordLink(repoName, newEntry);
    return newEntry;
  }

  /**
   * Removes every write permission from the directories and files of a new cache entry, so that
   * writes through the symlink to it fail instead of changing it for every workspace, and so that
   * garbage collection can share its contents with identical entries. If that fails, restores the
   * permissions it changed and reports a warning: the entry is still correct, just not protected.
   */
  private static void makeReadOnly(Path contentsDir, String repoName, EventHandler eventHandler) {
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

  /**
   * Sets all permissions of a path. {@link Path#chmod} sets only those of the owner on file systems
   * without native support, such as {@link com.google.devtools.build.lib.vfs.JavaIoFileSystem}.
   */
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

  /**
   * Creates a garbage collection {@link IdleTask} that deletes cached repos who are last accessed
   * more than {@code maxAge} ago, or more than {@link #QUERY_ONLY_MAX_AGE} ago if no command that
   * analyzes ever used them, as well as duplicated repos, with an idle delay of {@code idleDelay}.
   * Repos leased by running commands are kept.
   *
   * @param maxAge the maximum age of cached repos to keep in the cache. If zero, no repo will be
   *     garbage collected due to age.
   * @param maxSize the maximum size in bytes of the cache after garbage collection, which then
   *     deletes the least recently used repos. If zero, the size of the cache is not limited.
   */
  public IdleTask createGcIdleTask(Duration maxAge, long maxSize, Duration idleDelay) {
    Preconditions.checkState(path != null);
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
        try {
          Preconditions.checkState(path != null);
          runGc(maxAge, maxSize);
        } catch (IOException e) {
          throw new IdleTaskException(e);
        }
      }
    };
  }

  /**
   * Creates an {@link IdleTask} that deletes the least recently used repos until the cache is at
   * most {@code maxSize} bytes, if this server added a repo to it since it last did so.
   *
   * <p>It has no idle delay: servers that run one command after the other or are shut down soon
   * after a command are never idle for long enough to run {@link #createGcIdleTask}. After a
   * command that added nothing, it doesn't access the file system. {@link #createGcIdleTask}
   * handles what this can't know about, such as a limit that was lowered or entries that older
   * Bazel versions added.
   */
  public IdleTask createSizeLimitIdleTask(long maxSize) {
    Preconditions.checkState(path != null);
    return new IdleTask() {
      @Override
      public String displayName() {
        return "Repo contents cache size limit";
      }

      @Override
      public Duration delay() {
        return Duration.ZERO;
      }

      @Override
      public void run() throws InterruptedException, IdleTaskException {
        try {
          limitSizeIfGrown(maxSize);
        } catch (IOException e) {
          throw new IdleTaskException(e);
        }
      }
    };
  }

  /**
   * Creates an {@link IdleTask} that deletes the least recently used repos while the file system of
   * the cache has less than {@code minFreeSpace} bytes left. Repos leased by running commands,
   * or by programs that {@code bazel run} started, are kept, so the space may stay below that.
   *
   * <p>It has no idle delay: many busy servers can fill a disk within minutes without any of them
   * being idle for long. While enough space is free, it only reads the free space.
   */
  public IdleTask createFreeSpaceIdleTask(long minFreeSpace) {
    Preconditions.checkState(path != null);
    return new IdleTask() {
      @Override
      public String displayName() {
        return "Repo contents cache free disk space check";
      }

      @Override
      public Duration delay() {
        return Duration.ZERO;
      }

      @Override
      public void run() throws InterruptedException, IdleTaskException {
        try {
          freeSpace(minFreeSpace);
        } catch (IOException e) {
          throw new IdleTaskException(e);
        }
      }
    };
  }

  /**
   * Returns how many bytes this process can still write to the file system of an existing file.
   *
   * <p>This doesn't use {@link java.nio.file.Files#getFileStore}, which fails with "Mount point not
   * found" if the mount of the file isn't listed, as in some containers and chroots.
   *
   * @throws IOException if that is unknown, which must not look like a full disk
   */
  @VisibleForTesting
  static long usableSpaceOf(File file) throws IOException {
    long usable = file.getUsableSpace();
    // Both return 0 on failure.
    if (usable == 0 && file.getTotalSpace() == 0) {
      throw new IOException("Could not determine the free disk space of " + file);
    }
    return usable;
  }

  /**
   * Returns a warning for the user if the disk of the cache can't have {@code minFreeSpace} bytes
   * free, or null. Every command then deletes all entries that the check for free disk space may
   * delete, which looks as if the cache didn't work.
   *
   * <p>The check itself can't warn the user: it runs after the command has ended. So this reports
   * what the check after the previous command found, unless enough space has become free since.
   */
  @Nullable
  public String freeSpaceWarning(long minFreeSpace) {
    var warning = new SpaceWarning(path, minFreeSpace);
    if (warning.equals(lastSpaceWarning)) {
      return null;
    }
    // 0 if it is unknown, for example because the cache doesn't exist yet.
    long totalSpace = path.getPathFile().getTotalSpace();
    SpaceShortage shortage = spaceShortage;
    String problem;
    if (totalSpace > 0 && minFreeSpace > totalSpace) {
      problem =
          "its disk has only %s in total"
              .formatted(StringUtilities.bytesCountToDisplayString(totalSpace));
    } else if (shortage != null
        && shortage.path().equals(path)
        && shortage.minFreeSpace() == minFreeSpace
        && isKnownToLackSpace(minFreeSpace)) {
      problem =
          "%s were still missing after garbage collection deleted all it may delete"
              .formatted(StringUtilities.bytesCountToDisplayString(shortage.missing()));
    } else {
      return null;
    }
    lastSpaceWarning = warning;
    return """
    The disk of the repo contents cache [%s] can't have the %s free that \
    --repo_contents_cache_gc_min_free_space asks for: %s. Until it can, every command deletes all \
    entries of the cache that it may delete, and their repos are fetched again. Lower the limit \
    or delete other files.\
    """
        .formatted(path, StringUtilities.bytesCountToDisplayString(minFreeSpace), problem);
  }

  private boolean isKnownToLackSpace(long minFreeSpace) {
    try {
      return usableSpace.of(root) < minFreeSpace;
    } catch (IOException e) {
      // For example because the user has deleted the cache.
      return false;
    }
  }

  private void setMissingSpace(long minFreeSpace, long missing) {
    if (missing > 0) {
      spaceShortage = new SpaceShortage(path, minFreeSpace, missing);
    } else {
      spaceShortage = null;
      lastSpaceWarning = null;
    }
  }

  private void freeSpace(long minFreeSpace) throws InterruptedException, IOException {
    root.createDirectoryAndParents();
    if (usableSpace.of(root) >= minFreeSpace) {
      setMissingSpace(minFreeSpace, 0);
      return;
    }
    try (var freeSpaceLock =
        FileSystemLock.tryGet(root.getChild(FREE_SPACE_LOCK_PATH), LockMode.EXCLUSIVE)) {
      Path trashDir = ensureTrashDir();
      if (!isOwnDirectory(trashDir) || !isOwnDirectory(sharedContentsDir())) {
        return;
      }
      Instant stagedMarkerCutoff = fileSystemNow().minus(STAGED_MARKER_MAX_AGE);
      deleteTrash(trashDir, stagedMarkerCutoff);
      long usableAtStart = usableSpace.of(root);
      long missing = missingSpace(minFreeSpace, usableAtStart, usableAtStart, 0);
      if (missing == 0) {
        setMissingSpace(minFreeSpace, 0);
        return;
      }
      logger.atInfo().log(
          "Deleting %d bytes of least recently used repo contents cache entries, since less than %d"
              + " bytes are free",
          missing, minFreeSpace);
      long deleted = 0;
      var leases = new LeaseReader(root.getChild(LEASES_PATH));
      Instant countStart = linkCountStart();
      for (CachedContents contents : contentsByLastUse(LocalRepoContentsCache::lastUseNanos)) {
        if (contents.entries().stream()
            .anyMatch(entry -> unrecordedUses.contains(entry.candidate().contentsDir()))) {
          continue;
        }
        long size = collectIfUnused(contents, countStart, leases, trashDir);
        if (size == 0) {
          continue;
        }
        // A new command interrupts this, so free the space of these before the next ones.
        deleteTrash(trashDir, stagedMarkerCutoff);
        deleted += size;
        missing = missingSpace(minFreeSpace, usableAtStart, usableSpace.of(root), deleted);
        if (missing == 0) {
          setMissingSpace(minFreeSpace, 0);
          return;
        }
      }
      logger.atWarning().log(
          "No other repo contents cache entry can be deleted, but %d more bytes are missing to"
              + " have %d bytes free",
          missing, minFreeSpace);
      setMissingSpace(minFreeSpace, missing);
    } catch (LockAlreadyHeldException e) {
      // Another server is freeing space.
    } catch (UnreadableLeaseException e) {
      logger.atWarning().withCause(e).log(
          "Not deleting repo contents cache entries to free disk space, since a lease can't be"
              + " read");
    }
  }

  /**
   * Returns how many more bytes a check for free disk space has to delete.
   *
   * <p>The size of the entries it deleted counts as free even if the free space didn't grow by as
   * much, or a check could delete every entry on a file system that frees space late. But the space
   * may also be missing because other processes used it, and the two look the same. So this never
   * carries over to the next check, which starts from the space that is really free: what counted as
   * free by mistake is missing again then.
   *
   * @param usableAtStart the free space before the check deleted entries
   * @param usable the free space now
   * @param deleted the size of the entries the check deleted
   */
  @VisibleForTesting
  static long missingSpace(long minFreeSpace, long usableAtStart, long usable, long deleted) {
    return usable >= minFreeSpace ? 0 : Math.max(0, minFreeSpace - usableAtStart - deleted);
  }

  private void limitSizeIfGrown(long maxSize) throws InterruptedException, IOException {
    if (!grownCaches.contains(root)) {
      return;
    }
    root.createDirectoryAndParents();
    Path trashDir = ensureTrashDir();
    if (!isOwnDirectory(trashDir) || !isOwnDirectory(sharedContentsDir())) {
      return;
    }
    Instant stagedMarkerCutoff = fileSystemNow().minus(STAGED_MARKER_MAX_AGE);
    deleteTrash(trashDir, stagedMarkerCutoff);
    collectLeastRecentlyUsed(maxSize, new LeaseReader(root.getChild(LEASES_PATH)), trashDir);
    deleteTrash(trashDir, stagedMarkerCutoff);
    // Only now, so that a run that a new command interrupts is repeated after that command. No
    // command of this server adds entries while its idle tasks run.
    grownCaches.remove(root);
  }

  private void runGc(Duration maxAge, long maxSize) throws InterruptedException, IOException {
    root.createDirectoryAndParents();
    Instant now = fileSystemNow();
    Instant cutoff = maxAge.isZero() ? Instant.MIN : now.minus(maxAge);
    Instant queryOnlyCutoff = maxAge.isZero() ? Instant.MIN : now.minus(QUERY_ONLY_MAX_AGE);
    Instant stagedMarkerCutoff = now.minus(STAGED_MARKER_MAX_AGE);
    Path trashDir = ensureTrashDir();
    if (!isOwnDirectory(trashDir) || !isOwnDirectory(sharedContentsDir())) {
      return;
    }
    // Going through all entries can take minutes on a busy machine, and a new command interrupts it.
    // Delete what an interrupted run moved to the trash first, so that a server that is never idle
    // for long enough to finish still frees disk space.
    deleteTrash(trashDir, stagedMarkerCutoff);
    var leases = new LeaseReader(root.getChild(LEASES_PATH));
    Instant orphanCutoff = now.minus(ORPHAN_MIN_AGE);

    Iterator<Dirent> dirents = root.readdir(Symlinks.NOFOLLOW).iterator();
    String entryDirName = nextEntryDirName(dirents);
    boolean leasesUnreadable = false;
    entryDirs:
    while (entryDirName != null) {
      // Hold the lock only for as many predeclared inputs hashes as fit in gcLockHoldTime, so that
      // commands never wait long. Commands lease entries while the lock is released, so read the
      // leases each time it is taken.
      boolean yielded = false;
      synchronized (this) {
        try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.EXCLUSIVE)) {
          long start = clock.nanoTime();
          Set<String> leased;
          try {
            leased = leases.read();
          } catch (UnreadableLeaseException e) {
            // Any entry may be in use, so don't collect any in this run.
            logger.atWarning().withCause(e).log(
                "Not collecting repo contents cache entries, since a lease can't be read");
            leasesUnreadable = true;
            break entryDirs;
          }
          while (entryDirName != null) {
            if (Thread.interrupted()) {
              throw new InterruptedException();
            }
            Path entryDir = root.getChild(entryDirName);
            try {
              collect(entryDir, cutoff, queryOnlyCutoff, leased, trashDir);
              deleteOrphanedContents(entryDir, orphanCutoff, leased, trashDir);
              deleteIfUnused(entryDir, leases.leasedHashes());
            } catch (FileNotFoundException e) {
              // Another garbage collection deleted the empty entry directory.
            } catch (IOException e) {
              // For example, another user created it without read permission for others. That
              // doesn't change, so ending here would leave all entries after it, the limit on the
              // size and the sharing undone in every run.
              logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
                  "Could not collect repo contents cache entries in %s", entryDir);
            }
            if (clock.nanoTime() - start >= gcLockHoldTime.toNanos()) {
              yielded = true;
              break;
            }
            entryDirName = nextEntryDirName(dirents);
          }
        }
      }
      if (yielded) {
        entryDirName = nextEntryDirName(dirents);
      }
    }
    if (!leasesUnreadable) {
      deleteUnusedSharedContents(leases, trashDir);
      if (maxSize > 0) {
        collectLeastRecentlyUsed(maxSize, leases, trashDir);
      }
    }
    deleteTrash(trashDir, stagedMarkerCutoff);
    try {
      collectOldLayout(cutoff, orphanCutoff);
    } catch (IOException e) {
      // Nothing below depends on the old layout.
      logger.atInfo().withCause(e).log(
          "Could not collect the old layout of the repo contents cache %s", path);
    }
    if (readOnly && !leasesUnreadable) {
      // This reads entries of any size, and a new command interrupts it. So nothing else may wait
      // for it, although the limit on the size counts identical entries separately until then.
      shareIdenticalContents(leases, trashDir);
      deleteTrash(trashDir, stagedMarkerCutoff);
    }
  }

  /**
   * Returns the current time of the file system of the cache, which may differ from that of this
   * host, as the mtime of {@link #root} after touching it.
   */
  private Instant fileSystemNow() throws IOException {
    root.setLastModifiedTimeNanos(Path.NOW_SENTINEL_TIME);
    return Instant.ofEpochSecond(0, root.getLastModifiedTimeNanos());
  }

  /**
   * Returns the time to pass to {@link #deleteSharedContents} for a count of links that starts now.
   * It is read under the cache-wide lock, which a garbage collection holds exclusively to update
   * the mtime of shared contents and link them: either the count sees the link, or the mtime is at
   * least this time.
   */
  private Instant linkCountStart() throws InterruptedException, IOException {
    synchronized (this) {
      try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.SHARED)) {
        return fileSystemNow();
      }
    }
  }

  /** Returns the name of the next entry directory, or null if there is none. */
  @Nullable
  private static String nextEntryDirName(Iterator<Dirent> dirents) {
    while (dirents.hasNext()) {
      Dirent dirent = dirents.next();
      if (isEntryDir(dirent)) {
        return dirent.getName();
      }
    }
    return null;
  }

  /** Returns whether a child of {@link #root} is an entry directory. */
  private static boolean isEntryDir(Dirent dirent) {
    return dirent.getType() == Dirent.Type.DIRECTORY
        && (!dirent.getName().startsWith("_") || dirent.getName().startsWith(READ_ONLY_PREFIX));
  }

  /**
   * Moves the old and duplicate entries of one predeclared inputs hash to the trash, except those
   * in {@code leased} and those that can't be read or deleted. The caller must hold the cache-wide
   * lock exclusively.
   */
  private void collect(
      Path entryDir, Instant cutoff, Instant queryOnlyCutoff, Set<String> leased, Path trashDir)
      throws InterruptedException, IOException {
    HashFunction sha256 = DigestHashFunction.SHA256.getHashFunction();
    // Read each mtime once: other servers can touch entries meanwhile, and sorting by keys that
    // change can throw. This also runs for every entry of the cache with the lock held.
    record SortedRepo(CandidateRepo repo, long lastAnalyzedNanos, boolean queryOnly) {
      static SortedRepo of(CandidateRepo repo) {
        long lastAnalyzedNanos = LocalRepoContentsCache.lastAnalyzedNanos(repo);
        return new SortedRepo(repo, lastAnalyzedNanos, isQueryOnly(repo, lastAnalyzedNanos));
      }
    }
    // Sort the entries by the descending mtime of their recorded inputs files, so that
    // deduplication keeps around the most recent one. Those that only queries used come last, since
    // garbage collection would delete them earlier than an identical one that a build used.
    var candidates =
        entryDir.getDirectoryEntries().stream()
            .filter(file -> file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX))
            .map(CandidateRepo::fromRecordedInputsFile)
            .map(SortedRepo::of)
            .sorted(
                comparing(SortedRepo::queryOnly)
                    .thenComparing(comparingLong(SortedRepo::lastAnalyzedNanos).reversed()))
            .collect(toImmutableList());
    var seen = new HashSet<HashCode>();
    for (SortedRepo sorted : candidates) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      CandidateRepo candidate = sorted.repo();
      try {
        boolean isLeased = leased.contains(candidate.id());
        if (!isLeased
            && (isBefore(sorted.lastAnalyzedNanos(), cutoff)
                || (sorted.queryOnly() && !usedSince(candidate, queryOnlyCutoff))
                // Left by a garbage collection that died while it made the entry share its
                // contents.
                || !candidate.contentsDir().isDirectory())) {
          // Without recording its inputs as seen, so that no identical entry that is still in use
          // is deleted in favor of this one.
          deleteEntry(candidate, trashDir);
          continue;
        }
        // In addition to deleting old entries, also remove identical entries. These may be created
        // when multiple Bazel servers fetch the same repo at the same time. The servers that have
        // their referenced entry deleted will roll over to the next entry on the next build.
        boolean duplicate =
            !seen.add(
                sha256.hashBytes(FileSystemUtils.readContent(candidate.recordedInputsFile())));
        if (duplicate && !isLeased) {
          deleteEntry(candidate, trashDir);
        }
      } catch (FileNotFoundException e) {
        // Deleted by another garbage collection meanwhile.
      } catch (IOException e) {
        // For example, the directory belongs to another user, or a process has the file open on
        // Windows. The entry is still whole, since its recorded inputs are deleted first.
        logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
            "Could not collect the repo contents cache entry %s", candidate.contentsDir());
      }
    }
  }

  private static boolean isBefore(long epochNanos, Instant cutoff) {
    return Instant.ofEpochSecond(0, epochNanos).isBefore(cutoff);
  }

  /**
   * Deletes an entry, even if its contents stay behind. The caller must hold the cache-wide lock
   * exclusively.
   */
  private void deleteEntry(CandidateRepo candidate, Path trashDir) throws IOException {
    candidate.recordedInputsFile().delete();
    deleteSideFiles(candidate.contentsDir());
    try {
      moveToTrash(candidate.contentsDir(), trashDir);
    } catch (FileNotFoundException e) {
      // Already deleted.
    } catch (IOException e) {
      // Don't stop the garbage collection. The orphan pass collects the contents later.
      logMoveFailure(candidate.contentsDir(), e);
    }
  }

  /**
   * Deletes an entry, or keeps it as it is if its contents can't be moved to the trash. On Windows,
   * that is the case while a process has a file in it open. The caller must hold the cache-wide
   * lock exclusively.
   *
   * @return whether the entry was deleted
   */
  private boolean deleteEntryIfMovable(CandidateRepo candidate, Path trashDir) {
    // Move the contents first, and leave the recorded inputs in place until that has worked. They
    // can't wait in the trash: other servers delete it without a lock, and with it old files such
    // as these. If this server dies in between, the recorded inputs without contents are a miss,
    // and are collected once they are too old.
    try {
      moveToTrash(candidate.contentsDir(), trashDir);
    } catch (FileNotFoundException e) {
      // Already deleted.
    } catch (IOException e) {
      logMoveFailure(candidate.contentsDir(), e);
      return false;
    }
    try {
      candidate.recordedInputsFile().delete();
    } catch (IOException e) {
      // A later garbage collection deletes it.
      logger.atInfo().withCause(e).log("Could not delete %s", candidate.recordedInputsFile());
    }
    deleteSideFiles(candidate.contentsDir());
    return true;
  }

  /** Deletes the {@link #SIDE_FILE_SUFFIXES} files of an entry or shared contents. */
  private static void deleteSideFiles(Path contentsDir) {
    for (String suffix : SIDE_FILE_SUFFIXES) {
      Path file = sideFile(contentsDir, suffix);
      try {
        file.delete();
      } catch (IOException e) {
        // The orphan pass deletes it later.
        logger.atInfo().withCause(e).log("Could not delete %s", file);
      }
    }
  }

  /**
   * Moves the contents directories of one predeclared inputs hash that have no recorded inputs
   * file, aren't in {@code leased} and haven't changed since {@code cutoff} to the trash. Only
   * directories named like the UUIDs {@link #moveToCache} creates are considered. Their {@link
   * #SIDE_FILE_SUFFIXES} files go with them, and so do those of such entries that have neither
   * recorded inputs nor contents, so that they never keep the directory of a predeclared inputs
   * hash from being deleted. The caller must hold the cache-wide lock exclusively.
   *
   * <p>Contents that are a symlink to shared contents and the own contents of an entry that {@link
   * #linkSharedContents} set aside are deleted regardless of their age: garbage collection creates
   * them only while it holds the lock exclusively, and only for an entry with recorded inputs.
   */
  private void deleteOrphanedContents(
      Path entryDir, Instant cutoff, Set<String> leased, Path trashDir)
      throws InterruptedException, IOException {
    for (Dirent dirent : entryDir.readdir(Symlinks.NOFOLLOW)) {
      String name = dirent.getName();
      if (dirent.getType() == Dirent.Type.DIRECTORY
          && name.endsWith(UNSHARED_CONTENTS_SUFFIX)
          && isContentsDirName(
              name.substring(0, name.length() - UNSHARED_CONTENTS_SUFFIX.length()))) {
        // Left by a garbage collection that died while it linked the entry to shared contents.
        Path unshared = entryDir.getChild(name);
        try {
          moveToTrash(unshared, trashDir);
        } catch (IOException e) {
          logMoveFailure(unshared, e);
        }
        continue;
      }
      boolean sideFile =
          dirent.getType() == Dirent.Type.FILE
              && SIDE_FILE_SUFFIXES.stream().anyMatch(name::endsWith);
      if (sideFile) {
        name = name.substring(0, name.lastIndexOf('.'));
      } else if (dirent.getType() != Dirent.Type.DIRECTORY
          && dirent.getType() != Dirent.Type.SYMLINK) {
        continue;
      }
      if (!isContentsDirName(name)
          || leased.contains(entryDir.getBaseName() + "/" + name)
          || entryDir.getChild(name + RECORDED_INPUTS_SUFFIX).exists()) {
        continue;
      }
      Path contentsDir = entryDir.getChild(name);
      if (sideFile) {
        if (!contentsDir.exists(Symlinks.NOFOLLOW)) {
          deleteSideFiles(contentsDir);
        }
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try {
        FileStatus status = contentsDir.stat(Symlinks.NOFOLLOW);
        // Moving a directory updates its ctime, but not its mtime. A directory this server already
        // failed to move is known to be garbage, and its ctime may only be recent because
        // moveToTrash made it writable.
        long lastChangedNanos =
            Math.max(status.getLastModifiedTimeNanos(), status.getLastChangeTimeNanos());
        if (status.isSymbolicLink()
            || unmovableDirs.contains(contentsDir)
            || Instant.ofEpochSecond(0, lastChangedNanos).isBefore(cutoff)) {
          moveToTrash(contentsDir, trashDir);
          deleteSideFiles(contentsDir);
        }
      } catch (FileNotFoundException e) {
        // Already deleted.
      } catch (IOException e) {
        logMoveFailure(contentsDir, e);
      }
    }
  }

  /**
   * Deletes the directory of one predeclared inputs hash if it is empty and no entry in it is
   * leased. A command leases an entry while it holds the cache-wide lock shared, in the same
   * critical section in which it creates the directory, so the caller must hold that lock
   * exclusively.
   */
  private static void deleteIfUnused(Path entryDir, Set<String> leasedHashes) {
    if (leasedHashes.contains(entryDir.getBaseName())) {
      return;
    }
    try {
      if (entryDir.getDirectoryEntries().isEmpty()) {
        entryDir.delete();
      }
    } catch (IOException e) {
      logger.atInfo().withCause(e).log("Could not delete %s", entryDir);
    }
  }

  /** Returns whether a path has the form of the contents directory of an entry in any cache. */
  private static boolean isContentsDir(Path dir) {
    PathFragment path = dir.asFragment();
    int hash = path.segmentCount() - 2;
    return hash > 0
        && path.getSegment(hash - 1).equals(LAYOUT_DIR)
        && ENTRY_DIR_NAME.matcher(path.getSegment(hash)).matches()
        && isContentsDirName(path.getBaseName());
  }

  /**
   * Returns whether a path has the form of the contents directory of an entry in the layout of
   * older Bazel versions in any cache.
   */
  private static boolean isOldLayoutContentsDir(Path dir) {
    PathFragment path = dir.asFragment();
    int hash = path.segmentCount() - 2;
    return hash > 0
        && !path.getSegment(hash - 1).equals(LAYOUT_DIR)
        && OLD_LAYOUT_ENTRY_DIR_NAME.matcher(path.getSegment(hash)).matches()
        && isContentsDirName(path.getBaseName());
  }

  /** Returns whether {@code name} is a UUID in the form {@link #moveToCache} names entries. */
  private static boolean isContentsDirName(String name) {
    try {
      return UUID.fromString(name).toString().equals(name);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * Moves contents to the trash. Moving a directory to another parent directory updates its ".."
   * entry, which requires write permission on it on Unix, so make it writable first. Deleting the
   * trash handles read-only directories below it.
   */
  private void moveToTrash(Path contentsDir, Path trashDir) throws IOException {
    // The contents of an entry that links shared contents are a symlink, whose target must stay
    // read-only.
    if (contentsDir.isDirectory(Symlinks.NOFOLLOW) && !contentsDir.isWritable()) {
      contentsDir.setWritable(true);
    }
    // Use a UUID to avoid clashes.
    contentsDir.renameTo(trashDir.getChild(GC_TRASH_PREFIX + UUID.randomUUID()));
    unmovableDirs.remove(contentsDir);
  }

  private void logMoveFailure(Path contentsDir, IOException e) {
    if (unmovableDirs.add(contentsDir)) {
      logger.atWarning().withCause(e).log(
          "Could not move repo contents cache directory %s to the trash", contentsDir);
    } else {
      logger.atInfo().withCause(e).log(
          "Could not move repo contents cache directory %s to the trash again", contentsDir);
    }
  }

  /**
   * Like {@link Path#deleteTree}, but can be interrupted after each directory. A command waits until
   * the garbage collection it interrupted ends, and deleting a repo with many files can take long.
   * The next garbage collection deletes the rest.
   */
  private static void deleteTreeInterruptibly(Path tree) throws InterruptedException, IOException {
    // Don't list the target of a symlink.
    if (tree.isDirectory(Symlinks.NOFOLLOW)) {
      emptySubdirectories(tree);
    }
    tree.deleteTree();
  }

  /** Deletes what is in the directories below {@code dir}, but may leave empty ones. */
  private static void emptySubdirectories(Path dir) throws InterruptedException, IOException {
    Collection<Dirent> dirents;
    try {
      dirents = dir.readdir(Symlinks.NOFOLLOW);
    } catch (IOException e) {
      // The caller deletes the whole directory, which also makes it readable if necessary.
      return;
    }
    for (Dirent dirent : dirents) {
      if (dirent.getType() != Dirent.Type.DIRECTORY) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path subdirectory = dir.getChild(dirent.getName());
      emptySubdirectories(subdirectory);
      subdirectory.deleteTreesBelow();
    }
  }

  /**
   * Deletes the entries garbage collection moved to the trash, and the marker files that dead
   * servers staged there before {@code stagedMarkerCutoff}.
   */
  private static void deleteTrash(Path trashDir, Instant stagedMarkerCutoff)
      throws InterruptedException, IOException {
    for (Path trashEntry : trashDir.getDirectoryEntries()) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try {
        if (!trashEntry.getBaseName().startsWith(GC_TRASH_PREFIX)
            && !Instant.ofEpochSecond(0, trashEntry.getLastModifiedTimeNanos(Symlinks.NOFOLLOW))
                .isBefore(stagedMarkerCutoff)) {
          // A command may be moving a repo into the cache.
          continue;
        }
        deleteTreeInterruptibly(trashEntry);
      } catch (IOException e) {
        // Another garbage collection may be deleting it.
        logger.atInfo().withCause(e).log("Could not delete %s", trashEntry);
      }
    }
  }

  /**
   * Returns whether garbage collection may move files to and delete files from a directory of the
   * cache, or creates it as it doesn't exist. If it is a symlink, what is in it may be someone
   * else's, and moving entries there may not free any space in the cache.
   */
  private static boolean isOwnDirectory(Path dir) throws IOException {
    if (!dir.exists(Symlinks.NOFOLLOW) || dir.isDirectory(Symlinks.NOFOLLOW)) {
      return true;
    }
    logger.atWarning().atMostEvery(1, HOURS).log(
        "Not collecting repo contents cache entries, since %s isn't a directory", dir);
    return false;
  }

  /**
   * Deletes the entries of the layout older Bazel versions use, next to {@link #LAYOUT_DIR}, by
   * age, and their contents directories without recorded inputs. As they do, it holds the old
   * cache-wide lock exclusively, which their commands hold shared from start to end.
   *
   * <p>Skips what it can't read or delete, such as a directory of another user: it would fail there
   * each time, and the entries of the current layout would never be shared.
   *
   * @throws IOException if the old cache-wide lock or trash can't be used, which all of it needs
   */
  private void collectOldLayout(Instant cutoff, Instant orphanCutoff)
      throws InterruptedException, IOException {
    List<String> oldEntryDirs = new ArrayList<>();
    for (Dirent dirent : path.readdir(Symlinks.NOFOLLOW)) {
      if (dirent.getType() == Dirent.Type.DIRECTORY && !dirent.getName().equals(LAYOUT_DIR)) {
        oldEntryDirs.add(dirent.getName());
      }
    }
    if (oldEntryDirs.isEmpty()) {
      return;
    }
    Path oldLock = path.getChild(LOCK_PATH);
    Path oldTrash = path.getChild(TRASH_PATH);
    if (!isOwnDirectory(oldTrash)) {
      return;
    }
    for (String name : oldEntryDirs) {
      if (name.equals(TRASH_PATH)) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Path entryDir = path.getChild(name);
      try (var lock = FileSystemLock.tryGet(oldLock, LockMode.EXCLUSIVE)) {
        oldTrash.createDirectoryAndParents();
        try {
          if (!cutoff.equals(Instant.MIN)) {
            // The old layout has no query-only files.
            collect(entryDir, cutoff, /* queryOnlyCutoff= */ cutoff, ImmutableSet.of(), oldTrash);
          }
          // Only look for orphans in directories that the old layout creates. Any other directory,
          // such as one of a different layout sharing this root, is not ours to delete.
          if (ENTRY_DIR_NAME.matcher(name).matches()) {
            deleteOrphanedContents(entryDir, orphanCutoff, ImmutableSet.of(), oldTrash);
          }
        } catch (IOException e) {
          logger.atInfo().withCause(e).log("Could not collect repo contents in %s", entryDir);
        }
      } catch (LockAlreadyHeldException e) {
        // An older server is running a command, or a newer one that uses an old entry.
        return;
      }
    }
    if (!oldTrash.exists()) {
      return;
    }
    Collection<Path> trashEntries;
    try (var lock = FileSystemLock.tryGet(oldLock, LockMode.EXCLUSIVE)) {
      // Older servers stage marker files in the trash during a command, so only delete what is
      // there while none runs one.
      trashEntries = oldTrash.getDirectoryEntries();
    } catch (LockAlreadyHeldException e) {
      return;
    }
    for (Path trashEntry : trashEntries) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try {
        deleteTreeInterruptibly(trashEntry);
      } catch (IOException e) {
        logger.atInfo().withCause(e).log("Could not delete %s", trashEntry);
      }
    }
  }

  /**
   * Reads the entries of the live leases. A lease whose lock file isn't held belongs to a dead
   * server, or to a program that has exited, and is deleted.
   */
  private final class LeaseReader {
    private final Path leasesDir;
    private final Map<String, Long> sizes = new HashMap<>();
    private final Map<String, ImmutableSet<String>> entries = new HashMap<>();

    /**
     * The entries of each live lease that {@link #leased} was built from. Each set is cached until
     * its entries file changes, so comparing them by identity tells whether the union changed.
     */
    private List<ImmutableSet<String>> sources = ImmutableList.of();

    /** All leased entries, and the predeclared inputs hashes they belong to. */
    private ImmutableSet<String> leased = ImmutableSet.of();

    private ImmutableSet<String> leasedHashes = ImmutableSet.of();

    /** The entries of this server's lease, cached while it doesn't change. */
    @Nullable private String ownId;

    private ImmutableSet<String> ownEntries = ImmutableSet.of();

    LeaseReader(Path leasesDir) {
      this.leasesDir = leasesDir;
    }

    /**
     * Returns the entries of the live leases. Must be called with the cache-wide lock held
     * exclusively. Under that lock, commands can't add to their leases, so the result stays valid
     * until the lock is released.
     */
    Set<String> read() throws IOException, UnreadableLeaseException {
      var current = new ArrayList<ImmutableSet<String>>();
      var ownIds = new HashSet<String>();
      synchronized (LocalRepoContentsCache.this) {
        ownIds.addAll(handedOverLeases.keySet());
        current.addAll(handedOverLeases.values());
        Lease lease = commandLeases == null ? null : commandLeases.get(root);
        if (lease == null) {
          ownId = null;
          ownEntries = ImmutableSet.of();
        } else if (!lease.id().equals(ownId) || lease.entries().size() != ownEntries.size()) {
          // Entries are only ever added to a lease.
          ownId = lease.id();
          ownEntries = ImmutableSet.copyOf(lease.entries());
        }
      }
      if (ownId != null) {
        ownIds.add(ownId);
      }
      current.add(ownEntries);
      readLiveLeases(ownIds, current);
      if (!sameSets(current, sources)) {
        var union = ImmutableSet.<String>builder();
        current.forEach(union::addAll);
        leased = union.build();
        leasedHashes =
            leased.stream().map(id -> id.substring(0, id.indexOf('/'))).collect(toImmutableSet());
        sources = current;
      }
      return leased;
    }

    /** Returns the predeclared inputs hashes of the entries {@link #read} returned last. */
    Set<String> leasedHashes() {
      return leasedHashes;
    }

    private static boolean sameSets(List<ImmutableSet<String>> a, List<ImmutableSet<String>> b) {
      if (a.size() != b.size()) {
        return false;
      }
      for (int i = 0; i < a.size(); i++) {
        if (a.get(i) != b.get(i)) {
          return false;
        }
      }
      return true;
    }

    /** Adds the entries of each live lease that isn't in {@code ownIds} to {@code leased}. */
    private void readLiveLeases(Set<String> ownIds, List<ImmutableSet<String>> leased)
        throws IOException, UnreadableLeaseException {
      Collection<Path> files;
      try {
        files = leasesDir.getDirectoryEntries();
      } catch (FileNotFoundException e) {
        return;
      }
      var ids = new HashSet<String>();
      for (Path file : files) {
        String name = file.getBaseName();
        if (name.endsWith(LEASE_LOCK_SUFFIX)) {
          ids.add(name.substring(0, name.length() - LEASE_LOCK_SUFFIX.length()));
        }
      }
      for (Path file : files) {
        String name = file.getBaseName();
        // A command creates the lock file before the entries file, and deletes the entries file
        // first under the cache-wide lock shared. An entries file without a lock file is left
        // behind by a command that couldn't take that lock when it ended.
        if (name.endsWith(LEASE_ENTRIES_SUFFIX)
            && !ids.contains(name.substring(0, name.length() - LEASE_ENTRIES_SUFFIX.length()))) {
          try {
            file.delete();
          } catch (IOException e) {
            logger.atInfo().withCause(e).log("Could not delete the lease %s", file);
          }
        }
      }
      for (String id : ids) {
        Path lockFile = leasesDir.getChild(id + LEASE_LOCK_SUFFIX);
        if (ownIds.contains(id)) {
          // This process holds the lock. Trying to take it again fails, and on POSIX closing the
          // lock file afterwards would release the lock this process holds, so other servers
          // would take the lease for a dead one and collect its entries.
          continue;
        }
        Path entriesFile = leasesDir.getChild(id + LEASE_ENTRIES_SUFFIX);
        try (var lock = FileSystemLock.tryGet(lockFile, LockMode.EXCLUSIVE)) {
          // Nobody uses the lease any more.
        } catch (LockAlreadyHeldException e) {
          leased.add(readEntries(id, entriesFile));
          continue;
        } catch (IOException e) {
          // For example, the lock file belongs to another user and can't be opened for writing.
          // Whether the lease is in use is unknown, so keep its entries.
          logger.atInfo().withCause(e).log("Could not check the lease %s", lockFile);
          leased.add(readEntries(id, entriesFile));
          continue;
        }
        try {
          entriesFile.delete();
          lockFile.delete();
        } catch (IOException e) {
          logger.atInfo().withCause(e).log("Could not delete the lease %s", lockFile);
        }
      }
    }

    /** Reads an entries file, which only grows while its lease is live. */
    private ImmutableSet<String> readEntries(String id, Path entriesFile)
        throws UnreadableLeaseException {
      try {
        long size = entriesFile.getFileSize();
        if (!Long.valueOf(size).equals(sizes.get(id))) {
          String content = new String(FileSystemUtils.readContent(entriesFile), ISO_8859_1);
          // A failed append can leave an incomplete line.
          entries.put(id, content.lines().filter(LeaseReader::isEntryId).collect(toImmutableSet()));
          sizes.put(id, size);
        }
        return entries.get(id);
      } catch (FileNotFoundException e) {
        // The command is ending.
        return ImmutableSet.of();
      } catch (IOException e) {
        throw new UnreadableLeaseException(entriesFile, e);
      }
    }

    /** Returns whether a line of an entries file is a whole {@code <hash>/<UUID>}. */
    private static boolean isEntryId(String line) {
      int slash = line.indexOf('/');
      return slash >= 0
          && ENTRY_DIR_NAME.matcher(line.substring(0, slash)).matches()
          && isContentsDirName(line.substring(slash + 1));
    }
  }

  /**
   * Thrown when the entries of a lease that may be live can't be read, for example because another
   * user created it without read permission for others. Garbage collection then can't tell which
   * entries are in use, so the safe choice is to collect none while the lease exists. A lease whose
   * lock file can't be opened either is kept until its owner or an administrator deletes it.
   */
  private static final class UnreadableLeaseException extends Exception {
    UnreadableLeaseException(Path entriesFile, IOException cause) {
      super("Could not read the lease " + entriesFile, cause);
    }
  }

  private Path sharedContentsDir() {
    return root.getChild(SHARED_CONTENTS_DIR);
  }

  /** The symlink target of the contents directory of an entry that links shared contents. */
  private static PathFragment sharedContentsTarget(String name) {
    return PathFragment.create("..").getRelative(SHARED_CONTENTS_DIR).getRelative(name);
  }

  /**
   * Returns the name of the shared contents that a contents directory links, or null if it links
   * none or is gone.
   *
   * @throws IOException if that can't be told. Taking it for no link would delete shared contents
   *     that are in use.
   */
  @Nullable
  private static String sharedContentsName(Path contentsDir) throws IOException {
    PathFragment target;
    try {
      target = contentsDir.readSymbolicLink();
    } catch (NotASymlinkException | FileNotFoundException e) {
      return null;
    }
    return target.equals(sharedContentsTarget(target.getBaseName())) ? target.getBaseName() : null;
  }

  /**
   * An entry that owns its contents.
   *
   * @param key the {@link TreeMetadata#key} of the contents that were hashed
   */
  private record HashedEntry(CandidateRepo candidate, String key) {}

  /** Shared contents that entries are about to link, the first of which may have to create them. */
  private static final class SharedContents {
    final String name;

    /**
     * The {@link TreeMetadata#key} of the contents whose digest is {@link #name}. Null while this
     * garbage collection has neither hashed the shared contents nor moved those of an entry there.
     */
    @Nullable String key;

    SharedContents(String name, @Nullable String key) {
      this.name = name;
      this.key = key;
    }
  }

  /** An entry and the shared contents that are identical to its own. */
  private record Sharing(HashedEntry entry, SharedContents shared) {}

  /**
   * Makes the read-only entries whose contents are identical to those of other entries or to shared
   * contents share them. Only the entries whose contents have the size of others are hashed, and
   * their files are read only once while they are unchanged. The fetch that creates an entry
   * doesn't hash it, since it is the first of its kind more often than not.
   *
   * <p>A new command interrupts this, and hashing a large cache for the first time can take longer
   * than a server is ever idle. So the entries of one size are linked before those of the next are
   * hashed, starting with the largest, which free the most space, and hashing an entry goes on
   * where it was interrupted.
   */
  private void shareIdenticalContents(LeaseReader leases, Path trashDir)
      throws InterruptedException, IOException {
    var entriesBySize = new TreeMap<Long, List<CandidateRepo>>(Comparator.reverseOrder());
    for (Dirent dirent : root.readdir(Symlinks.NOFOLLOW)) {
      if (!isEntryDir(dirent)) {
        continue;
      }
      Collection<Path> files;
      try {
        files = root.getChild(dirent.getName()).getDirectoryEntries();
      } catch (FileNotFoundException e) {
        continue;
      } catch (IOException e) {
        logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
            "Not sharing the contents of repo contents cache entries that can't be read");
        continue;
      }
      for (Path file : files) {
        if (!file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)) {
          continue;
        }
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        var candidate = CandidateRepo.fromRecordedInputsFile(file);
        try {
          // Writable contents can't be shared, so they aren't measured.
          if (candidate.contentsDir().isDirectory(Symlinks.NOFOLLOW)
              && isReadOnly(candidate.contentsDir())) {
            entriesBySize
                .computeIfAbsent(getSize(candidate, trashDir), size -> new ArrayList<>())
                .add(candidate);
          }
        } catch (IOException e) {
          // Deleted by another garbage collection meanwhile, or not readable.
        }
      }
    }
    var sharedSizes = new HashSet<Long>();
    if (!entriesBySize.isEmpty() && sharedContentsDir().isDirectory(Symlinks.NOFOLLOW)) {
      for (Dirent dirent : sharedContentsDir().readdir(Symlinks.NOFOLLOW)) {
        if (dirent.getType() == Dirent.Type.DIRECTORY) {
          try {
            sharedSizes.add(getSharedSize(dirent.getName(), trashDir));
          } catch (IOException e) {
            // Deleted by another garbage collection meanwhile.
          }
        }
      }
    }
    for (var sameSize : entriesBySize.entrySet()) {
      if (sameSize.getValue().size() < 2 && !sharedSizes.contains(sameSize.getKey())) {
        continue;
      }
      forEachUnderGcLock(
          sharingsAmong(sameSize.getValue(), trashDir),
          leases,
          (sharing, leased) -> {
            // A running command or a program started by one may read the contents, which would move
            // away.
            CandidateRepo candidate = sharing.entry().candidate();
            if (!leased.contains(candidate.id())) {
              linkSharedContents(sharing.entry(), sharing.shared(), trashDir);
            }
          });
    }
  }

  /**
   * Hashes the contents of entries and returns those whose contents are identical to those of
   * another one of them or to shared contents.
   */
  private List<Sharing> sharingsAmong(List<CandidateRepo> candidates, Path trashDir)
      throws InterruptedException, IOException {
    var entriesByDigest = new HashMap<String, List<HashedEntry>>();
    for (CandidateRepo candidate : candidates) {
      try {
        HashedContents hashed =
            hashContents(candidate.contentsDir(), candidate.recordedInputsFile(), trashDir);
        if (hashed != null) {
          entriesByDigest
              .computeIfAbsent(hashed.digest(), digest -> new ArrayList<>())
              .add(new HashedEntry(candidate, hashed.key()));
        }
      } catch (IOException e) {
        logger.atInfo().withCause(e).log(
            "Could not hash the repo contents cache entry %s; it keeps its own contents",
            candidate.contentsDir());
      }
    }
    var sharings = new ArrayList<Sharing>();
    for (var identical : entriesByDigest.entrySet()) {
      String name = identical.getKey();
      String key = null;
      if (sharedContentsDir().getChild(name).isDirectory(Symlinks.NOFOLLOW)) {
        key = keyIfUnchanged(name, trashDir);
        if (key == null) {
          continue;
        }
      } else if (identical.getValue().size() < 2) {
        continue;
      }
      var shared = new SharedContents(name, key);
      for (HashedEntry entry : identical.getValue()) {
        sharings.add(new Sharing(entry, shared));
      }
    }
    return sharings;
  }

  /**
   * Returns the {@link TreeMetadata#key} of shared contents, or null if they aren't read-only or no
   * longer what they are named after, because a user or a process running as root wrote to them.
   * Entries that link them already keep them, but no others may get the change.
   */
  @Nullable
  private String keyIfUnchanged(String name, Path trashDir) throws InterruptedException {
    Path shared = sharedContentsDir().getChild(name);
    try {
      HashedContents hashed = hashContents(shared, shared, trashDir);
      if (hashed != null && hashed.digest().equals(name)) {
        return hashed.key();
      }
      logger.atWarning().atMostEvery(1, HOURS).log(
          "Not sharing the changed repo contents %s with more entries", shared);
    } catch (IOException e) {
      logger.atInfo().withCause(e).log("Could not hash the shared repo contents %s", shared);
    }
    return null;
  }

  /** A step of garbage collection that the cache-wide lock must be held exclusively for. */
  @FunctionalInterface
  private interface LockedStep<T> {
    void run(T item, Set<String> leased) throws InterruptedException, IOException;
  }

  /**
   * Runs {@code step} for each of {@code items} while holding the cache-wide lock exclusively. As
   * in {@link #runGc}, the lock is released after as many items as fit in {@link #gcLockHoldTime}.
   */
  private <T> void forEachUnderGcLock(List<T> items, LeaseReader leases, LockedStep<T> step)
      throws InterruptedException, IOException {
    int next = 0;
    while (next < items.size()) {
      synchronized (this) {
        try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.EXCLUSIVE)) {
          long start = clock.nanoTime();
          Set<String> leased;
          try {
            leased = leases.read();
          } catch (UnreadableLeaseException e) {
            logger.atWarning().withCause(e).log(
                "Not changing shared repo contents, since a lease can't be read");
            return;
          }
          do {
            if (Thread.interrupted()) {
              throw new InterruptedException();
            }
            step.run(items.get(next++), leased);
          } while (next < items.size() && clock.nanoTime() - start < gcLockHoldTime.toNanos());
        }
      }
    }
  }

  /**
   * Replaces the contents directory of an entry with a symlink to the shared contents, after moving
   * the directory there if they aren't there yet, or else aside and then to the trash. If that
   * fails, as when the shared contents belong to another user, the entry keeps its own contents. A
   * server that dies in between leaves an entry without contents, which lookups skip and {@link
   * #collect} deletes; or its own contents set aside, which {@link #deleteOrphanedContents}
   * deletes; or shared contents that no entry links, which {@link #deleteUnusedSharedContents}
   * deletes.
   *
   * <p>Does nothing if the entry or the shared contents changed since they were hashed. That can be
   * long ago, since all entries of one size are hashed before the first of them is linked. The
   * metadata is compared with that in memory rather than with the digest file, which can't be
   * written while the disk is full, when sharing is needed most. A write after this comparison goes
   * unnoticed.
   *
   * <p>The whole tree is compared under the lock, for longer than {@link #gcLockHoldTime} if the
   * entry has many files. Reading it before and only its directories under the lock would miss a
   * write to a file in between, which changes the metadata of no directory.
   *
   * <p>The caller must hold the cache-wide lock exclusively. Then no other server links or deletes
   * shared contents, or leases this entry, meanwhile.
   */
  private void linkSharedContents(HashedEntry entry, SharedContents sharedContents, Path trashDir)
      throws InterruptedException {
    CandidateRepo candidate = entry.candidate();
    Path contentsDir = candidate.contentsDir();
    Path shared = sharedContentsDir().getChild(sharedContents.name);
    boolean create;
    Path ownContents;
    try {
      // Another garbage collection may have deleted the entry or shared its contents since it was
      // hashed.
      if (!candidate.recordedInputsFile().exists() || !contentsDir.isDirectory(Symlinks.NOFOLLOW)) {
        return;
      }
      if (!hasKey(contentsDir, entry.key())) {
        return;
      }
      sharedContentsDir().createDirectoryAndParents();
      create = !shared.exists(Symlinks.NOFOLLOW);
      // If another server moved contents there since this one looked, the next garbage collection
      // hashes and links them. They are writable if that server died meanwhile.
      if (!create && (sharedContents.key == null || !hasKey(shared, sharedContents.key))) {
        return;
      }
      ownContents = create ? shared : sideFile(contentsDir, UNSHARED_CONTENTS_SUFFIX);
      moveReadOnlyDirectory(contentsDir, ownContents);
      if (create) {
        sharedContents.key = entry.key();
      }
    } catch (IOException e) {
      logger.atWarning().withCause(e).log(
          "Could not share the contents of the repo contents cache entry %s; it keeps its own",
          contentsDir);
      return;
    }
    try {
      // Tells a garbage collection that counted the links to the shared contents before this one
      // that they are used; see deleteSharedContents.
      shared.setLastModifiedTimeNanos(Path.NOW_SENTINEL_TIME);
      contentsDir.createSymbolicLink(sharedContentsTarget(sharedContents.name));
    } catch (IOException e) {
      try {
        if (contentsDir.isSymbolicLink()) {
          contentsDir.delete();
        }
        moveReadOnlyDirectory(ownContents, contentsDir);
      } catch (IOException restoreFailure) {
        // Lookups skip the entry, and the next garbage collection deletes it.
        e.addSuppressed(restoreFailure);
      }
      logger.atWarning().withCause(e).log(
          "Could not share the contents of the repo contents cache entry %s; it keeps its own",
          contentsDir);
      return;
    }
    try {
      if (create) {
        // The size of the contents now counts once, as that of the shared contents.
        for (String suffix : ImmutableList.of(SIZE_SUFFIX, CONTENTS_DIGEST_SUFFIX)) {
          Path file = sideFile(contentsDir, suffix);
          if (file.exists()) {
            file.renameTo(sideFile(shared, suffix));
          }
        }
      } else {
        sizeFile(candidate).delete();
        sideFile(contentsDir, CONTENTS_DIGEST_SUFFIX).delete();
        moveToTrash(ownContents, trashDir);
      }
    } catch (IOException e) {
      // The orphan pass deletes what is left.
      logger.atInfo().withCause(e).log("Could not clean up after sharing %s", contentsDir);
    }
  }

  /**
   * Renames a read-only directory, which on Unix needs write permission on it to update its ".."
   * entry, and makes it read-only again. If either fails, moves it back.
   */
  private static void moveReadOnlyDirectory(Path dir, Path target) throws IOException {
    dir.setWritable(true);
    boolean moved = false;
    try {
      dir.renameTo(target);
      moved = true;
      target.setWritable(false);
    } catch (IOException e) {
      try {
        if (moved) {
          target.renameTo(dir);
        }
        dir.setWritable(false);
      } catch (IOException restoreFailure) {
        e.addSuppressed(restoreFailure);
      }
      throw e;
    }
  }

  /**
   * Moves the shared contents that no entry links to the trash, with their {@link
   * #SIDE_FILE_SUFFIXES} files, and those files of shared contents that are gone. The links are
   * counted without the cache-wide lock, so shared contents that a garbage collection linked since
   * the count started are kept: linking updates their mtime. If an entry can't be read, all shared
   * contents are kept, since that one may link any of them.
   */
  private void deleteUnusedSharedContents(LeaseReader leases, Path trashDir)
      throws InterruptedException, IOException {
    Collection<Dirent> dirents;
    Instant countStart;
    Map<String, Integer> links;
    try {
      if (!sharedContentsDir().isDirectory(Symlinks.NOFOLLOW)) {
        return;
      }
      dirents = sharedContentsDir().readdir(Symlinks.NOFOLLOW);
      if (dirents.isEmpty()) {
        return;
      }
      countStart = linkCountStart();
      links = countSharedContentsLinks();
    } catch (IOException e) {
      logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
          "Not deleting unused shared repo contents, since their links can't be counted");
      return;
    }
    var unused = new LinkedHashSet<String>();
    for (Dirent dirent : dirents) {
      String name = dirent.getName();
      if (dirent.getType() == Dirent.Type.FILE
          && SIDE_FILE_SUFFIXES.stream().anyMatch(name::endsWith)) {
        name = name.substring(0, name.lastIndexOf('.'));
      } else if (dirent.getType() != Dirent.Type.DIRECTORY) {
        continue;
      }
      if (!links.containsKey(name)) {
        unused.add(name);
      }
    }
    forEachUnderGcLock(
        ImmutableList.copyOf(unused),
        leases,
        (name, leased) -> deleteSharedContents(name, countStart, trashDir));
  }

  /**
   * Counts the entries that link each shared contents, including those without recorded inputs.
   *
   * @throws IOException if one can't be read, so that no link is missed
   */
  private Map<String, Integer> countSharedContentsLinks() throws InterruptedException, IOException {
    var links = new HashMap<String, Integer>();
    for (Dirent dirent : root.readdir(Symlinks.NOFOLLOW)) {
      if (!isEntryDir(dirent)) {
        continue;
      }
      Path entryDir = root.getChild(dirent.getName());
      Collection<Dirent> entries;
      try {
        entries = entryDir.readdir(Symlinks.NOFOLLOW);
      } catch (FileNotFoundException e) {
        continue;
      }
      for (Dirent entry : entries) {
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        // The type is unknown if the directory can be listed, but its entries can't be accessed.
        if (entry.getType() == Dirent.Type.SYMLINK || entry.getType() == Dirent.Type.UNKNOWN) {
          String shared = sharedContentsName(entryDir.getChild(entry.getName()));
          if (shared != null) {
            links.merge(shared, 1, Integer::sum);
          }
        }
      }
    }
    return links;
  }

  /**
   * Moves shared contents to the trash and deletes their {@link #SIDE_FILE_SUFFIXES} files, unless
   * a garbage collection linked them after {@code countStart}, when the caller started to count
   * their links and found none, or they can't be moved. The caller must hold the cache-wide lock
   * exclusively.
   *
   * @return whether the shared contents are gone
   */
  private boolean deleteSharedContents(String name, Instant countStart, Path trashDir) {
    Path shared = sharedContentsDir().getChild(name);
    try {
      if (isLinkedSince(name, countStart)) {
        return false;
      }
      if (shared.exists(Symlinks.NOFOLLOW)) {
        moveToTrash(shared, trashDir);
      }
      deleteSideFiles(shared);
      return true;
    } catch (IOException e) {
      // Don't stop the garbage collection. The next one tries again.
      logMoveFailure(shared, e);
      return false;
    }
  }

  /** Returns whether a garbage collection linked shared contents at or after {@code countStart}. */
  private boolean isLinkedSince(String name, Instant countStart) throws IOException {
    FileStatus status = sharedContentsDir().getChild(name).statIfFound(Symlinks.NOFOLLOW);
    return status != null
        && !Instant.ofEpochSecond(0, status.getLastModifiedTimeNanos()).isBefore(countStart);
  }

  /**
   * The digest of the contents of an entry or of shared contents, and the {@link TreeMetadata#key}
   * that they had before their files were read.
   */
  private record HashedContents(String digest, String key) {}

  /**
   * Returns the digest of the read-only contents of an entry or of shared contents, which are named
   * after it: of the names, types, permissions other than write permissions, file contents and
   * symlink targets below and including {@code contentsDir}. Returns null if a write to the tree
   * could change it, through a write permission of anyone, which {@link #makeReadOnly} removes, or
   * a file with other links, as from {@code --experimental_repository_cache_hardlinks}, or if it
   * holds anything but directories, files and symlinks, such as a named pipe. All of that is
   * checked before any file is read.
   *
   * <p>The files are read as one sequence of chunks of {@link #hashChunkSize} bytes. The digest
   * after each chunk is that of the previous digest and the chunk, starting with the digest of
   * everything but the file contents. It is remembered in a file next to the contents while {@code
   * mustExist} exists, so this goes on after the last chunk that an interrupted garbage collection
   * finished, and reads nothing if that was the last one.
   *
   * <p>It starts again if the digest of everything but the file contents changed, or the ctime of a
   * file or directory below {@code contentsDir}. Any change to one of them sets its ctime to the
   * current time, and no process can set it back. Moving {@code contentsDir} to the shared contents
   * and linking them changes neither.
   *
   * <p>Extended attributes and ACLs are not part of the digest.
   */
  @Nullable
  private HashedContents hashContents(Path contentsDir, Path mustExist, Path trashDir)
      throws InterruptedException, IOException {
    TreeMetadata tree = readTreeMetadata(contentsDir);
    if (tree == null) {
      return null;
    }
    Path digestFile = sideFile(contentsDir, CONTENTS_DIGEST_SUFFIX);
    DigestSoFar soFar = readDigestSoFar(digestFile, tree);
    HashCode digest = soFar.digest();
    long hashed = soFar.hashed();

    long chunkEnd = Math.min(hashed + hashChunkSize, tree.size());
    Hasher hasher = CONTENTS_HASH.newHasher().putBytes(digest.asBytes());
    byte[] buffer = new byte[1 << 16];
    long fileEnd = 0;
    for (DigestedFile file : tree.files()) {
      long fileStart = fileEnd;
      fileEnd += file.size();
      if (fileEnd <= hashed) {
        continue;
      }
      try (InputStream in = file.path().getInputStream()) {
        in.skipNBytes(hashed - fileStart);
        while (hashed < fileEnd) {
          if (Thread.interrupted()) {
            throw new InterruptedException();
          }
          int read =
              in.read(
                  buffer,
                  0,
                  (int) Math.min(buffer.length, Math.min(fileEnd, chunkEnd) - hashed));
          if (read == -1) {
            throw new IOException(file.path() + " became shorter while it was read");
          }
          hasher.putBytes(buffer, 0, read);
          hashed += read;
          if (hashed == chunkEnd) {
            digest = hasher.hash();
            writeSideFileIfExists(
                mustExist, digestFile, tree.key() + "\n" + hashed + "\n" + digest, trashDir);
            chunkEnd = Math.min(hashed + hashChunkSize, tree.size());
            hasher = CONTENTS_HASH.newHasher().putBytes(digest.asBytes());
          }
        }
      }
    }
    return new HashedContents(digest.toString(), tree.key());
  }

  /** The digest of the metadata of a tree and the first {@code hashed} bytes of its files. */
  private record DigestSoFar(HashCode digest, long hashed) {}

  /** Reads how far {@link #hashContents} got with a tree since it last changed. */
  private static DigestSoFar readDigestSoFar(Path digestFile, TreeMetadata tree)
      throws IOException {
    try {
      List<String> lines =
          new String(FileSystemUtils.readContent(digestFile), ISO_8859_1).lines().toList();
      if (lines.size() == 3
          && lines.get(0).equals(tree.key())
          && lines.get(2).length() == CONTENTS_HASH.bits() / 4) {
        return new DigestSoFar(HashCode.fromString(lines.get(2)), Long.parseLong(lines.get(1)));
      }
    } catch (FileNotFoundException | IllegalArgumentException e) {
      // Not hashed yet, or the machine crashed before the file was on disk.
    }
    return new DigestSoFar(tree.digest(), /* hashed= */ 0);
  }

  /**
   * The metadata of a tree that can be shared.
   *
   * @param digest that of everything but the contents of the files
   * @param key differs after any change to the tree, but not after moving it
   * @param files the files whose contents follow in the digest, in that order
   * @param size the total size of {@code files}
   */
  private record TreeMetadata(HashCode digest, String key, List<DigestedFile> files, long size) {}

  /**
   * Reads the metadata of a tree, but no file contents. Returns null if the tree can't be shared;
   * see {@link #hashContents}.
   */
  @Nullable
  private static TreeMetadata readTreeMetadata(Path contentsDir)
      throws InterruptedException, IOException {
    var tree = new DigestedTree(contentsDir);
    if (!addTreeToDigest(contentsDir, tree)) {
      return null;
    }
    HashCode metadata = tree.metadata.hash();
    String key = metadata + " " + tree.changeTimes.hash();
    return new TreeMetadata(metadata, key, tree.files, tree.size);
  }

  /** Returns whether a tree can be shared and still has the {@link TreeMetadata#key} it had. */
  private static boolean hasKey(Path contentsDir, String key)
      throws InterruptedException, IOException {
    TreeMetadata tree = readTreeMetadata(contentsDir);
    return tree != null && tree.key().equals(key);
  }

  /** A file and its size when its metadata was added to the digest. */
  private record DigestedFile(Path path, long size) {}

  /** What {@link #addTreeToDigest} found below a tree so far. */
  private static final class DigestedTree {
    final Path root;

    /** Hashes everything but the contents of {@link #files}. */
    final Hasher metadata = CONTENTS_HASH.newHasher();

    /**
     * Hashes the ctimes of all files and directories below {@link #root}, whose own ctime changes
     * when it is moved. The newest one isn't enough: a change that sets an older one goes unnoticed
     * then, as after the clock was set back, or if a directory replaces another.
     */
    final Hasher changeTimes = CONTENTS_HASH.newHasher();

    /** The files whose contents follow in the digest, in that order. */
    final List<DigestedFile> files = new ArrayList<>();

    /** The total size of {@link #files}. */
    long size = 0;

    DigestedTree(Path root) {
      this.root = root;
    }
  }

  /**
   * Adds the names, types, permissions, file sizes and symlink targets below and including {@code
   * dir} to the digest, and the files whose contents follow to {@link DigestedTree#files}.
   *
   * @return false if the tree can't be shared; see {@link #hashContents}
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
    if (!dir.equals(tree.root)) {
      tree.changeTimes.putLong(changeNanos(dirAttributes));
    }
    var metadata = ByteStreams.newDataOutput();
    metadata.writeShort(dirMode & 07555);
    var dirents = new ArrayList<>(dir.readdir(Symlinks.NOFOLLOW));
    dirents.sort(null);
    metadata.writeInt(dirents.size());
    var subdirs = new ArrayList<Path>();
    for (Dirent dirent : dirents) {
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
          tree.changeTimes.putLong(changeNanos(attributes));
          long size = (long) attributes.get("size");
          metadata.writeByte('f');
          metadata.writeShort(mode & 07555);
          metadata.writeLong(size);
          tree.files.add(new DigestedFile(child, size));
          tree.size += size;
        }
        case SYMLINK -> {
          metadata.writeByte('l');
          // Not normalized: "a/../b" and "b" differ if "a" is itself a symlink.
          writeString(metadata, child.readSymbolicLinkRaw());
        }
        case UNKNOWN -> {
          return false;
        }
      }
    }
    tree.metadata.putBytes(metadata.toByteArray());
    for (Path subdir : subdirs) {
      if (!addTreeToDigest(subdir, tree)) {
        return false;
      }
    }
    return true;
  }

  /** Returns whether nobody has write permission on a path itself. */
  private static boolean isReadOnly(Path path) throws IOException {
    return ((int) unixAttributes(path).get("mode") & 0222) == 0;
  }

  private static Map<String, Object> unixAttributes(Path path) throws IOException {
    return Files.readAttributes(
        path.getFileSystem().getNioPath(path.asFragment()),
        "unix:mode,nlink,size,ctime",
        LinkOption.NOFOLLOW_LINKS);
  }

  private static long changeNanos(Map<String, Object> unixAttributes) {
    return ((FileTime) unixAttributes.get("ctime")).to(TimeUnit.NANOSECONDS);
  }

  /** Writes a string of Bazel's internal encoding, whose chars are the bytes of a name on disk. */
  private static void writeString(ByteArrayDataOutput out, String string) {
    out.writeInt(string.length());
    out.write(string.getBytes(ISO_8859_1));
  }

  /** Returns when a command that analyzes last used an entry. */
  private static long lastAnalyzedNanos(CandidateRepo candidate) {
    return getLastModifiedTimeOrZero(candidate.recordedInputsFile());
  }

  /** Returns when any command last used an entry. */
  private static long lastUseNanos(CandidateRepo candidate) {
    return Math.max(
        lastAnalyzedNanos(candidate),
        getSideFileTimeOrZero(candidate.contentsDir(), LOADED_SUFFIX));
  }

  /**
   * Returns whether any command used an entry since {@code cutoff}, or this server uses it but
   * couldn't record that.
   */
  private boolean usedSince(CandidateRepo candidate, Instant cutoff) {
    return unrecordedUses.contains(candidate.contentsDir())
        || !isBefore(lastUseNanos(candidate), cutoff);
  }

  /**
   * Returns whether a command that doesn't analyze added an entry and no command that analyzes has
   * used it since, given its {@link #lastAnalyzedNanos}. This compares two mtimes instead of having
   * the first command that analyzes delete the file, which could fail and leave an entry that
   * builds use looking like this one.
   *
   * <p>If a query of one user added the entry and builds of another use it, those can't update the
   * mtimes and it is still a query-only one. Garbage collection then deletes it once {@link
   * #QUERY_ONLY_MAX_AGE} has passed and no command leases it, and the next build fetches the repo
   * again.
   */
  private static boolean isQueryOnly(CandidateRepo candidate, long lastAnalyzedNanos) {
    return lastAnalyzedNanos
        <= getSideFileTimeOrZero(candidate.contentsDir(), QUERY_ONLY_SUFFIX);
  }

  /** An entry and when it was last used. */
  private record UsedEntry(CandidateRepo candidate, long lastUseNanos) {}

  /**
   * What garbage collection deletes at once to free space: the only entry with its own contents, or
   * all entries that link the same shared contents. Deleting just some of those would free nothing.
   *
   * @param sharedContents the name of the shared contents, or null if the entry has its own
   */
  private record CachedContents(List<UsedEntry> entries, @Nullable String sharedContents) {
    /** Returns when any of the entries was last used. */
    long lastUseNanos() {
      return entries.stream().mapToLong(UsedEntry::lastUseNanos).max().getAsLong();
    }

    /** Returns whether any of the entries still exists. */
    boolean anyEntryExists() throws IOException {
      for (UsedEntry entry : entries) {
        if (entry.candidate().recordedInputsFile().exists()) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * Returns the contents of all entries, least recently used first according to {@code lastUse}.
   * Call {@link #linkCountStart} before this to delete shared contents afterwards. They are left
   * out if an entry can't be read, since that one may link any of them.
   */
  private List<CachedContents> contentsByLastUse(ToLongFunction<CandidateRepo> lastUse)
      throws InterruptedException, IOException {
    var contents = new ArrayList<CachedContents>();
    var entriesBySharedContents = new HashMap<String, List<UsedEntry>>();
    boolean allReadable = true;
    for (Dirent dirent : root.readdir(Symlinks.NOFOLLOW)) {
      if (!isEntryDir(dirent)) {
        continue;
      }
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      Collection<Path> files;
      try {
        files = root.getChild(dirent.getName()).getDirectoryEntries();
      } catch (FileNotFoundException e) {
        continue;
      } catch (IOException e) {
        // For example, another user created it without read permission for others.
        logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
            "Skipping repo contents cache entries that can't be read");
        allReadable = false;
        continue;
      }
      for (Path file : files) {
        if (!file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)) {
          continue;
        }
        var candidate = CandidateRepo.fromRecordedInputsFile(file);
        String shared;
        try {
          shared = sharedContentsName(candidate.contentsDir());
        } catch (IOException e) {
          // For example, another user created the directory without search permission for others.
          logger.atWarning().atMostEvery(1, HOURS).withCause(e).log(
              "Skipping a repo contents cache entry that can't be read");
          allReadable = false;
          continue;
        }
        var entry = new UsedEntry(candidate, lastUse.applyAsLong(candidate));
        if (shared == null) {
          contents.add(new CachedContents(ImmutableList.of(entry), null));
        } else {
          entriesBySharedContents.computeIfAbsent(shared, name -> new ArrayList<>()).add(entry);
        }
      }
    }
    if (allReadable) {
      entriesBySharedContents.forEach(
          (shared, entries) -> contents.add(new CachedContents(entries, shared)));
    }
    contents.sort(comparingLong(CachedContents::lastUseNanos));
    return contents;
  }

  /** Returns the size of contents, which counts once for all entries that share them. */
  private long getSize(CachedContents contents, Path trashDir)
      throws InterruptedException, IOException {
    return contents.sharedContents() == null
        ? getSize(contents.entries().get(0).candidate(), trashDir)
        : getSharedSize(contents.sharedContents(), trashDir);
  }

  /**
   * Moves contents and their entries to the trash, unless a running command leases one of these,
   * any command used one since they were listed or they can't be moved.
   *
   * @param countStart the {@link #linkCountStart} from before the contents were listed
   * @return the size of the contents, or 0 if this didn't move them
   */
  private long collectIfUnused(
      CachedContents contents, Instant countStart, LeaseReader leases, Path trashDir)
      throws InterruptedException, IOException, UnreadableLeaseException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
    long size;
    try {
      size = getSize(contents, trashDir);
    } catch (IOException e) {
      // Deleted by another garbage collection while measuring it.
      return 0;
    }
    synchronized (this) {
      try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.EXCLUSIVE)) {
        if (!contents.anyEntryExists()) {
          // Another garbage collection deleted them.
          return 0;
        }
        return deleteIfUnleasedAndUnused(
                contents,
                LocalRepoContentsCache::lastUseNanos,
                countStart,
                leases.read(),
                leases,
                trashDir)
            ? size
            : 0;
      }
    }
  }

  private record SizedContents(CachedContents contents, long size, boolean oldLayout) {
    boolean isLeased(Set<String> leased) {
      return contents.entries().stream().anyMatch(entry -> leased.contains(entry.candidate().id()));
    }
  }

  /**
   * Moves the least recently used entries to the trash until the cache is at most {@code maxSize}
   * bytes. Only commands that analyze count as a use. Entries leased by running commands are kept,
   * and so are entries used since they were measured and entries that can't be moved. Shared
   * contents count once, and are kept with all entries that link them if one of these is.
   *
   * <p>The entries that older Bazel versions keep next to {@link #LAYOUT_DIR} count too. As in
   * {@link #collectOldLayout}, they are only deleted while no command holds the old lock.
   */
  private void collectLeastRecentlyUsed(long maxSize, LeaseReader leases, Path trashDir)
      throws InterruptedException, IOException {
    Instant countStart = linkCountStart();
    var sizedContents = new ArrayList<SizedContents>();
    addSizedContents(
        contentsByLastUse(LocalRepoContentsCache::lastAnalyzedNanos),
        /* oldLayout= */ false,
        sizedContents,
        trashDir);
    addSizedContents(oldLayoutContents(), /* oldLayout= */ true, sizedContents, trashDir);
    sizedContents.sort(comparingLong(sized -> sized.contents().lastUseNanos()));
    long total = sizedContents.stream().mapToLong(SizedContents::size).sum();
    // As in runGc, hold the lock only for as many entries as fit in gcLockHoldTime.
    Set<String> leased = ImmutableSet.of();
    int next = 0;
    while (total > maxSize) {
      // Leases only end while the lock is released, so an entry that was leased when the lock was
      // last held may only be kept for longer by skipping it.
      while (next < sizedContents.size() && sizedContents.get(next).isLeased(leased)) {
        next++;
      }
      if (next == sizedContents.size()) {
        return;
      }
      synchronized (this) {
        try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.EXCLUSIVE)) {
          long start = clock.nanoTime();
          try {
            leased = leases.read();
          } catch (UnreadableLeaseException e) {
            logger.atWarning().withCause(e).log(
                "Not limiting the repo contents cache size, since a lease can't be read");
            return;
          }
          while (next < sizedContents.size() && total > maxSize) {
            if (Thread.interrupted()) {
              throw new InterruptedException();
            }
            SizedContents candidate = sizedContents.get(next);
            FileSystemLock oldLock = null;
            if (candidate.oldLayout()) {
              try {
                oldLock = FileSystemLock.tryGet(path.getChild(LOCK_PATH), LockMode.EXCLUSIVE);
              } catch (IOException e) {
                // An older server is running a command, or the lock can't be used, for example
                // since it belongs to another user. So these entries stay for now. Don't count
                // them, or newer entries of the current layout would be deleted in their place.
                if (!(e instanceof LockAlreadyHeldException)) {
                  logger.atInfo().withCause(e).log(
                      "Not limiting the size of the old layout of the repo contents cache %s",
                      path);
                }
                List<SizedContents> remaining = sizedContents.subList(next, sizedContents.size());
                total -=
                    remaining.stream()
                        .filter(SizedContents::oldLayout)
                        .mapToLong(SizedContents::size)
                        .sum();
                remaining.removeIf(SizedContents::oldLayout);
                continue;
              }
            }
            next++;
            try (var heldOldLock = oldLock) {
              if (deleteIfUnleasedAndUnused(
                  candidate.contents(),
                  LocalRepoContentsCache::lastAnalyzedNanos,
                  countStart,
                  leased,
                  leases,
                  trashDir)) {
                total -= candidate.size();
              }
            }
            if (clock.nanoTime() - start >= gcLockHoldTime.toNanos()) {
              break;
            }
          }
        }
      }
    }
  }

  private void addSizedContents(
      List<CachedContents> contents,
      boolean oldLayout,
      List<SizedContents> sizedContents,
      Path trashDir)
      throws InterruptedException {
    for (CachedContents cached : contents) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      try {
        sizedContents.add(new SizedContents(cached, getSize(cached, trashDir), oldLayout));
      } catch (IOException e) {
        // Deleted by another garbage collection while measuring it.
      }
    }
  }

  /** Returns the contents of the entries that older Bazel versions keep next to {@link #root}. */
  private List<CachedContents> oldLayoutContents() throws InterruptedException {
    var contents = new ArrayList<CachedContents>();
    try {
      for (Dirent dirent : path.readdir(Symlinks.NOFOLLOW)) {
        if (dirent.getType() != Dirent.Type.DIRECTORY
            || !ENTRY_DIR_NAME.matcher(dirent.getName()).matches()) {
          continue;
        }
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        try {
          for (Path file : path.getChild(dirent.getName()).getDirectoryEntries()) {
            if (file.getBaseName().endsWith(RECORDED_INPUTS_SUFFIX)) {
              var candidate = CandidateRepo.fromRecordedInputsFile(file);
              contents.add(
                  new CachedContents(
                      ImmutableList.of(new UsedEntry(candidate, lastAnalyzedNanos(candidate))),
                      null));
            }
          }
        } catch (IOException e) {
          // For example, another user created it without read permission for others.
          logger.atInfo().atMostEvery(1, HOURS).withCause(e).log(
              "Not counting repo contents cache entries that can't be read");
        }
      }
    } catch (IOException e) {
      // The limit still holds for the entries of the current layout.
      logger.atInfo().atMostEvery(1, HOURS).withCause(e).log(
          "Could not list the old layout of the repo contents cache %s", path);
    }
    return contents;
  }

  /**
   * Deletes contents with all entries that have them, if no lease lists any of these, none was used
   * according to {@code lastUse} or shared its contents since they were listed, and they can be
   * moved to the trash. The caller must hold the cache-wide lock exclusively.
   *
   * @return whether the contents are gone, so that their size no longer counts
   */
  private boolean deleteIfUnleasedAndUnused(
      CachedContents contents,
      ToLongFunction<CandidateRepo> lastUse,
      Instant countStart,
      Set<String> leased,
      LeaseReader leases,
      Path trashDir)
      throws IOException {
    var existing = new ArrayList<CandidateRepo>();
    for (UsedEntry entry : contents.entries()) {
      var candidate = entry.candidate();
      if (leased.contains(candidate.id())) {
        return false;
      }
      if (candidate.recordedInputsFile().statIfFound() == null) {
        // Another garbage collection deleted it.
        continue;
      }
      if (lastUse.applyAsLong(candidate) != entry.lastUseNanos()
          || !Objects.equals(
              sharedContentsName(candidate.contentsDir()), contents.sharedContents())) {
        return false;
      }
      existing.add(candidate);
    }
    if (contents.sharedContents() != null && isLinkedSince(contents.sharedContents(), countStart)) {
      return false;
    }
    for (CandidateRepo candidate : existing) {
      if (!deleteEntryIfMovable(candidate, trashDir)) {
        return false;
      }
      deleteIfUnused(candidate.contentsDir().getParentDirectory(), leases.leasedHashes());
    }
    return contents.sharedContents() == null
        || deleteSharedContents(contents.sharedContents(), countStart, trashDir);
  }

  private static Path sizeFile(CandidateRepo candidate) {
    return sideFile(candidate.contentsDir(), SIZE_SUFFIX);
  }

  private static Path sideFile(Path contentsDir, String suffix) {
    return contentsDir.replaceName(contentsDir.getBaseName() + suffix);
  }

  /**
   * Returns the size of an entry from its size file. An entry without one, such as one an older
   * version of this cache created, is measured once and the size file written.
   */
  private long getSize(CandidateRepo candidate, Path trashDir)
      throws InterruptedException, IOException {
    return getStoredSize(candidate.contentsDir(), candidate.recordedInputsFile(), trashDir);
  }

  /** Returns the size of shared contents, as {@link #getSize} does for an entry. */
  private long getSharedSize(String name, Path trashDir) throws InterruptedException, IOException {
    Path shared = sharedContentsDir().getChild(name);
    return getStoredSize(shared, shared, trashDir);
  }

  /**
   * Returns the size of the files below {@code contentsDir} from its size file, or measures it and
   * writes that file while {@code mustExist} exists.
   */
  private long getStoredSize(Path contentsDir, Path mustExist, Path trashDir)
      throws InterruptedException, IOException {
    Path sizeFile = sideFile(contentsDir, SIZE_SUFFIX);
    try {
      return Long.parseLong(new String(FileSystemUtils.readContent(sizeFile), ISO_8859_1).trim());
    } catch (IOException | NumberFormatException e) {
      // Not written yet.
    }
    long size = treeSize(contentsDir);
    writeSideFileIfExists(mustExist, sizeFile, Long.toString(size), trashDir);
    return size;
  }

  /**
   * Writes a file next to an entry or shared contents if {@code mustExist} still exists, which
   * garbage collection deletes together with them and this file while it holds the cache-wide lock
   * exclusively. So writing it under the lock shared leaves no file behind. If that fails, the next
   * garbage collection does the work again that the file would have saved.
   */
  private void writeSideFileIfExists(Path mustExist, Path file, String content, Path trashDir)
      throws InterruptedException {
    synchronized (this) {
      try (var lock = FileSystemLock.get(root.getChild(LOCK_PATH), LockMode.SHARED)) {
        if (mustExist.exists(Symlinks.NOFOLLOW)) {
          writeSideFile(file, content, trashDir);
        }
      } catch (IOException e) {
        // On a full disk, hashing a large entry fails to save its progress after each chunk.
        logger.atInfo().atMostEvery(1, HOURS).withCause(e).log("Could not write %s", file);
      }
    }
  }

  /**
   * Writes a file next to an entry or shared contents. Readers don't hold the cache-wide lock, so
   * the file is written in the trash and then renamed into place. If this server dies before the
   * rename, the file is deleted with the other old files staged in the trash.
   */
  private static void writeSideFile(Path file, String content, Path trashDir) throws IOException {
    Path staged = trashDir.getChild(UUID.randomUUID().toString());
    try {
      FileSystemUtils.writeContentAsLatin1(staged, content);
      staged.renameTo(file);
    } catch (IOException e) {
      try {
        staged.delete();
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  /**
   * Returns the total size of the files below {@code dir}, without following symlinks. Hard-linked
   * files are counted in full.
   */
  private static long treeSize(Path dir) throws InterruptedException, IOException {
    long size = 0;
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
      if (status.isDirectory()) {
        pending.addAll(current.getDirectoryEntries());
      } else {
        size += status.getSize();
      }
    }
    return size;
  }

  /**
   * Like {@link #getLastModifiedTimeOrZero}, but for a file that most entries don't have. Garbage
   * collection looks for it next to every entry of the cache, and a stat that throws costs several
   * times as much as one that doesn't.
   */
  private static long getSideFileTimeOrZero(Path contentsDir, String suffix) {
    try {
      FileStatus status = sideFile(contentsDir, suffix).statIfFound();
      return status == null ? 0L : status.getLastModifiedTimeNanos();
    } catch (IOException e) {
      return 0L;
    }
  }

  private static long getLastModifiedTimeOrZero(Path path) {
    try {
      return path.getLastModifiedTimeNanos();
    } catch (IOException e) {
      // If we can't read the mtime from the entry, it's broken and treated as outdated.
      return 0L;
    }
  }
}
